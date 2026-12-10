package com.example.myapplication

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothDevice
import android.content.ComponentName
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.ServiceConnection
import android.content.pm.ServiceInfo
import android.content.pm.PackageManager
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.os.SystemClock
import android.util.Base64
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.amap.linksdk.aidldefine.ILinkSdkCallback
import com.amap.linksdk.aidldefine.ILinkSdkControl
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.text.SimpleDateFormat
import java.util.Arrays
import java.util.Date
import java.util.Locale
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * 前台服务：Navigation 的数据引擎。
 *
 * - 持有高德 AmapLinkService 的 AIDL 绑定、解析为 NaviUiState；
 * - 通过 BLE 实时转发给 ESP32（两种模式）：
 *     · 主机模式（默认，BleNaviClient）：App 扫描并连接 ESP32，写入 FFE1/FFE2；
 *     · 兼容广播模式（BleNaviServer）：App 广播 FFE0，旧版 ESP32 固件扫描连接。
 * - 前台服务 + 常驻通知 + 部分唤醒锁：锁屏/熄屏后仍在后台运行并持续转发。
 */
class NaviRelayService : Service(), ServiceConnection {

    companion object {
        private const val TAG = "NaviRelay"

        const val CHANNEL_ID = "navi_relay"
        const val NOTIF_ID = 1001

        const val AMAP_PACKAGE = "com.autonavi.minimap"
        const val AMAP_SERVICE = "com.amap.bundle.wearable.connect.glass.AmapLinkService"
        const val TRAFFIC_PILOT_ACTION = "com.example.myapplication.action.TRAFFIC_PILOT_DATA"
        const val TRAFFIC_PILOT_PERMISSION = "com.example.myapplication.permission.TRAFFIC_PILOT_BRIDGE"
        const val TRAFFIC_PILOT_PACKAGE = "com.mojoxing.light"

        const val EXTRA_API_KEY = "com.amap.linksdk.extra.API_KEY"
        const val EXTRA_CLIENT_VERSION = "com.amap.linksdk.extra.CLIENT_VERSION"
        const val EXTRA_AUTH_TS = "com.amap.linksdk.extra.API_KEY_AUTH_TS"
        const val EXTRA_AUTH_SCODE = "com.amap.linksdk.extra.API_KEY_AUTH_SCODE"
        const val EXTRA_AUTH_DOMAIN = "com.amap.linksdk.extra.API_KEY_AUTH_DOMAIN"

        // 车道最多发送条数
        const val MAX_LANE_SEND = 6

        // nav_active 超时：type4 之后 5 秒内无更新即视为未导航
        const val NAV_ACTIVE_TIMEOUT_MS = 5000L
        // 车道引导超时：10 秒内无新的车道数据即视为车道引导结束
        const val LANE_STALE_MS = 10000L
        // 红绿灯数据超时：避免过路口后一直保留上一盏灯的状态
        const val TRAFFIC_LIGHT_STALE_MS = 5000L
        // 这两个字段只用于串口调试，屏幕使用FFE2位图。
        // 限制长度以保证6车道时FFE1 JSON不超过500字节。
        const val MAX_ROAD_CHARS = 8
        const val MAX_MSG_CHARS = 16
        // 位图没有ACK；导航中定期重发，修复偶发丢包后长期不显示的问题。
        const val TEXT_BITMAP_RESEND_MS = 3000L

        // FFE2 文字区域坐标/颜色（320x240）
        const val AREA1_Y = 9
        const val AREA2_Y = 104
        const val AREA3_Y = 126
        val COLOR_PRIMARY = 0xFFFFFFFF.toInt()
        val COLOR_SECONDARY = 0xFFB8C7D6.toInt()
        val COLOR_BG = 0xFF0D1E30.toInt()
    }

    inner class LocalBinder : Binder() {
        val service get() = this@NaviRelayService
    }

    private val binder = LocalBinder()

    // ---------- 对外状态流（UI 收集） ----------
    val states = MutableStateFlow(NaviUiState())
    val bleStatus = MutableStateFlow("未连接")
    /** idle / scanning / connecting / connected / disconnected / error */
    val scanState = MutableStateFlow("idle")
    val devices = MutableStateFlow<List<BleDeviceInfo>>(emptyList())
    val collecting = MutableStateFlow(false)
    val serverMode = MutableStateFlow(false)
    val relaying = MutableStateFlow(false)
    val navLinkFailures = MutableStateFlow(0L)
    val trafficPilotEnabled = MutableStateFlow(true)
    val trafficPilotDirection = MutableStateFlow(2)
    val cruiseGpsEnabled = MutableStateFlow(true)

    private val mainHandler = Handler(Looper.getMainLooper())
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val uiPrefs by lazy { getSharedPreferences("ui_prefs", Context.MODE_PRIVATE) }
    private var homeTitle = DEFAULT_HOME_TITLE
    private var started = false
    private lateinit var cruiseSpeedTracker: AndroidCruiseSpeedTracker
    private var cruiseLocationForeground = false
    private var cruiseGpsStatus = "请授权巡航定位"
    private var cruiseWireKey = ""
    private var cruiseWireAt = 0L
    private val trafficPilotPolicy = TrafficPilotPolicy()
    private var trafficPilotReceiverRegistered = false
    private var trafficPilotLastPacketMs = 0L
    private var trafficPilotSdkStatus = 0
    private var trafficPilotLastWireKey = ""
    private var trafficPilotLastWireMs = 0L
    private val trafficPilotReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == TRAFFIC_PILOT_ACTION) LockDiagnostics.onPilotBroadcast()
            if (!trafficPilotEnabled.value || intent?.action != TRAFFIC_PILOT_ACTION) return
            val payload = intent.getStringExtra("payload") ?: return
            val snapshot = TrafficPilotDecoder.decode(payload) ?: return
            val now = SystemClock.elapsedRealtime()
            if (!trafficPilotPolicy.accept(snapshot, now)) return
            trafficPilotLastPacketMs = now
            trafficPilotSdkStatus = snapshot.sdkStatus
            refreshTrafficPilot(sendSnapshot = true)
        }
    }

    // ---------- 高德 AIDL ----------
    private var control: ILinkSdkControl? = null
    private var bound = false
    private var bindingRequested = false
    private var amapBindTimeout: Runnable? = null
    private var active = false
    private var authToken: String? = null
    private var cmdJob: Job? = null

    // ---------- BLE ----------
    private lateinit var bleClient: BleNaviClient
    private var bleServer: BleNaviServer? = null
    private var autoConnectPending = false
    // 自动重连: ESP32 刷机/断电/走远断开后, 自动重新扫描并连回, 不需要用户点按钮
    private var userDisconnected = false
    private var retryAttempts = 0
    private val autoRetryTask = Runnable {
        if (started && !userDisconnected && !bleClient.isConnected) autoConnectEsp()
    }

    // ---------- FFE2 文字位图去重状态 ----------
    private var lastPushedNavActive = false
    private val lastAreaText = arrayOfNulls<String>(4) // 下标 1..3 对应 areaId
    private val lastAreaSentMs = LongArray(4)

    // ---------- 唤醒锁 / 通知 ----------
    private var wakeLock: PowerManager.WakeLock? = null
    private lateinit var notifManager: NotificationManager

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onCreate() {
        super.onCreate()
        started = true
        homeTitle = normalizeHomeTitle(uiPrefs.getString("home_title", DEFAULT_HOME_TITLE))
        trafficPilotEnabled.value = uiPrefs.getBoolean("traffic_pilot_enabled", true)
        trafficPilotDirection.value = uiPrefs.getInt("traffic_pilot_direction", 2).takeIf { it in 1..4 } ?: 2
        cruiseGpsEnabled.value = uiPrefs.getBoolean("cruise_gps_enabled", true)
        cruiseGpsStatus = when {
            !cruiseGpsEnabled.value -> "巡航定位未启用"
            ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED -> "请打开APP恢复巡航定位"
            else -> "请授权巡航定位"
        }
        // Service 构造函数里 applicationContext 尚为 null，BLE 客户端必须在 onCreate 中创建
        bleClient = BleNaviClient(applicationContext)
        notifManager = getSystemService(NotificationManager::class.java)
        createChannel()
        startForegroundCompat()
        wireBleClient()
        cruiseSpeedTracker = AndroidCruiseSpeedTracker(this,
            onStatus = { status -> cruiseGpsStatus = status },
            onChange = {
                if (started) {
                    refreshCruise(sendSnapshot = true)
                    updateWakeLock()
                }
            })
        ContextCompat.registerReceiver(
            this, trafficPilotReceiver, IntentFilter(TRAFFIC_PILOT_ACTION),
            TRAFFIC_PILOT_PERMISSION, null, ContextCompat.RECEIVER_EXPORTED
        )
        trafficPilotReceiverRegistered = true
        updateNotification()
        updateWakeLock()
        mainHandler.post(stateCheckTask)
        // 服务启动即自动连(1s 后), 配合断线重试实现"永远自动连回"
        mainHandler.postDelayed(autoRetryTask, 1000L)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!started) {
            started = true
            startForegroundCompat()
        }
        // Only Android's null-intent START_STICKY recreation may use this path.
        // A battery exemption alone does not grant background location access.
        if (CruiseRecoveryPolicy.canRestoreAfterSystemRestart(
                systemRestart = intent == null,
                enabled = cruiseGpsEnabled.value,
                hasFineLocation = hasCruiseFineLocation(),
                hasBackgroundLocation = hasCruiseBackgroundLocation(),
                apiLevel = Build.VERSION.SDK_INT
            )) {
            startCruiseLocation(fromVisibleActivity = false)
        }
        updateNotification()
        updateWakeLock()
        return START_STICKY
    }

    override fun onDestroy() {
        LockDiagnostics.onServiceDestroyed()
        started = false
        if (::cruiseSpeedTracker.isInitialized) cruiseSpeedTracker.stop()
        if (trafficPilotReceiverRegistered) {
            unregisterReceiver(trafficPilotReceiver)
            trafficPilotReceiverRegistered = false
        }
        trafficPilotPolicy.clear()
        mainHandler.removeCallbacks(stateCheckTask)
        clearAmapBindTimeout()
        cmdJob?.cancel()
        cmdJob = null
        stopServiceAndListener()
        bleClient.stop()
        bleServer?.stop()
        serviceScope.cancel()
        releaseWakeLock()
        try {
            notifManager.cancel(NOTIF_ID)
        } catch (_: Exception) {
        }
        super.onDestroy()
    }

    // ---------- 前台服务 / 通知 / 唤醒锁 ----------

    private fun createChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "后台转发",
            NotificationManager.IMPORTANCE_LOW
        ).apply { setShowBadge(false) }
        notifManager.createNotificationChannel(channel)
    }

    private fun startForegroundCompat(): Boolean {
        if (!started) return false
        val notif = buildNotification("Navigation 后台运行中", "等待连接 ESP32 与高德导航")
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val types = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or
                    (if (cruiseLocationForeground) ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION else 0)
                startForeground(NOTIF_ID, notif, types)
            } else {
                startForeground(NOTIF_ID, notif)
            }
            return true
        } catch (e: Exception) {
            Log.w(TAG, "startForeground failed: ${e.message}")
            if (cruiseLocationForeground) return false
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
                } else startForeground(NOTIF_ID, notif)
                return true
            } catch (e2: Exception) {
                Log.w(TAG, "startForeground fallback failed: ${e2.message}")
                return false
            }
        }
    }

    private fun buildNotification(title: String, text: String): Notification {
        val contentIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(contentIntent)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    private fun updateNotification() {
        if (!started) return
        val s = states.value
        val relay = if (relaying.value) "转发中" else "未转发"
        val text = "高德: ${s.status} · ESP32: ${bleStatus.value} · $relay"
        try {
            notifManager.notify(NOTIF_ID, buildNotification("Navigation 后台运行中", text))
        } catch (e: Exception) {
            Log.w(TAG, "notify failed: ${e.message}")
        }
    }

    /** 锁屏/熄屏后仍保持 CPU 与转发：只要任一关键活动进行中就持有部分唤醒锁 */
    private fun updateWakeLock() {
        if (!started) return
        // 只要 BLE 客户端还启用着(哪怕此刻断线/正在重连)就必须持有唤醒锁,
        // 否则手机一睡, 重连扫描根本不会执行 -> 表现为导航中突然断流且永不恢复
        val gpsRunning = cruiseLocationForeground && ::cruiseSpeedTracker.isInitialized && cruiseSpeedTracker.isRunning
        val need = gpsRunning || collecting.value || bleClient.isConnected || bleClient.isStarted ||
                   serverMode.value || scanState.value == "scanning"
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
        if (need) {
            if (wakeLock == null) {
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Navigation::relay")
            }
            wakeLock?.let { if (!it.isHeld) it.acquire() }
        } else {
            wakeLock?.let { if (it.isHeld) it.release() }
        }
    }

    private fun releaseWakeLock() {
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
    }

    // ---------- BLE 接线 ----------

    private fun wireBleClient() {
        bleClient.statusListener = { s ->
            mainHandler.post {
                bleStatus.value = s.uiText()
                when (s.phase) {
                    BleNaviClient.Phase.CONNECTED -> {
                        autoConnectPending = false
                        retryAttempts = 0
                        scanState.value = "connected"
                    }
                    BleNaviClient.Phase.CONNECTING -> scanState.value = "connecting"
                    BleNaviClient.Phase.SCANNING -> scanState.value = "scanning"
                    BleNaviClient.Phase.DISCONNECTED -> {
                        scanState.value = "disconnected"
                        relaying.value = false
                        scheduleAutoRetry(1200L)
                    }
                    BleNaviClient.Phase.ERROR -> {
                        autoConnectPending = false
                        scanState.value = "error"
                        scheduleAutoRetry(2000L)
                    }
                    BleNaviClient.Phase.IDLE -> scanState.value = "idle"
                    else -> Unit
                }
                updateWakeLock()
                updateNotification()
            }
        }
        bleClient.devicesListener = { list ->
            mainHandler.post {
                devices.value = list
                if (autoConnectPending && list.isNotEmpty() &&
                    !bleClient.isConnected && scanState.value != "connecting") {
                    autoConnectPending = false
                    userDisconnected = false
                    val target = list.first()
                    bleStatus.value = "正在自动连接：${target.name}"
                    bleClient.connect(target.device)
                }
            }
        }
        bleClient.connectedListener = {
            mainHandler.post { onBleConnected() }
        }
    }

    /** BLE 连接就绪（主机已连上、或兼容广播模式有订阅）：重推当前文字位图 */
    private fun onBleConnected() {
        relaying.value = true
        for (i in 1..3) {
            lastAreaText[i] = null
            lastAreaSentMs[i] = 0L
        }
        lastPushedNavActive = false
        // 连接可能发生在高德导航进行中。此时不一定马上有新回调，
        // 必须主动补发当前完整快照，否则 ESP32 只能收到心跳和中文字模，
        // 会误判为尚未开始导航。
        pushBleSnapshot(buildBleSnapshot(states.value))
        pushTextBitmaps(states.value, isNavActive(states.value))
        sendHomeTitleBitmap()
        updateWakeLock()
        updateNotification()
    }

    fun setHomeTitle(value: String) {
        homeTitle = normalizeHomeTitle(value)
        uiPrefs.edit().putString("home_title", homeTitle).apply()
        sendHomeTitleBitmap()
    }

    private fun sendHomeTitleBitmap() {
        val bitmap = try {
            NaviTextRenderer.render(
                text = homeTitle,
                textSizePx = 32f,
                bold = true,
                maxWidth = 256,
                height = 32
            )
        } catch (e: Exception) {
            Log.i(TAG, "render home title failed: ${e.message}")
            return
        }
        if (bitmap.isEmpty) return
        sendTextBitmapAll(
            areaId = 4,
            x = 0,
            y = 0,
            w = bitmap.width,
            h = bitmap.height,
            fg = NaviTextRenderer.rgb565(COLOR_PRIMARY),
            bg = NaviTextRenderer.rgb565(COLOR_BG),
            mask = bitmap.mask,
            clear = false
        )
    }

    // ---------- 对外操作（UI 通过 Binder 调用） ----------

    /** UI path: while-in-use permission remains sufficient for ordinary lock-screen riding. */
    fun startCruiseFromForeground() = startCruiseLocation(fromVisibleActivity = true)

    private fun hasCruiseFineLocation(): Boolean = ContextCompat.checkSelfPermission(
        this, Manifest.permission.ACCESS_FINE_LOCATION
    ) == PackageManager.PERMISSION_GRANTED

    private fun hasCruiseBackgroundLocation(): Boolean = Build.VERSION.SDK_INT < 29 ||
        ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_BACKGROUND_LOCATION) == PackageManager.PERMISSION_GRANTED

    private fun startCruiseLocation(fromVisibleActivity: Boolean) {
        if (!started || !::cruiseSpeedTracker.isInitialized) return
        if (!cruiseGpsEnabled.value) { cruiseGpsStatus = "巡航定位未启用"; refreshCruise(true); updateWakeLock(); return }
        if (!hasCruiseFineLocation()) {
            cruiseSpeedTracker.stop()
            cruiseLocationForeground = false
            startForegroundCompat()
            cruiseGpsStatus = "请授权精确定位以显示巡航车速"
            refreshCruise(true)
            updateWakeLock()
            return
        }
        if (!fromVisibleActivity && !hasCruiseBackgroundLocation()) {
            cruiseGpsStatus = "请打开APP恢复巡航定位"
            refreshCruise(true)
            updateWakeLock()
            return
        }
        cruiseLocationForeground = true
        if (!startForegroundCompat()) {
            cruiseSpeedTracker.stop()
            cruiseLocationForeground = false
            startForegroundCompat()
            cruiseGpsStatus = "请在前台重新启动巡航定位"
            refreshCruise(true)
            updateWakeLock()
            return
        }
        cruiseSpeedTracker.start()
        refreshCruise(true)
        updateWakeLock()
    }

    fun setCruiseGpsEnabled(enabled: Boolean) {
        cruiseGpsEnabled.value = enabled
        uiPrefs.edit().putBoolean("cruise_gps_enabled", enabled).apply()
        if (enabled) startCruiseFromForeground() else {
            cruiseSpeedTracker.stop()
            cruiseLocationForeground = false
            cruiseGpsStatus = "巡航定位未启用"
            startForegroundCompat()
            refreshCruise(true)
            updateWakeLock()
        }
    }

    private fun currentCruiseSpeed(): CruiseSpeedReading? =
        if (cruiseGpsEnabled.value && ::cruiseSpeedTracker.isInitialized) cruiseSpeedTracker.current() else null

    private data class CruiseLimit(val kph: Int, val ttlMs: Long, val source: String)

    private fun currentCruiseLimit(state: NaviUiState): CruiseLimit? {
        val age = System.currentTimeMillis() - state.speedLimitTs
        if (isNavActive(state) && state.speedLimitKph in 1..200 && state.speedLimitTs > 0L && age in 0L until 5000L) {
            return CruiseLimit(state.speedLimitKph, 5000L - age, "高德")
        }
        val limit = if (trafficPilotEnabled.value) trafficPilotPolicy.currentSpeedLimit(SystemClock.elapsedRealtime()) else null
        return limit?.let { CruiseLimit(it.limitKph, it.remainingTtlMs, "红绿灯服务") }
    }

    private fun refreshCruise(sendSnapshot: Boolean) {
        val reading = currentCruiseSpeed()
        LockDiagnostics.onGpsFreshness(reading != null)
        val limit = currentCruiseLimit(states.value)
        val speedText = reading?.let { String.format(Locale.US, "%.1f km/h", it.tenthsKph / 10.0) } ?: "-- km/h"
        val limitText = limit?.let { "限速 ${it.kph} · ${it.source}" } ?: "限速 --"
        val state = states.value
        if (state.cruiseGpsStatus != cruiseGpsStatus || state.cruiseSpeedText != speedText || state.cruiseLimitText != limitText) {
            states.value = state.copy(cruiseGpsStatus = cruiseGpsStatus, cruiseSpeedText = speedText, cruiseLimitText = limitText)
        }
        val now = SystemClock.elapsedRealtime()
        val key = "${reading?.tenthsKph ?: -1}/${limit?.kph ?: -1}"
        if (sendSnapshot && (key != cruiseWireKey || ((reading != null || limit != null) && now - cruiseWireAt >= 1000L))) {
            cruiseWireKey = key
            cruiseWireAt = now
            pushBleSnapshot(buildBleSnapshot(states.value))
        }
    }

    fun setTrafficPilotEnabled(enabled: Boolean) {
        trafficPilotEnabled.value = enabled
        uiPrefs.edit().putBoolean("traffic_pilot_enabled", enabled).apply()
        if (!enabled) {
            trafficPilotPolicy.clear()
            trafficPilotLastPacketMs = 0L
        }
        trafficPilotLastWireKey = ""
        refreshTrafficPilot(sendSnapshot = true)
    }

    fun setTrafficPilotDirection(direction: Int) {
        if (direction !in 1..4) return
        trafficPilotDirection.value = direction
        uiPrefs.edit().putInt("traffic_pilot_direction", direction).apply()
        trafficPilotLastWireKey = ""
        refreshTrafficPilot(sendSnapshot = true)
    }

    fun openTrafficPilot() {
        val intent = packageManager.getLaunchIntentForPackage(TRAFFIC_PILOT_PACKAGE)
        if (intent == null) {
            states.value = states.value.copy(trafficPilotStatus = "请先安装红绿灯领航桥接版")
            return
        }
        try {
            startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: Exception) {
            states.value = states.value.copy(trafficPilotStatus = "无法打开红绿灯领航")
        }
    }

    private fun currentTrafficPilot(): TrafficPilotReading? =
        if (trafficPilotEnabled.value) {
            trafficPilotPolicy.current(trafficPilotDirection.value, SystemClock.elapsedRealtime())
        } else null

    private fun refreshTrafficPilot(sendSnapshot: Boolean) {
        val now = SystemClock.elapsedRealtime()
        val reading = currentTrafficPilot()
        val status = when {
            !trafficPilotEnabled.value -> "未启用"
            trafficPilotLastPacketMs == 0L -> "等待桥接版数据"
            now - trafficPilotLastPacketMs >= TRAFFIC_LIGHT_STALE_MS -> "桥接数据已超时"
            trafficPilotSdkStatus != 0 -> "灯态服务暂不可用（$trafficPilotSdkStatus）"
            reading == null -> "当前方向暂无有效灯态或数据已过期"
            else -> "已接收后台灯态"
        }
        val label = reading?.let {
            val distance = if (it.distanceM >= 0) " · ${it.distanceM}米" else ""
            "${it.label}$distance"
        } ?: "-"
        val state = states.value
        if (state.trafficPilotStatus != status || state.trafficPilotText != label ||
            state.trafficPilotFresh != (reading != null)) {
            states.value = state.copy(
                trafficPilotStatus = status, trafficPilotText = label,
                trafficPilotFresh = reading != null
            )
        }
        // 有效期消失要立刻下发清除；空闲不关断蓝牙，也不伪装成导航。
        val key = reading?.let { "${it.direction}/${it.wireStatus}/${it.seconds}" } ?: "clear"
        if (sendSnapshot && (key != trafficPilotLastWireKey ||
                (reading != null && now - trafficPilotLastWireMs >= 1000L))) {
            trafficPilotLastWireKey = key
            trafficPilotLastWireMs = now
            pushBleSnapshot(buildBleSnapshot(states.value))
        }
    }

    private fun trafficPilotDirectionName(direction: Int): String = when (direction) {
        1 -> "左转"
        3 -> "右转"
        4 -> "掉头"
        else -> "直行"
    }

    fun openAmap() {
        try {
            val intent = packageManager.getLaunchIntentForPackage(AMAP_PACKAGE)
            if (intent != null) {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                startActivity(intent)
                // 高德启动后自动尝试连接；失败时仍可稍后回到本 App 自动重试。
                mainHandler.postDelayed({ autoConnectAmap() }, 1200)
                mainHandler.postDelayed({ autoConnectAmap() }, 4000)
            }
        } catch (e: Exception) {
            Log.i(TAG, "launch amap failed: ${e.message}")
        }
    }

    fun startDataCollection(): Boolean = startDataCollectionInternal(reportFailure = true)

    private fun startDataCollectionInternal(reportFailure: Boolean): Boolean {
        if (!bound || control == null) {
            if (bindingRequested) return true
            val intent = Intent().apply {
                component = ComponentName(AMAP_PACKAGE, AMAP_SERVICE)
                putExtra(EXTRA_API_KEY, "")
                putExtra(EXTRA_CLIENT_VERSION, "1.0.0")
                putExtra(EXTRA_AUTH_TS, System.currentTimeMillis().toString())
                putExtra(EXTRA_AUTH_SCODE, "")
                putExtra(EXTRA_AUTH_DOMAIN, packageName)
            }
            // 高德的链接服务不一定随 App 启动而常驻，绑定时必须允许系统创建服务。
            val ok = try {
                bindService(intent, this, Context.BIND_AUTO_CREATE)
            } catch (e: Exception) {
                Log.i(TAG, "bind amap failed: ${e.message}")
                false
            }
            bindingRequested = ok
            collecting.value = ok
            if (ok) armAmapBindTimeout()
            if (ok || reportFailure) {
                updateStatusText(if (ok) "正在连接高德..." else "连接失败")
            }
            updateWakeLock()
            updateNotification()
            return ok
        } else {
            authenticateAndListen()
        }
        updateWakeLock()
        updateNotification()
        return true
    }

    /** App 启动或回到前台时静默尝试连接已运行的高德。 */
    fun autoConnectAmap() {
        if (bound || control != null || bindingRequested || collecting.value) return
        startDataCollectionInternal(reportFailure = false)
    }

    private fun armAmapBindTimeout() {
        clearAmapBindTimeout()
        val task = Runnable {
            if (bindingRequested && !bound) {
                try {
                    unbindService(this)
                } catch (_: Exception) {
                }
                bindingRequested = false
                collecting.value = false
                updateStatusText("连接失败")
                navLinkFailures.value = navLinkFailures.value + 1L
                updateNotification()
            }
        }
        amapBindTimeout = task
        mainHandler.postDelayed(task, 4000L)
    }

    private fun clearAmapBindTimeout() {
        amapBindTimeout?.let { mainHandler.removeCallbacks(it) }
        amapBindTimeout = null
    }

    fun stopDataCollection() {
        active = false
        collecting.value = false
        states.value = states.value.copy(amapConnected = false)
        cmdJob?.cancel()
        cmdJob = null
        serviceScope.launch {
            withContext(Dispatchers.IO) {
                try {
                    val request = JSONObject()
                        .put("cmd", 2)
                        .put("requestId", requestId())
                        .put("data", JSONObject())
                    control?.execute(request.toString())
                } catch (_: Exception) {
                }
            }
            stopServiceAndListener()
        }
        updateStatusText("已停止")
        mainHandler.post { pushBleSnapshot(buildBleSnapshot(states.value)) }
        updateWakeLock()
        updateNotification()
    }

    /** 断线后按退避重试(1.2s→2.4s→...→6s 封顶); 用户手动断开则不重试 */
    private fun scheduleAutoRetry(baseDelayMs: Long) {
        if (!started || userDisconnected) return
        retryAttempts = (retryAttempts + 1).coerceAtMost(5)
        val delay = (baseDelayMs * retryAttempts).coerceAtMost(6000L)
        mainHandler.removeCallbacks(autoRetryTask)
        mainHandler.postDelayed(autoRetryTask, delay)
    }

    /**
     * 演示帧：高德在模拟导航或无限速数据路段只给 maxSpeed=0 / 不发 type21，
     * 屏幕自然没东西可显示。此函数手动写入一帧限速 60 + 电子眼 200m 的真实协议帧，
     * 用于验证"App → BLE → 屏"整条链路（12s 后自动清掉电子眼）。
     */
    fun sendDemoNavigateFrame() {
        val st = states.value
        st.speedLimitKph = 60
        st.speedLimitDistM = 0L
        st.speedLimitTs = System.currentTimeMillis()
        st.cameraCount = 1
        st.cameraDistM = 200L
        pushBleSnapshot(buildBleSnapshot(st))
        mainHandler.postDelayed({
            val s2 = states.value
            s2.cameraCount = -1
            s2.cameraDistM = -1L
            pushBleSnapshot(buildBleSnapshot(s2))
        }, 12000L)
    }

    fun startScan() {
        userDisconnected = false
        if (!BleNaviClient.hasPermissions(this)) {
            bleStatus.value = "缺少权限"
            return
        }
        bleClient.startScan()
    }

    /** App启动后主动扫描并连接第一台按信号排序的NaviRelay设备。 */
    fun autoConnectEsp() {
        if (bleClient.isConnected || scanState.value == "connecting") {
            return
        }
        if (!BleNaviClient.hasPermissions(this)) {
            bleStatus.value = "缺少权限"
            return
        }
        autoConnectPending = true
        if (scanState.value != "scanning" && !bleClient.startScan()) {
            autoConnectPending = false
        }
    }

    fun stopScan() {
        bleClient.stopScan()
        scanState.value = if (bleClient.isConnected) "connected" else "idle"
    }

    fun connectTo(device: BluetoothDevice) {
        autoConnectPending = false
        bleClient.connect(device)
    }

    fun disconnectBle() {
        userDisconnected = true
        mainHandler.removeCallbacks(autoRetryTask)
        autoConnectPending = false
        bleClient.disconnect()
        relaying.value = false
        for (i in 1..3) lastAreaText[i] = null
        lastPushedNavActive = false
        updateWakeLock()
        updateNotification()
    }

    fun clearDevices() {
        bleClient.clearDevices()
    }

    /** 兼容模式：App 作为 GATT Server 广播（旧版 ESP32 固件扫描连接） */
    fun startServerMode() {
        if (!BleNaviServer.hasPermissions(this)) {
            bleStatus.value = "缺少权限(广播)"
            return
        }
        val server = bleServer ?: BleNaviServer(applicationContext).also {
            it.statusListener = { s ->
                mainHandler.post {
                    bleStatus.value = "广播: " + s.uiText()
                    updateNotification()
                }
            }
            it.textSubscribedListener = {
                mainHandler.post { onBleConnected() }
            }
            bleServer = it
        }
        if (server.start()) {
            serverMode.value = true
            updateWakeLock()
            updateNotification()
        } else {
            bleStatus.value = server.currentStatus().uiText()
        }
    }

    fun stopServerMode() {
        bleServer?.stop()
        serverMode.value = false
        bleStatus.value = "未连接"
        updateWakeLock()
        updateNotification()
    }

    // ---------- BLE 数据下发 ----------

    private var lastFrameElapsed = 0L
    private var lastAmapFrameMs = 0L      // 最近一次收到高德数据的时刻
    private var stallJob: Job? = null

    private fun pushBleSnapshot(json: String) {
        Log.i(TAG, "PUSH after=" + (android.os.SystemClock.elapsedRealtime() - lastFrameElapsed) + "ms")
        if (bleClient.isConnected) bleClient.sendSnapshot(json)
        val server = bleServer
        if (server != null && server.isAdvertising) server.sendSnapshot(json)
    }

    /** 按当前状态推送三个文字区域；变化立即发送，并定期重发防丢包。 */
    private fun pushTextBitmaps(state: NaviUiState, active: Boolean) {
        if (!active) {
            // nav_active 1 -> 0：清空 area 1/2/3
            if (lastPushedNavActive) {
                clearTextArea(1, AREA1_Y, COLOR_PRIMARY)
                clearTextArea(2, AREA2_Y, COLOR_PRIMARY)
                clearTextArea(3, AREA3_Y, COLOR_SECONDARY)
                for (i in 1..3) {
                    lastAreaText[i] = null
                    lastAreaSentMs[i] = 0L
                }
            }
            lastPushedNavActive = false
            return
        }
        if (!lastPushedNavActive) {
            // nav_active 0 -> 1：强制推送
            for (i in 1..3) {
                lastAreaText[i] = null
                lastAreaSentMs[i] = 0L
            }
            lastPushedNavActive = true
        }
        // area1：时间与连接状态之间；area2：左中卡片右侧主信息区。
        sendTextArea(
            1, roadText(state), 20f, true, 230, 22, AREA1_Y,
            300, COLOR_PRIMARY, fixedX = 140
        )
        sendTextArea(2, mainInfoText(state), 20f, true, 210, 24, AREA2_Y, 220, COLOR_PRIMARY)
        // area3 继续发送播报数据以便后续扩展，但当前 ESP32 不绘制。
        sendTextArea(3, broadcastText(state), 14f, false, 104, 16, AREA3_Y, 282, COLOR_SECONDARY)
    }

    private fun sendTextArea(
        areaId: Int,
        text: String,
        sizePx: Float,
        bold: Boolean,
        maxWidth: Int,
        height: Int,
        y: Int,
        centerWidth: Int,
        color: Int,
        wrapped: Boolean = false,
        lineHeight: Int = 22,
        fixedX: Int = -1
    ) {
        val now = System.currentTimeMillis()
        val changed = lastAreaText[areaId] != text
        val retryDue = now - lastAreaSentMs[areaId] >= TEXT_BITMAP_RESEND_MS
        if (!changed && !retryDue) return

        val fg = NaviTextRenderer.rgb565(color)
        val bg = NaviTextRenderer.rgb565(COLOR_BG)
        if (text.isEmpty()) {
            if (sendTextBitmapAll(areaId, 0, y, 0, 0, fg, bg, null, clear = true)) {
                lastAreaText[areaId] = text
                lastAreaSentMs[areaId] = now
            }
            return
        }
        val bitmap = try {
            if (wrapped) {
                NaviTextRenderer.renderWrapped(
                    text, sizePx, bold, maxWidth, height, lineHeight
                )
            } else {
                NaviTextRenderer.render(text, sizePx, bold, maxWidth, height)
            }
        } catch (e: Exception) {
            Log.i(TAG, "render text failed: ${e.message}")
            null
        }
        if (bitmap == null || bitmap.isEmpty) {
            if (sendTextBitmapAll(areaId, 0, y, 0, 0, fg, bg, null, clear = true)) {
                lastAreaText[areaId] = text
                lastAreaSentMs[areaId] = now
            }
            return
        }
        val x = if (fixedX >= 0) {
            fixedX
        } else {
            ((centerWidth - bitmap.width) / 2).coerceAtLeast(0)
        }
        if (sendTextBitmapAll(
                areaId, x, y, bitmap.width, bitmap.height,
                fg, bg, bitmap.mask, clear = false
            )
        ) {
            lastAreaText[areaId] = text
            lastAreaSentMs[areaId] = now
        }
    }

    private fun clearTextArea(areaId: Int, y: Int, color: Int) {
        sendTextBitmapAll(
            areaId, 0, y, 0, 0,
            NaviTextRenderer.rgb565(color), NaviTextRenderer.rgb565(COLOR_BG),
            null, clear = true
        )
    }

    private fun sendTextBitmapAll(
        areaId: Int,
        x: Int,
        y: Int,
        w: Int,
        h: Int,
        fg: Int,
        bg: Int,
        mask: ByteArray?,
        clear: Boolean
    ): Boolean {
        var queued = false
        if (bleClient.isConnected) {
            bleClient.sendTextBitmap(areaId, x, y, w, h, fg, bg, mask, clear)
            queued = true
        }
        val server = bleServer
        if (server != null && server.isAdvertising) {
            server.sendTextBitmap(areaId, x, y, w, h, fg, bg, mask, clear)
            queued = true
        }
        return queued
    }
    // ---------- 高德 AIDL 引擎 ----------

    private val callback = object : ILinkSdkCallback.Stub() {
        override fun onAmapCallback(data: String?) {
            if (!data.isNullOrEmpty()) {
                handleNavigationData(data)
            }
        }

        override fun onAmapCallbackWithFd(metadata: String?, fd: ParcelFileDescriptor?) {
            if (fd == null) return
            try {
                FileInputStream(fd.fileDescriptor).use { input ->
                    val text = input.readBytes().toString(StandardCharsets.UTF_8)
                    handleNavigationData(text)
                }
            } catch (e: Exception) {
                Log.i(TAG, "fd read error: ${e.message}")
            } finally {
                try {
                    fd.close()
                } catch (_: Exception) {
                }
            }
        }
    }

    override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
        clearAmapBindTimeout()
        bindingRequested = false
        bound = true
        collecting.value = true
        control = ILinkSdkControl.Stub.asInterface(service)
        authenticateAndListen()
        updateNotification()
    }

    override fun onServiceDisconnected(name: ComponentName?) {
        clearAmapBindTimeout()
        bindingRequested = false
        bound = false
        collecting.value = false
        control = null
        active = false
        cmdJob?.cancel()
        cmdJob = null
        states.value = states.value.copy(amapConnected = false)
        updateStatusText("服务断开")
        mainHandler.post { pushBleSnapshot(buildBleSnapshot(states.value)) }
    }

    private fun registerListener() {
        try {
            val ok = control?.registerListener(callback) ?: false
            active = ok
            states.value = states.value.copy(amapConnected = ok)
            updateStatusText(if (ok) "已监听，请在高德地图开始导航" else "监听失败")
            if (ok) {
                collecting.value = true
                startCmdLoop()
        startStallWatchdog()
                mainHandler.post {
                    pushBleSnapshot(buildBleSnapshot(states.value))
                }
            } else {
                collecting.value = false
                navLinkFailures.value = navLinkFailures.value + 1L
            }
        } catch (e: Exception) {
            collecting.value = false
            updateStatusText("监听失败: ${e.message}")
            navLinkFailures.value = navLinkFailures.value + 1L
        }
    }

    private fun authenticateAndListen() {
        serviceScope.launch {
            val token = withContext(Dispatchers.IO) {
                try {
                    val response = control?.authenticate()
                    Log.i(TAG, "authenticate => $response")
                    parseToken(response)
                } catch (e: Exception) {
                    Log.i(TAG, "authenticate error: ${e.message}")
                    null
                }
            }
            authToken = token
            registerListener()
        }
    }

    private fun parseToken(response: String?): String? {
        if (response.isNullOrEmpty()) return null
        return try {
            val root = JSONObject(response)
            if (root.optString("status") != "success") return null
            root.optJSONObject("data")?.optString("token")?.takeIf { it.isNotEmpty() }
        } catch (e: Exception) {
            Log.i(TAG, "parse token failed: ${e.message}")
            null
        }
    }

    /** 断流看门狗: 导航中超过 8 秒收不到高德数据, 说明和高德的链路废了, 重新绑定。 */
    private fun startStallWatchdog() {
        stallJob?.cancel()
        stallJob = serviceScope.launch {
            while (isActive) {
                delay(3000)
                val nowMs = android.os.SystemClock.elapsedRealtime()
                val navOn = states.value.navActive
                if (!navOn || lastAmapFrameMs == 0L) continue
                val idle = nowMs - lastAmapFrameMs
                if (idle > 8000 && !bindingRequested) {
                    Log.w(TAG, "AMAP 断流 ${idle}ms -> 重新绑定高德")
                    lastAmapFrameMs = nowMs          // 避免重复触发
                    try { if (bound) unbindService(this@NaviRelayService) } catch (_: Exception) {}
                    bound = false
                    control = null
                    states.value = states.value.copy(navActive = false)
                    startDataCollectionInternal(reportFailure = false)
                }
            }
        }
    }

    private fun startCmdLoop() {
        cmdJob?.cancel()
        cmdJob = serviceScope.launch {
            while (isActive) {
                try {
                    val query = JSONObject()
                        .put("cmd", 5)
                        .put("requestId", requestId())
                        .put("data", JSONObject())
                    authToken?.let { query.put("token", it) }
                    withContext(Dispatchers.IO) {
                        val result = control?.execute(query.toString())
                        Log.i(TAG, "cmd5 => $result")
                    }
                } catch (_: Exception) {
                }
                delay(600)

                try {
                    val refresh = JSONObject()
                        .put("cmd", 7)
                        .put("requestId", requestId())
                        .put("data", JSONObject())
                    authToken?.let { refresh.put("token", it) }
                    withContext(Dispatchers.IO) {
                        val result = control?.execute(refresh.toString())
                        Log.i(TAG, "cmd7 => $result")
                    }
                } catch (_: Exception) {
                }
                delay(600)
            }
        }
    }

    private fun stopServiceAndListener() {
        clearAmapBindTimeout()
        try {
            control?.unregisterListener(callback)
        } catch (_: Exception) {
        }
        try {
            if (bound) unbindService(this)
        } catch (_: Exception) {
        }
        bound = false
        bindingRequested = false
        control = null
        authToken = null
        active = false
        states.value = states.value.copy(amapConnected = false)
    }

    private fun handleNavigationData(raw: String) {
        try {
            var plain = raw
            val root = JSONObject(raw)
            if (root.optBoolean("encrypted", false)) {
                plain = decryptContent(root.optString("content", ""))
            }
            val parsed = parseNavigation(plain)
            val nowE = android.os.SystemClock.elapsedRealtime()
            lastAmapFrameMs = nowE
            Log.i(TAG, "FRAME gap=" + (if (lastFrameElapsed == 0L) -1L else nowE - lastFrameElapsed))
            lastFrameElapsed = nowE
            Log.i(TAG, "data received: " + plain.take(160))
            mainHandler.post {
                val next = parsed.copy(
                    lastUpdateTime = formatNow(),
                    updateCount = states.value.updateCount + 1,
                    trafficPilotStatus = states.value.trafficPilotStatus,
                    trafficPilotText = states.value.trafficPilotText,
                    trafficPilotFresh = states.value.trafficPilotFresh,
                    cruiseGpsStatus = states.value.cruiseGpsStatus,
                    cruiseSpeedText = states.value.cruiseSpeedText,
                    cruiseLimitText = states.value.cruiseLimitText
                )
                states.value = next
                pushBleSnapshot(buildBleSnapshot(next))
                pushTextBitmaps(next, isNavActive(next))
                updateNotification()
                updateWakeLock()
            }
        } catch (e: Exception) {
            Log.i(TAG, "handle failed: ${e.message}")
        }
    }

    // JSON v2 快照（FFE1）
    private fun buildBleSnapshot(state: NaviUiState): String {
        val obj = JSONObject()
        obj.put("v", 2)
        obj.put("ts", System.currentTimeMillis())
        obj.put("clock", clockFormatter.format(Date()))
        obj.put("nav_active", if (isNavActive(state)) 1 else 0)
        obj.put("arrived", if (state.arrived) 1 else 0)
        obj.put("arrival_event", state.arrivalEventMs)
        obj.put("amap_connected", if (state.amapConnected) 1 else 0)
        obj.put("road", limitChars(state.road.ifEmpty { "-" }, MAX_ROAD_CHARS))
        obj.put("next_road", limitChars(state.nextRoad.ifEmpty { "-" }, MAX_ROAD_CHARS))
        obj.put("dist_m", state.remainingMetersRaw)
        obj.put("time_s", state.remainingSecondsRaw)
        obj.put("eta", state.arrival.ifEmpty { "-" })
        obj.put("spd", state.speedRaw)
        val cruise = currentCruiseSpeed()
        val cruiseLimit = currentCruiseLimit(state)
        obj.put("cr_spd", cruise?.tenthsKph ?: -1)
        obj.put("cr_ttl_ms", cruise?.remainingTtlMs ?: 0L)
        obj.put("cr_lim", cruiseLimit?.kph ?: -1)
        obj.put("cr_lim_ttl_ms", cruiseLimit?.ttlMs ?: 0L)
        obj.put("next_m", state.nextActionMetersRaw)
        obj.put("act", if (state.maneuverId > 0) state.maneuverId else -1)
        obj.put("lights", state.lightCountRaw)
        val pilot = currentTrafficPilot()
        val amapLightAge = System.currentTimeMillis() - state.trafficLightUpdateMs
        val amapLightFresh = !trafficPilotEnabled.value && isNavActive(state) && state.trafficLightUpdateMs > 0L &&
            amapLightAge in 0 until TRAFFIC_LIGHT_STALE_MS
        obj.put("tl_s", pilot?.seconds ?: if (amapLightFresh) state.trafficLightSecondsRaw else -1L)
        obj.put("tl_status", pilot?.wireStatus ?: if (amapLightFresh) state.trafficLightStatusRaw else -1)
        if (pilot != null) {
            obj.put("tl_src", 2)
            obj.put("tl_dir", pilot.direction)
            obj.put("tl_ttl_ms", pilot.remainingTtlMs)
        }
        // 限速保鲜 10 分钟: 久未更新视为失效, 避免新一段导航沿用上一段的限速
        val limitFresh = state.speedLimitKph > 0 &&
            (System.currentTimeMillis() - state.speedLimitTs) < 10 * 60 * 1000L
        obj.put("spd_limit", if (limitFresh) state.speedLimitKph else -1)
        // 路网页用: 坐标 + 航向 (高德 type16)
        obj.put("spd_limit_d", state.speedLimitDistM)
        obj.put("cam_n", state.cameraCount)
        obj.put("cam_d", state.cameraDistM)

        // 车道：最多 6 条，超过时取包含当前车道的窗口
        val lanes = buildLaneSnapshot(state)
        obj.put("lane_n", lanes.arrows.size)
        obj.put("lane_arrow", jsonArrayOfInts(lanes.arrows))
        obj.put("lane_opt", jsonArrayOfInts(lanes.opt))
        obj.put("lane_rec_dir", jsonArrayOfInts(lanes.recDir))
        obj.put("lane_cur", lanes.cur)
        obj.put("msg", filterMsg(state.broadcast))
        // 正常帧完整保留；超限先去掉 FFE2 已有的重复文字。极端超长导航帧
        // 仍会送出有界灯态心跳，保持接收端原导航状态，避免整包被 BLE 丢弃。
        return TrafficPilotWireBudget.finish(obj)
    }

    private data class LaneSnapshot(
        val arrows: IntArray,
        val opt: IntArray,
        val recDir: IntArray,
        val cur: Int
    )

    /**
     * 车道窗口选择：
     *  - 原始 <= 6 条：原样发送；
     *  - 原始 > 6 条：以当前车道为中心取 6 条窗口，窗口外的 lane_cur 记为 -1。
     */
    private fun buildLaneSnapshot(state: NaviUiState): LaneSnapshot {
        val total = state.laneArrows.size
        if (total <= 0) {
            return LaneSnapshot(IntArray(0), IntArray(0), IntArray(0), -1)
        }

        var start = 0
        if (total > MAX_LANE_SEND) {
            val cur = state.laneCur
            start = if (cur in 1..total) {
                (cur - 1 - MAX_LANE_SEND / 2).coerceIn(0, total - MAX_LANE_SEND)
            } else {
                0
            }
        }
        val end = minOf(total, start + MAX_LANE_SEND)
        val count = end - start
        val arrows = IntArray(count)
        val opt = IntArray(count)
        val recDir = IntArray(count)
        for (i in 0 until count) {
            arrows[i] = state.laneArrows[start + i]
            opt[i] = if (start + i < state.laneOpt.size) state.laneOpt[start + i] else 0
            recDir[i] = if (start + i < state.laneRecDir.size) state.laneRecDir[start + i] else 0
        }
        val cur = if (state.laneCur in (start + 1)..end) state.laneCur - start else -1
        return LaneSnapshot(arrows, opt, recDir, cur)
    }

    private fun jsonArrayOfInts(values: IntArray): JSONArray {
        val arr = JSONArray()
        for (v in values) arr.put(v)
        return arr
    }

    /** 纯标点/空白过滤：过滤后为空则 "-"，否则保留原文本 trim */
    private fun filterMsg(text: String): String {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return "-"
        if (MSG_PUNCTUATION.replace(trimmed, "").isEmpty()) return "-"
        return if (trimmed.length > MAX_MSG_CHARS) trimmed.take(MAX_MSG_CHARS) else trimmed
    }

    private fun limitChars(text: String, max: Int): String =
        if (text.length > max) text.take(max) else text

    /** nav_active：type4 之后 5 秒内有更新才算导航中 */
    private fun isNavActive(state: NaviUiState): Boolean =
        state.navActive && (System.currentTimeMillis() - state.lastNavUpdateMs < NAV_ACTIVE_TIMEOUT_MS)

    /**
     * 解析 next_lane / type14 的车道 JSON，归一化成
     * lane_arrow（back 优先，front 兜底）、lane_opt（有效类型 0..23 -> 1，255 -> 0）。
     */
    private fun applyLaneJson(state: NaviUiState, laneJson: String?) {
        if (laneJson.isNullOrBlank()) {
            clearLaneState(state)
            return
        }
        try {
            val obj = JSONObject(laneJson)
            val front = obj.optJSONArray("frontLane")
            val back = obj.optJSONArray("backLane")
            val optimal = obj.optJSONArray("optimalLane")
            var count = obj.optInt("laneCount", 0)
            if (count <= 0) {
                count = maxOf(
                    front?.length() ?: 0,
                    back?.length() ?: 0,
                    optimal?.length() ?: 0
                )
            }
            if (count <= 0) {
                clearLaneState(state)
                return
            }
            val arrows = IntArray(count)
            val opt = IntArray(count)
            val recDir = IntArray(count)
            val hasFrontData = front != null
            for (i in 0 until count) {
                val f = front?.optInt(i, -1) ?: -1
                val b = back?.optInt(i, -1) ?: -1
                // backLane 是车道方向码主字段：0=直行 1=左转 2=直左 3=右转 4=直右 ...
                arrows[i] = when {
                    b in 0..23 -> b
                    f in 0..23 -> f
                    else -> -1
                }
                // 官方 AMapLaneInfo 语义：backLane=可执行动作，frontLane=推荐动作。
                // frontLane 存在时是唯一权威来源；optimalLane 只做字段缺失兼容。
                val optimalType = optimal?.optInt(i, -1) ?: -1
                val recommendedType = when {
                    hasFrontData -> f
                    optimalType in 0..23 -> optimalType
                    else -> -1
                }
                opt[i] = if (recommendedType in 0..23) 1 else 0
                recDir[i] = laneDirectionMask(recommendedType)
            }
            if (arrows.none { it in 0..23 }) {
                clearLaneState(state)
                return
            }
            state.laneArrows = arrows
            state.laneOpt = opt
            state.laneRecDir = recDir
            state.laneTotal = count
            state.lastLaneUpdateMs = System.currentTimeMillis()
        } catch (e: Exception) {
            Log.i(TAG, "lane json parse failed: ${e.message}")
        }
    }

    private fun clearLaneState(state: NaviUiState) {
        state.lane = "-"
        state.laneArrows = IntArray(0)
        state.laneOpt = IntArray(0)
        state.laneRecDir = IntArray(0)
        state.laneCur = -1
        state.laneTotal = 0
        state.lastLaneUpdateMs = 0L
    }

    private fun laneDirectionMask(code: Int): Int = when (code) {
        0, 13 -> 1
        1, 5, 11, 14 -> 2
        2, 9, 16 -> 3
        3, 8, 12 -> 4
        4, 10 -> 5
        6, 17, 18, 20 -> 6
        7, 19 -> 7
        else -> 0
    }

    private fun roadText(state: NaviUiState): String =
        if (state.road.isBlank() || state.road == "-") "" else state.road

    private fun broadcastText(state: NaviUiState): String {
        val text = filterMsg(state.broadcast)
        return if (text == "-") "" else text
    }

    /** 主信息行：下一道路；距离由 ESP32 在图标右侧单独绘制。 */
    private fun mainInfoText(state: NaviUiState): String {
        return if (state.nextRoad.isBlank() || state.nextRoad == "-") "" else state.nextRoad
    }

    private fun parseNavigation(plain: String): NaviUiState {
        val state = states.value.copy()
        val wasArrived = state.arrived
        val previousArrivalEventMs = state.arrivalEventMs
        var arrivalSeen = false
        var activeSnapshotSeen = false
        var activeStateSeen = false
        try {
            val root = JSONObject(plain)
            val items = JSONArray(root.optString("datas", "[]"))
            for (i in 0 until items.length()) {
                val item = items.optJSONObject(i) ?: continue
                val data = item.opt("data")
                when (item.optInt("type", -1)) {
                    4 -> {
                        parseType4(state, data)
                        activeSnapshotSeen = true
                    }
                    5 -> parseType5(state, data)
                    8 -> parseType8(state, data)
                    14 -> parseType14(state, data)
                    12 -> parseType12(state, data)
                    16 -> parseType16(state, data)
                    27 -> parseType27(state, data)   // 当前路段限速 {maxSpeed,minSpeed}
                    21 -> parseType21(state, data)
                    200 -> when (parseType200(state, data)) {
                        1 -> activeStateSeen = true
                        2 -> arrivalSeen = true
                    }
                }
            }
        } catch (e: Exception) {
            Log.i(TAG, "parse navigation failed: ${e.message}")
        }
        // 高德可能会在下一段导航刚开始时短暂残留 isArrived=true。
        // 只有真正到达终点的 type4（动作15、剩余距离和时间均为0）
        // 才能让到达事件覆盖当前导航快照。
        if (arrivalSeen && activeSnapshotSeen &&
            !(state.maneuverId == 15 &&
              state.remainingMetersRaw <= 0L &&
              state.remainingSecondsRaw <= 0L)) {
            Log.i(TAG, "ignore stale isArrived while active navigation snapshot is present")
            arrivalSeen = false
        }
        // type4 是本批数据中的有效导航快照。即使后面的 type200 报告
        // naviState=0，也不能把同一批刚收到的导航快照覆盖成待机。
        if (!arrivalSeen && (activeSnapshotSeen || activeStateSeen)) {
            state.navActive = true
            state.arrived = false
            state.arrivalEventMs = 0L
            state.lastNavUpdateMs = System.currentTimeMillis()
        }
        // 同一回调可能同时包含 type4 和“已到达”事件；到达必须最后生效，
        // 不能依赖 datas 数组里的 type 排列顺序。
        if (arrivalSeen) {
            state.navActive = false
            state.arrived = true
            state.status = "已到达"
            if (wasArrived && previousArrivalEventMs > 0L) {
                // 同一到达事件可能随 type4 重复上报，不能重复刷新事件时间、
                // 否则 ESP32 的 10 秒停留会被不断重新计时。
                state.arrivalEventMs = previousArrivalEventMs
            } else if (state.arrivalEventMs <= 0L) {
                state.arrivalEventMs = System.currentTimeMillis()
            }
        }
        return state.copy()
    }

    private fun parseType4(state: NaviUiState, data: Any?) {
        val obj = toJsonObject(data)
        // type4 是导航主数据，收到即视为导航中
        state.navActive = true
        state.arrived = false
        state.arrivalEventMs = 0L
        state.status = "导航中"
        state.lastNavUpdateMs = System.currentTimeMillis()
        val incomingRoad = obj.optString("curRouteName").ifEmpty { "-" }
        if (state.road.isNotBlank() && state.road != "-" &&
            incomingRoad != "-" && state.road != incomingRoad
        ) {
            clearTrafficLight(state)
        }
        state.road = incomingRoad
        state.nextRoad = obj.optString("nextRouteName").ifEmpty { "-" }

        val remainDist = obj.optLong("routeRemainDist")
        state.remainingMeters = formatDistance(remainDist)
        state.remainingMetersRaw = if (obj.has("routeRemainDist")) remainDist else -1L

        val remainTime = obj.optLong("routeRemainTime")
        state.remainingTime = formatSeconds(remainTime)
        state.arrival = formatArrival(remainTime)
        state.remainingSecondsRaw = if (obj.has("routeRemainTime")) remainTime else -1L

        val speed = obj.optDouble("speed")
        state.speed = formatSpeed(speed)
        state.speedRaw = if (obj.has("speed")) speed else -1.0

        val segmentDist = obj.optLong("segmentRemainDist")
        val tbtDist = obj.optLong("drivenTBTDist")
        val displayMeters = if (segmentDist > 0) segmentDist else tbtDist
        state.nextActionMeters = formatDistance(displayMeters)
        state.nextActionMetersRaw = if (displayMeters > 0) displayMeters else -1L

        val lightCount = obj.optLong("routeRemainLightCount")
        state.lightCount = lightCount.toString()
        state.lightCountRaw = if (obj.has("routeRemainLightCount")) lightCount else -1L

        val rawManeuverId = obj.optInt("curManeuverID", -1)
        state.maneuverId = normalizeActionCode(rawManeuverId)
        if (state.maneuverId > 0) {
            state.nextAction = actionText(state.maneuverId) + "(#" + state.maneuverId + ")"
        }
        if (rawManeuverId != state.maneuverId) {
            Log.i(TAG, "action remap: $rawManeuverId -> ${state.maneuverId}")
        }

        val lane = obj.optJSONObject("laneMatchResult")
        if (lane != null && lane.optInt("laneCnt") > 0) {
            state.lane = "${lane.optInt("laneNum")}/${lane.optInt("laneCnt")}"
            // lane_cur：1-based；缺失或非法为 -1
            val laneNum = lane.optInt("laneNum", -1)
            state.laneCur = if (laneNum > 0) laneNum else -1
        } else {
            state.laneCur = -1
        }
        // laneCnt==0 或缺失时保留 type21 next_lane 的车道引导，避免被 "0/0" 覆盖
    }

    // type 5：机动动作 ID（低频；配合 CALIBRATE 日志校准 next_action 用）
    private fun parseType5(state: NaviUiState, data: Any?) {
        val obj = toJsonObject(data)
        val rawMid = obj.optInt("maneuverID", -1)
        val mid = normalizeActionCode(rawMid)
        val scene = obj.optInt("sceneCode", -1)
        if (mid > 0) {
            state.maneuverId = mid
            state.nextAction = actionText(mid) + "(#$mid)"
            Log.i(TAG, "type5 action=$mid raw=$rawMid sceneCode=$scene")
        }
    }

    // type 14：独立车道引导（结构与 type21 next_lane 相同，接近路口时推送）
    private fun parseType14(state: NaviUiState, data: Any?) {
        val laneJson = data?.toString()
        state.lane = renderLane(laneJson)
        applyLaneJson(state, laneJson)
    }

    // type 8：高德语音播报文本（如"前方两公里，经过泌阳服务区"）
    private fun parseType8(state: NaviUiState, data: Any?) {
        val obj = toJsonObject(data)
        val text = obj.optString("text").ifEmpty { return }
        state.broadcast = text
        Log.i(
            TAG,
            "CALIBRATE text=[$text] next_action=${state.nextAction} curManeuverID=${state.maneuverId} segDist=${state.nextActionMeters}"
        )
    }

    // type 200：导航全局状态（开始/结束/到达）
    private fun parseType200(state: NaviUiState, data: Any?): Int {
        val obj = toJsonObject(data)
        if (obj.optBoolean("isArrived", false)) {
            state.status = "已到达"
            state.navActive = false
            state.arrived = true
            return 2
        }
        val naviState = obj.optInt("naviState", -1)
        if (naviState in 0..4) {
            state.navActive = naviState in 1..4
            // 0=未开始，1=驾车，2=步行，3=骑行，4=导航中。
            // 进入任一活动状态都必须清除上一段导航的到达锁存。
            state.arrived = false
            state.arrivalEventMs = 0L
        }
        state.status = when (naviState) {
            0 -> "未开始导航"
            1 -> "导航中(驾车)"
            2 -> "导航中(步行)"
            3 -> "导航中(骑行)"
            4 -> "导航中"
            else -> "导航中"
        }
        return when {
            naviState in 1..4 -> 1
            naviState == 0 -> 0
            else -> -1
        }
    }

    private fun parseType12(state: NaviUiState, data: Any?) {
        val obj = toJsonObject(data)
        val infos = obj.optJSONArray("commonInfos") ?: return
        var sawExpiredLight = false
        for (i in 0 until infos.length()) {
            val info = infos.optJSONObject(i) ?: continue
            val statusInfos = info.optJSONArray("statusInfos") ?: continue
            for (j in 0 until statusInfos.length()) {
                val status = statusInfos.optJSONObject(j) ?: continue
                val remain = status.optLong("remainTime", -1L)
                val action = status.optInt("mainAction", -1)
                if (remain > 0) {
                    state.trafficLight = if (action >= 0) {
                        "${remain}秒 (动作$action)"
                    } else {
                        "${remain}秒"
                    }
                    state.trafficLightSecondsRaw = remain
                    state.trafficLightStatusRaw = status.optInt("status", -1)
                    state.trafficLightUpdateMs = System.currentTimeMillis()
                    return
                } else if (remain == 0L) {
                    sawExpiredLight = true
                }
            }
        }
        if (sawExpiredLight) clearTrafficLight(state)
    }

    private fun clearTrafficLight(state: NaviUiState) {
        state.trafficLight = "-"
        state.trafficLightSecondsRaw = -1L
        state.trafficLightStatusRaw = -1
        state.trafficLightUpdateMs = 0L
    }

    private fun parseType16(state: NaviUiState, data: Any?) {
        val obj = toJsonObject(data)
        val coords = obj.optJSONObject("coords")
        if (coords != null) {
            state.location = String.format(
                Locale.US,
                "%.6f, %.6f",
                coords.optDouble("lat"),
                coords.optDouble("lon")
            )
        }
        state.heading = String.format(Locale.US, "%.1f°", obj.optDouble("heading"))
        val speed = obj.optDouble("speed")
        if (speed >= 0) {
            state.speed = String.format(Locale.US, "%.0f km/h", speed)
            if (obj.has("speed")) state.speedRaw = speed
        }
    }

    /**
     * type 27：当前路段限速 {"maxSpeed":60,"minSpeed":0}
     * maxSpeed=0 表示该路段无明确限速，此时保留上一次有效值（限速不随秒变化，避免圆牌闪烁/消失）。
     */
    private fun parseType27(state: NaviUiState, data: Any?) {
        val obj = toJsonObject(data)
        val max = obj.optInt("maxSpeed", 0)
        val min = obj.optInt("minSpeed", 0)
        if (max > 0 && max <= 200) {
            state.speedLimitKph = max
            state.speedLimitDistM = 0L
            state.speedLimitTs = System.currentTimeMillis()
            Log.i(TAG, "type27 maxSpeed=" + max + " min=" + min)
        }
    }

    private fun parseType21(state: NaviUiState, data: Any?) {
        val obj = toJsonObject(data)
        val report = obj.optJSONObject("reportNaviData") ?: return
        val rawInfo = report.optString("navi_structured_info", "")
        if (rawInfo.isEmpty()) return

        val dump = mutableListOf<String>()
        val full = mutableListOf<String>()
        try {
            val arr = JSONArray(rawInfo)
            for (i in 0 until arr.length()) {
                val entry = arr.optJSONObject(i) ?: continue
                val key = entry.optString("actionKey").trim()
                val value: Any? = entry.opt("actionValue")
                if (key.isEmpty() || value == null || value == JSONObject.NULL) continue
                if (key == "roadlinks") continue // 路线几何编码，超大且 UI 用不到
                val raw = value.toString()
                dump.add("$key=" + raw.take(40))
                full.add("$key=$raw")
                structuredValue(state, key, raw)
            }
        } catch (e: Exception) {
            Log.i(TAG, "type21 parse failed: ${e.message}")
        }
        if (full.isNotEmpty()) {
            state.structuredInfo = dump.joinToString("  ").take(200)
            Log.i(TAG, "type21 keys: " + full.map { it.substringBefore("=") }.joinToString(","))
            Log.i(TAG, "type21 full: " + full.joinToString("; "))
        }
    }

    private fun structuredValue(state: NaviUiState, key: String, value: String) {
        when (key) {
            "remain_dist" -> value.toLongOrNull()?.let {
                state.remainingMeters = formatDistance(it)
                state.remainingMetersRaw = it
            }
            "remain_eta" -> value.toLongOrNull()?.let {
                state.remainingTime = formatSeconds(it)
                state.arrival = formatArrival(it)
                state.remainingSecondsRaw = it
            }
            "remain_trafficlight" -> {
                state.lightCount = value
                value.toLongOrNull()?.let { state.lightCountRaw = it }
            }
            "next_action" -> value.toIntOrNull()?.let {
                // type4 的 curManeuverID 每秒更新；type21 频率更低。
                // 有近期有效的 type4/type5 动作时，不允许 type21 的旧值覆盖。
                val type4Recent = state.lastNavUpdateMs > 0L &&
                    System.currentTimeMillis() - state.lastNavUpdateMs < 2000L
                if (!type4Recent || state.maneuverId <= 0) {
                    val mapped = normalizeActionCode(it)
                    state.nextAction = actionText(mapped) + "(#$mapped)"
                    state.maneuverId = mapped
                }
            }
            "next_lane" -> {
                state.lane = renderLane(value)
                applyLaneJson(state, value)
            }
            "speed_limit" -> {
                state.speedLimit = parseSpeedLimit(value)
                applySpeedLimitRaw(state, value)
            }
            "camera" -> {
                state.camera = parseCamera(value)
                applyCameraRaw(state, value)
            }
            "toll_gate" -> state.tollGate = parseTollGate(value)
            "congestion" -> state.congestion = parseCongestion(value)
            "next_serviceArea_dist" -> value.toLongOrNull()?.let {
                state.serviceArea = if (it > 0) formatDistance(it) else "-"
            }
        }
    }

    private fun normalizeActionCode(code: Int): Int = when (code) {
        65 -> 4  // 靠左/并道向左
        66 -> 5  // 靠右/并道向右
        else -> code
    }

    // 高德 AMapNaviIconType：9=直行，20=顺行，两者不同
    private fun actionText(code: Int): String = when (code) {
        1 -> "车辆"
        2 -> "左转"
        3 -> "右转"
        4 -> "左前方"
        5 -> "右前方"
        6 -> "左后方"
        7 -> "右后方"
        8 -> "左转掉头"
        9 -> "直行"
        10 -> "到达途经点"
        11 -> "进入环岛"
        12 -> "驶出环岛"
        13 -> "到达服务区"
        14 -> "到达收费站"
        15 -> "到达目的地"
        16 -> "进入隧道"
        17 -> "进入环岛(左行)"
        18 -> "驶出环岛(左行)"
        19 -> "右转掉头"
        20 -> "顺行"
        21 -> "小环岛左转"
        22 -> "小环岛右转"
        23 -> "小环岛直行"
        24 -> "小环岛掉头"
        25 -> "小环岛左转(左行)"
        26 -> "小环岛右转(左行)"
        27 -> "小环岛直行(左行)"
        28 -> "小环岛掉头(左行)"
        65 -> "靠左并道"
        66 -> "靠右并道"
        else -> "动作$code"
    }

    // next_lane：backLane 为车道方向码主字段（0=直 1=左 2=直左 3=右 4=直右...）
    private fun renderLane(laneJson: String?): String {
        if (laneJson.isNullOrBlank()) return "-"
        return try {
            val obj = JSONObject(laneJson)
            val count = obj.optInt("laneCount")
            if (count <= 0) return "-"
            val front = obj.optJSONArray("frontLane")
            val back = obj.optJSONArray("backLane")
            val optimal = obj.optJSONArray("optimalLane")
            val sb = StringBuilder("${count}道 ")
            for (i in 0 until count) {
                val f = front?.optInt(i, -1) ?: -1
                val b = back?.optInt(i, -1) ?: -1
                val code = when {
                    b in 0..23 -> b
                    f in 0..23 -> f
                    else -> -1
                }
                sb.append("[").append(laneArrow(code))
                if (optimal != null && optimal.optInt(i, 0) > 0) sb.append("★")
                sb.append("]")
            }
            sb.toString()
        } catch (e: Exception) {
            "-"
        }
    }

    // 高德车道方向码（独立枚举，不是转向位掩码）
    private fun laneArrow(code: Int): String = when (code) {
        -1 -> "?"
        0 -> "直"
        1 -> "左"
        2 -> "直左"
        3 -> "右"
        4 -> "直右"
        5 -> "左掉"
        6 -> "左右"
        7 -> "直左右"
        8 -> "右掉"
        9 -> "直左掉"
        10 -> "直右掉"
        11 -> "左左掉"
        12 -> "右右掉"
        13 -> "直"
        14 -> "左左掉"
        16 -> "直左左掉"
        17 -> "右左掉"
        18 -> "左左掉右"
        19 -> "直右左掉"
        20 -> "左右掉"
        21 -> "公交"
        23 -> "可变"
        255 -> "禁"
        else -> "?$code"
    }


    // 限速/电子眼: 除展示字符串外, 再解析出结构化数值供蓝牙下发
    private fun applySpeedLimitRaw(state: NaviUiState, json: String?) {
        if (json.isNullOrBlank()) return
        try {
            val arr = JSONObject(json).optJSONArray("roadFacility") ?: return
            var best: JSONObject? = null
            var bestDist = Long.MAX_VALUE
            for (i in 0 until arr.length()) {
                val f = arr.optJSONObject(i) ?: continue
                val d = f.optLong("distance", Long.MAX_VALUE)
                if (d < bestDist) { bestDist = d; best = f }
            }
            val max = best?.optInt("maxSpeed", 0) ?: 0
            if (max > 0) {
                state.speedLimitKph = max
                state.speedLimitDistM = if (bestDist == Long.MAX_VALUE) -1L else bestDist
                state.speedLimitTs = System.currentTimeMillis()
            }
        } catch (_: Exception) { }
    }

    private fun applyCameraRaw(state: NaviUiState, json: String?) {
        state.cameraCount = -1
        state.cameraDistM = -1L
        if (json.isNullOrBlank()) return
        try {
            val arr = JSONObject(json).optJSONArray("cameraExtData") ?: return
            if (arr.length() <= 0) return
            var nearest = Long.MAX_VALUE
            for (i in 0 until arr.length()) {
                val d = arr.optJSONObject(i)?.optLong("distance", Long.MAX_VALUE) ?: Long.MAX_VALUE
                if (d < nearest) nearest = d
            }
            state.cameraCount = arr.length()
            state.cameraDistM = if (nearest == Long.MAX_VALUE) -1L else nearest
        } catch (_: Exception) { }
    }

    // speed_limit：取最近一个限速牌
    private fun parseSpeedLimit(json: String?): String {
        if (json.isNullOrBlank()) return "-"
        return try {
            val arr = JSONObject(json).optJSONArray("roadFacility") ?: return "-"
            var best: JSONObject? = null
            var bestDist = Long.MAX_VALUE
            for (i in 0 until arr.length()) {
                val f = arr.optJSONObject(i) ?: continue
                val d = f.optLong("distance", Long.MAX_VALUE)
                if (d < bestDist) {
                    bestDist = d
                    best = f
                }
            }
            val max = best?.optInt("maxSpeed", 0) ?: 0
            if (max <= 0) return "-"
            if (bestDist != Long.MAX_VALUE) "${max} km/h(${formatDistance(bestDist)})" else "${max} km/h"
        } catch (e: Exception) {
            "-"
        }
    }

    // camera：电子眼数量 + 最近距离
    private fun parseCamera(json: String?): String {
        if (json.isNullOrBlank()) return "-"
        return try {
            val arr = JSONObject(json).optJSONArray("cameraExtData") ?: return "-"
            var nearest = Long.MAX_VALUE
            for (i in 0 until arr.length()) {
                val d = arr.optJSONObject(i)?.optLong("distance", Long.MAX_VALUE) ?: Long.MAX_VALUE
                if (d < nearest) nearest = d
            }
            if (nearest == Long.MAX_VALUE) return "-"
            "${arr.length()}个 最近${formatDistance(nearest)}"
        } catch (e: Exception) {
            "-"
        }
    }

    // toll_gate：取最近收费站（按距离）
    private fun parseTollGate(json: String?): String {
        if (json.isNullOrBlank()) return "-"
        return try {
            val arr = JSONObject(json).optJSONArray("tollGate") ?: return "-"
            var best: JSONObject? = null
            var bestDist = Long.MAX_VALUE
            for (i in 0 until arr.length()) {
                val g = arr.optJSONObject(i) ?: continue
                val d = g.optLong("travelDist", Long.MAX_VALUE)
                if (d < bestDist) {
                    bestDist = d
                    best = g
                }
            }
            val g = best ?: return "-"
            val name = g.optString("name").ifEmpty { "收费站" }
            val cost = g.optLong("cost")
            "$name ¥$cost"
        } catch (e: Exception) {
            "-"
        }
    }

    // congestion：拥堵长度 + 原因
    private fun parseCongestion(json: String?): String {
        if (json.isNullOrBlank()) return "-"
        return try {
            val obj = JSONObject(json)
            val arr = obj.optJSONArray("congestionData")
            val sb = StringBuilder()
            if (arr != null && arr.length() > 0) {
                var total = 0L
                for (i in 0 until arr.length()) {
                    val e = arr.optJSONObject(i) ?: continue
                    total += e.optLong("distance", e.optLong("length", 0L))
                }
                if (total > 0) sb.append("拥堵").append(formatDistance(total))
            }
            val cause = obj.optString("causeDesc")
            if (cause.isNotEmpty()) {
                if (sb.isNotEmpty()) sb.append(" ")
                sb.append(cause)
            }
            sb.toString().ifEmpty { "-" }
        } catch (e: Exception) {
            "-"
        }
    }

    private fun decryptContent(base64: String): String {
        val raw = Base64.decode(base64, Base64.DEFAULT)
        val buffer = ByteBuffer.wrap(raw).order(ByteOrder.BIG_ENDIAN)

        val idBytes = ByteArray(buffer.int)
        buffer.get(idBytes)
        val aad = String(idBytes, StandardCharsets.UTF_8)

        val keyBytes = ByteArray(buffer.int)
        buffer.get(keyBytes)

        val payload = ByteArray(buffer.remaining())
        buffer.get(payload)

        val iv = Arrays.copyOfRange(payload, 0, 12)
        // Java 的 GCM doFinal 需要密文末尾自带 16 字节 tag，不能像 .NET 那样单独传 tag。
        val cipherTextWithTag = Arrays.copyOfRange(payload, 12, payload.size)

        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.DECRYPT_MODE,
            SecretKeySpec(keyBytes, "AES"),
            GCMParameterSpec(128, iv)
        )
        cipher.updateAAD(aad.toByteArray(StandardCharsets.UTF_8))
        return String(cipher.doFinal(cipherTextWithTag), StandardCharsets.UTF_8)
    }

    private fun toJsonObject(value: Any?): JSONObject = when (value) {
        is JSONObject -> value
        is String -> JSONObject(value)
        else -> JSONObject()
    }

    private fun formatDistance(meters: Long): String {
        if (meters < 0) return "-"
        return if (meters >= 1000) {
            String.format(Locale.US, "%.1f km", meters / 1000.0)
        } else {
            "${meters} m"
        }
    }

    private fun formatSeconds(seconds: Long): String {
        if (seconds < 0) return "-"
        val minutes = seconds / 60
        val remainder = seconds % 60
        return if (minutes > 0) "${minutes}分${remainder}秒" else "${remainder}秒"
    }

    private fun formatSpeed(kph: Double): String {
        if (kph < 0) return "-"
        return String.format(Locale.US, "%.0f km/h", kph)
    }

    private fun requestId(): Int = (System.currentTimeMillis() % 100000L).toInt()

    private val timeFormatter = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
    private val clockFormatter = SimpleDateFormat("HH:mm", Locale.US)
    private val MSG_PUNCTUATION = Regex("[\\s，。、！？；：,.!?;:]+")

    private fun formatNow(): String = timeFormatter.format(Date())

    private fun formatArrival(seconds: Long): String {
        if (seconds < 0) return "-"
        return SimpleDateFormat("HH:mm", Locale.US).format(Date(System.currentTimeMillis() + seconds * 1000))
    }

    private fun updateStatusText(text: String) {
        mainHandler.post {
            states.value = states.value.copy(status = text)
            updateNotification()
        }
    }

    /** 周期检查：导航数据停止 5 秒后自动置 nav_active=0，让 ESP32 回到待机页 */
    private val stateCheckTask = object : Runnable {
        override fun run() {
            if (!started) return
            refreshTrafficPilot(sendSnapshot = true)
            refreshCruise(sendSnapshot = true)
            val s = states.value
            val now = System.currentTimeMillis()
            var next = s
            var changed = false
            if (s.navActive && now - s.lastNavUpdateMs > NAV_ACTIVE_TIMEOUT_MS) {
                next = next.copy(navActive = false)
                changed = true
            }
            val hasTrafficLight = next.trafficLightSecondsRaw >= 0L ||
                next.trafficLightStatusRaw >= 0 ||
                next.trafficLight != "-"
            val trafficLightExpired = next.trafficLightUpdateMs > 0L &&
                now - next.trafficLightUpdateMs > TRAFFIC_LIGHT_STALE_MS
            if (hasTrafficLight && (!next.navActive || trafficLightExpired)) {
                val cleared = next.copy()
                clearTrafficLight(cleared)
                next = cleared
                changed = true
            }
            // 车道引导结束：导航停止或 3 秒内无新的车道数据 → 清空，让 ESP32 回到剩余时间/距离栏
            if (next.laneArrows.isNotEmpty() &&
                (!next.navActive || now - next.lastLaneUpdateMs > LANE_STALE_MS)
            ) {
                next = next.copy(
                    laneArrows = IntArray(0),
                    laneOpt = IntArray(0),
                    laneCur = -1,
                    laneTotal = 0,
                    lastLaneUpdateMs = 0L
                )
                changed = true
            }
            if (changed) {
                states.value = next
                pushBleSnapshot(buildBleSnapshot(next))
                pushTextBitmaps(next, isNavActive(next))
                updateNotification()
            }
            LockDiagnostics.onServiceTick(this@NaviRelayService, bleClient.isConnected,
                wakeLock?.isHeld == true, cruiseLocationForeground)
            mainHandler.postDelayed(this, 500)
        }
    }
}
