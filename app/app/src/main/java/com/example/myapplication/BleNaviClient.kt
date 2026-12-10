package com.example.myapplication

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.ParcelUuid
import android.os.SystemClock
import android.util.Log
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** 扫描列表中的一台设备 */
data class BleDeviceInfo(
    val name: String,
    val address: String,
    val rssi: Int,
    val device: BluetoothDevice
)

/**
 * BLE 主机（Central）：App 主动扫描并连接 ESP32 外设，向其写入导航 JSON（FFE1）
 * 与中文 1-bit 位图分块（FFE2）。
 *
 * 与 BleNaviServer（旧“App 广播、ESP32 扫描连接”兼容模式）方向相反：
 * 本类由 App 扫描/连接，因此 ESP32 侧需要切换为外设（peripheral）——
 * 广播 FFE0 服务，并提供可写（WRITE_NO_RESPONSE）的 FFE1/FFE2 特征。
 */
class BleNaviClient(private val context: Context) {

    companion object {
        private const val TAG = "BleNaviClient"

        val SERVICE_UUID_VALUE: UUID = UUID.fromString("0000FFE0-0000-1000-8000-00805F9B34FB")
        val CHARACTERISTIC_UUID_VALUE: UUID = UUID.fromString("0000FFE1-0000-1000-8000-00805F9B34FB")
        val TEXT_CHARACTERISTIC_UUID_VALUE: UUID = UUID.fromString("0000FFE2-0000-1000-8000-00805F9B34FB")

        /** 扫描目标名称前缀：ESP32 广播名必须以该字符串开头才显示 */
        const val DEVICE_NAME_PREFIX = "NaviRelay-"

        /** JSON 写入上限（MTU 517 下留余量） */
        private const val MAX_JSON_BYTES = 500

        /** FFE2 单包 payload 上限（24 + 480 = 504，适配 MTU 517） */
        private const val TEXT_MAX_PAYLOAD = 480
        private const val TEXT_CHUNK_INTERVAL_MS = 45L
        private const val JSON_MIN_GAP_MS = 30L
        private const val MIN_SEND_INTERVAL_MS = 80L
        private const val HEARTBEAT_INTERVAL_MS = 3_000L

        fun requiredPermissions(): Array<String> =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                arrayOf(
                    Manifest.permission.BLUETOOTH_SCAN,
                    Manifest.permission.BLUETOOTH_CONNECT
                )
            } else {
                arrayOf(
                    Manifest.permission.BLUETOOTH,
                    Manifest.permission.BLUETOOTH_ADMIN,
                    Manifest.permission.ACCESS_FINE_LOCATION
                )
            }

        fun hasPermissions(context: Context): Boolean =
            requiredPermissions().all { p ->
                context.checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED
            }
    }

    enum class Phase {
        IDLE, PERMISSION_MISSING, BLUETOOTH_OFF, SCANNING, CONNECTING, CONNECTED, DISCONNECTED, STOPPED, ERROR
    }

    data class BleStatus(
        val phase: Phase = Phase.IDLE,
        val deviceName: String = "-",
        val error: String? = null
    ) {
        fun uiText(): String = when (phase) {
            Phase.IDLE -> "未连接"
            Phase.PERMISSION_MISSING -> "缺少权限"
            Phase.BLUETOOTH_OFF -> "蓝牙未开启"
            Phase.SCANNING -> "扫描中..."
            Phase.CONNECTING -> "正在连接($deviceName)"
            Phase.CONNECTED -> "已连接($deviceName)"
            Phase.DISCONNECTED -> "已断开"
            Phase.STOPPED -> "已停止"
            Phase.ERROR -> "错误: ${error ?: "未知"}"
        }
    }

    private data class TextPacket(val bytes: ByteArray)

    /** 专用 BLE 线程: 扫描/连接等系统调用在熄屏时可能长时间阻塞, 绝不能占用主线程 */
    private val bleThread = HandlerThread("ble-ops").apply { start() }
    private val bleHandler = Handler(bleThread.looper)

    private val mainHandler = Handler(Looper.getMainLooper())
    private val devicesMap = ConcurrentHashMap<String, BleDeviceInfo>()
    private val textQueue = ArrayDeque<TextPacket>()
    private var textDraining = false
    private val lastWriteAt = AtomicLong(0L)
    private val lastAnyWriteAt = AtomicLong(0L)
    private var jsonRetry = 0
    private var reconnectAttempts = 0
    /** 记住上次连过的设备, 熄屏时用 autoConnect 后台重连(不依赖扫描, 扫描在熄屏时会被系统限制) */
    private var lastDevice: BluetoothDevice? = null
    private var lastDeviceAddress: String? = null

    /** 全局限速: 两条特征值的写操作共用同一个时间闸门, 避免 GATT 队列被打满整包丢弃。 */
    private fun acquireWriteSlot(minGapMs: Long): Long {
        val now = SystemClock.elapsedRealtime()
        val gap = now - lastAnyWriteAt.get()
        if (gap < minGapMs) return minGapMs - gap
        lastAnyWriteAt.set(now)
        return 0L
    }
    @Volatile
    private var pendingSnapshot: String? = null
    private val started = AtomicBoolean(false)

    /** 节流期间只保留最新快照，窗口结束后补发，避免车道结束事件被丢弃。 */
    private val snapshotDrainTask = object : Runnable {
        override fun run() {
            val json = pendingSnapshot ?: return
            val wait = MIN_SEND_INTERVAL_MS - (SystemClock.elapsedRealtime() - lastWriteAt.get())
            if (wait > 0) {
                mainHandler.postDelayed(this, wait)
                return
            }
            val gate = acquireWriteSlot(JSON_MIN_GAP_MS)
            if (gate > 0) {
                mainHandler.postDelayed(this, gate)
                return
            }
            pendingSnapshot = null
            writeJson(json)
        }
    }

    private var bluetoothManager: BluetoothManager? = null
    private var adapter: BluetoothAdapter? = null
    private var scanner: BluetoothLeScanner? = null
    private var gatt: BluetoothGatt? = null
    private var jsonCharacteristic: BluetoothGattCharacteristic? = null
    private var textCharacteristic: BluetoothGattCharacteristic? = null
    private var jsonWriteType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
    private var textWriteType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
    private var scanning = false
    private var connected = false

    private var status = BleStatus()

    /** 状态变化回调（主线程） */
    var statusListener: ((BleStatus) -> Unit)? = null

    /** 扫描设备列表变化回调（主线程） */
    var devicesListener: ((List<BleDeviceInfo>) -> Unit)? = null

    /** 连接成功且 FFE1/FFE2 就绪回调（主线程），用于重推当前文字位图 */
    var connectedListener: (() -> Unit)? = null

    val isConnected: Boolean get() = connected
    /** BLE 客户端是否处于启用状态(断线但仍在重连时也为 true) */
    val isStarted: Boolean get() = started.get()
    val connectedDeviceName: String get() = status.deviceName
    val currentStatus: BleStatus get() = status

    /** 连接就绪后周期保活；间隔用单调时钟，报文仍带手机时间。 */
    private val heartbeatTask = object : Runnable {
        override fun run() {
            if (!started.get() || !connected) return
            if (SystemClock.elapsedRealtime() - lastWriteAt.get() >= HEARTBEAT_INTERVAL_MS) {
                writeJson(heartbeatJson())
            }
            mainHandler.postDelayed(this, HEARTBEAT_INTERVAL_MS)
        }
    }

    /** 用系统后台连接(autoConnect=true)重连: 熄屏/休眠时也能连, 不依赖扫描。 */
    @SuppressLint("MissingPermission")
    private fun autoReconnect(address: String) {
        try {
            val dev = lastDevice?.takeIf { it.address == address }
                ?: adapter?.getRemoteDevice(address)
            if (dev == null) { startScan(); return }
            disconnectInternal()
            updateStatus(BleStatus(Phase.CONNECTING, deviceName = deviceNameOf(dev)))
            gatt = dev.connectGatt(context.applicationContext, true, gattCallback)
        } catch (e: Exception) {
            Log.w(TAG, "autoReconnect failed: ${e.message}")
            startScan()
        }
    }

    /** 重连看门狗: 只要启用中且没连上, 每 5 秒重新扫一次(手机休眠时也能靠唤醒锁继续跑)。 */
    private val reconnectWatchdog = object : Runnable {
        override fun run() {
            if (!started.get()) return
            LockDiagnostics.onBleWorkerTick()
            if (!connected && gatt == null) {
                val addr = lastDeviceAddress ?: lastDevice?.address
                if (addr != null) {
                    Log.i(TAG, "重连看门狗: autoConnect 后台重连 $addr")
                    autoReconnect(addr)
                } else {
                    Log.i(TAG, "重连看门狗: 未连接, 重新扫描")
                    startScan()
                }
            }
            bleHandler.postDelayed(this, 5_000L)
        }
    }

    /** 位图队列泵：每 20ms 写一包，保证顺序 */
    private val textDrainTask = object : Runnable {
        override fun run() {
            val gate = acquireWriteSlot(JSON_MIN_GAP_MS)
            if (gate > 0) {
                mainHandler.postDelayed(this, gate)
                return
            }
            val item = synchronized(textQueue) { textQueue.pollFirst() }
            if (item == null) {
                textDraining = false
                return
            }
            writeTextPacket(item.bytes)
            mainHandler.postDelayed(this, TEXT_CHUNK_INTERVAL_MS)
        }
    }

    @SuppressLint("MissingPermission")
    fun startScan(): Boolean {
        val manager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        bluetoothManager = manager
        val btAdapter = manager?.adapter
        if (btAdapter == null) {
            updateStatus(BleStatus(Phase.ERROR, error = "设备不支持蓝牙"))
            return false
        }
        adapter = btAdapter
        if (!hasPermissions(context)) {
            updateStatus(BleStatus(Phase.PERMISSION_MISSING, error = "缺少BLE权限"))
            return false
        }
        if (!btAdapter.isEnabled) {
            updateStatus(BleStatus(Phase.BLUETOOTH_OFF, error = "蓝牙未开启"))
            return false
        }
        started.set(true)
        bleHandler.removeCallbacks(reconnectWatchdog)
        bleHandler.postDelayed(reconnectWatchdog, 5_000L)
        if (scanning) return true
        // 每次都是独立的一次扫描，不能把上一轮找到、但当前不在线的设备继续显示出来。
        clearDevices()
        val leScanner = btAdapter.bluetoothLeScanner
        if (leScanner == null) {
            updateStatus(BleStatus(Phase.ERROR, error = "不支持BLE扫描"))
            return false
        }
        scanner = leScanner
        try {
            // 不再按 FFE0 服务过滤（ESP32 广播包可能不带 128 位 UUID），改为扫描后按名称筛选
            val filters = emptyList<ScanFilter>()
            val settings = ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                .build()
            scanning = true
            updateStatus(BleStatus(Phase.SCANNING))
            leScanner.startScan(filters, settings, scanCallback)
            mainHandler.removeCallbacks(reconnectWatchdog)
            return true
        } catch (e: Exception) {
            scanning = false
            Log.w(TAG, "startScan failed: ${e.message}")
            updateStatus(BleStatus(Phase.ERROR, error = "扫描启动异常: ${e.message}"))
            return false
        }
    }

    @SuppressLint("MissingPermission")
    fun stopScan() {
        if (scanning) {
            scanning = false
            try {
                scanner?.stopScan(scanCallback)
            } catch (e: Exception) {
                Log.w(TAG, "stopScan failed: ${e.message}")
            }
        }
        clearDevices()
    }

    fun clearDevices() {
        devicesMap.clear()
        notifyDevices()
    }

    @SuppressLint("MissingPermission")
    fun connect(device: BluetoothDevice) {
        lastDevice = device
        lastDeviceAddress = device.address
        stopScan()
        disconnectInternal()
        updateStatus(BleStatus(Phase.CONNECTING, deviceName = deviceNameOf(device)))
        gatt = try {
            device.connectGatt(context.applicationContext, false, gattCallback)
        } catch (e: Exception) {
            Log.w(TAG, "connectGatt failed: ${e.message}")
            updateStatus(BleStatus(Phase.ERROR, error = "连接失败: ${e.message}"))
            null
        }
    }

    @SuppressLint("MissingPermission")
    fun disconnect() {
        connected = false
        disconnectInternal()
        clearDevices()
        updateStatus(BleStatus(Phase.DISCONNECTED))
    }

    fun stop() {
        started.set(false)
        mainHandler.removeCallbacks(heartbeatTask)
        mainHandler.removeCallbacks(textDrainTask)
        mainHandler.removeCallbacks(snapshotDrainTask)
        pendingSnapshot = null
        stopScan()
        disconnectInternal()
        textDraining = false
        synchronized(textQueue) { textQueue.clear() }
        updateStatus(BleStatus(Phase.STOPPED))
    }

    /** 推送导航快照（节流期间保留最后一份），只写 FFE1 */
    fun sendSnapshot(json: String) {
        if (!connected) return
        pendingSnapshot = json
        mainHandler.removeCallbacks(snapshotDrainTask)
        val wait = (MIN_SEND_INTERVAL_MS -
            (SystemClock.elapsedRealtime() - lastWriteAt.get())).coerceAtLeast(0L)
        mainHandler.postDelayed(snapshotDrainTask, wait)
    }

    /** 推送 2-bit 灰度文字位图（FFE2），分块写入 FFE2 */
    fun sendTextBitmap(
        areaId: Int,
        x: Int,
        y: Int,
        w: Int,
        h: Int,
        fgRgb565: Int,
        bgRgb565: Int,
        mask: ByteArray?,
        clear: Boolean = false
    ) {
        if (!connected) return
        val payload = if (clear) ByteArray(0) else (mask ?: ByteArray(0))
        val chunkTotal = if (payload.isEmpty()) {
            1
        } else {
            (payload.size + TEXT_MAX_PAYLOAD - 1) / TEXT_MAX_PAYLOAD
        }
        for (index in 0 until chunkTotal) {
            val from = index * TEXT_MAX_PAYLOAD
            val to = minOf(payload.size, from + TEXT_MAX_PAYLOAD)
            val chunk = if (payload.isEmpty()) ByteArray(0) else payload.copyOfRange(from, to)
            var flags = 0
            if (index == chunkTotal - 1) flags = flags or 0x01
            if (clear) flags = flags or 0x02
            val packet = buildTextPacket(areaId, flags, x, y, if (clear) 0 else w, if (clear) 0 else h, fgRgb565, bgRgb565, index, chunkTotal, chunk)
            enqueueText(packet)
        }
    }

    private fun buildTextPacket(
        areaId: Int,
        flags: Int,
        x: Int,
        y: Int,
        w: Int,
        h: Int,
        fg: Int,
        bg: Int,
        chunkIndex: Int,
        chunkTotal: Int,
        payload: ByteArray
    ): ByteArray {
        val buf = java.nio.ByteBuffer.allocate(24 + payload.size).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        buf.put(0x4E.toByte())
        buf.put(0x42.toByte())
        buf.put(2)
        buf.put(1)
        buf.put(areaId.toByte())
        buf.put(flags.toByte())
        buf.putShort(x.toShort())
        buf.putShort(y.toShort())
        buf.putShort(w.toShort())
        buf.putShort(h.toShort())
        buf.putShort(fg.toShort())
        buf.putShort(bg.toShort())
        buf.putShort(chunkIndex.toShort())
        buf.putShort(chunkTotal.toShort())
        buf.putShort(payload.size.toShort())
        buf.put(payload)
        return buf.array()
    }

    private fun enqueueText(packet: ByteArray) {
        synchronized(textQueue) { textQueue.addLast(TextPacket(packet)) }
        if (!textDraining) {
            textDraining = true
            mainHandler.post(textDrainTask)
        }
    }

    /** 兼容 API 33+ 的三参 writeCharacteristic；旧版本走 1 参写法 */
    @SuppressLint("MissingPermission")
    private fun writeCharacteristicCompat(
        char: BluetoothGattCharacteristic,
        bytes: ByteArray,
        type: Int
    ): Boolean {
        val g = gatt ?: return false
        val result = try {
            char.writeType = type
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                g.writeCharacteristic(char, bytes, type) == BluetoothStatusCodes.SUCCESS
            } else {
                @Suppress("DEPRECATION")
                run {
                    char.value = bytes
                    g.writeCharacteristic(char)
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "write error: ${e.message}")
            false
        }
        LockDiagnostics.onGattResult(result)
        return result
    }
    private fun writeTextPacket(bytes: ByteArray) {
        val char = textCharacteristic ?: return
        if (!connected) return
        try {
            val ok = writeCharacteristicCompat(char, bytes, textWriteType)
            if (!ok) Log.w(TAG, "FFE2 write failed (${bytes.size}B)")
        } catch (e: Exception) {
            Log.w(TAG, "FFE2 write error: ${e.message}")
        }
    }

    @SuppressLint("MissingPermission")
    private fun writeJson(json: String) {
        val char = jsonCharacteristic ?: return
        if (!connected) return
        // 每次真正提交写入时扣除排队时间；重试仍保留原 json/ts，不能续期。
        val bytes = TrafficPilotWireBudget.forSend(json, System.currentTimeMillis())
            .toByteArray(Charsets.UTF_8)
        if (bytes.size > MAX_JSON_BYTES) {
            Log.w(TAG, "JSON too large: ${bytes.size}B, dropping")
            return
        }
        lastWriteAt.set(SystemClock.elapsedRealtime())
        try {
            val ok = writeCharacteristicCompat(char, bytes, jsonWriteType)
            if (ok) {
                jsonRetry = 0
            } else {
                jsonRetry++
                Log.w(TAG, "FFE1 write failed (${bytes.size}B) retry=$jsonRetry")
                if (jsonRetry <= 4 && pendingSnapshot == null) {
                    pendingSnapshot = json
                    mainHandler.postDelayed(snapshotDrainTask, 60)
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "FFE1 write error: ${e.message}")
        }
    }

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, statusCode: Int, newState: Int) {
            when (newState) {
                BluetoothProfile.STATE_CONNECTED -> {
                    Log.i(TAG, "connected: ${deviceNameOf(g.device)}")
                    reconnectAttempts = 0
                    // 请求大 MTU（ESP32 外设建议支持 ≥517）
                    try {
                        g.requestMtu(517)
                    } catch (e: Exception) {
                        Log.w(TAG, "requestMtu failed: ${e.message}")
                        g.discoverServices()
                    }
                }

                BluetoothProfile.STATE_DISCONNECTED -> {
                    Log.i(TAG, "disconnected: ${deviceNameOf(g.device)}")
                    connected = false
                    mainHandler.removeCallbacks(heartbeatTask)
                    gatt?.close()
                    gatt = null
                    jsonCharacteristic = null
                    textCharacteristic = null
                    clearDevices()
                    updateStatus(BleStatus(Phase.DISCONNECTED, deviceName = deviceNameOf(g.device)))
                    scheduleReconnect()
                }
            }
        }

        /** 掉线自动重连: 0.5s/1s/1.5s... 最多 5s 一次, 直到连上或停止服务。 */
        private fun scheduleReconnect() {
            if (!started.get()) return
            reconnectAttempts++
            val delay = minOf(500L * reconnectAttempts, 5000L)
            Log.i(TAG, "自动重连 第${reconnectAttempts}次, ${delay}ms 后开始扫描")
            bleHandler.postDelayed({
                if (started.get() && !connected) {
                    val addr = lastDeviceAddress ?: lastDevice?.address
                    if (addr != null) autoReconnect(addr) else startScan()
                }
            }, delay)
        }

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, statusCode: Int) {
            Log.i(TAG, "MTU=$mtu status=$statusCode")
            g.discoverServices()
        }

        override fun onServicesDiscovered(g: BluetoothGatt, statusCode: Int) {
            if (statusCode != BluetoothGatt.GATT_SUCCESS) {
                Log.w(TAG, "discoverServices failed: $statusCode")
                return
            }
            val service = g.getService(SERVICE_UUID_VALUE)
            if (service == null) {
                Log.w(TAG, "FFE0 service not found")
                updateStatus(BleStatus(Phase.ERROR, error = "未找到 FFE0 服务"))
                return
            }
            val jsonChar = service.getCharacteristic(CHARACTERISTIC_UUID_VALUE)
            val textChar = service.getCharacteristic(TEXT_CHARACTERISTIC_UUID_VALUE)
            if (jsonChar == null || textChar == null) {
                Log.w(TAG, "FFE1/FFE2 not found")
                updateStatus(BleStatus(Phase.ERROR, error = "未找到 FFE1/FFE2 特征"))
                return
            }
            jsonCharacteristic = jsonChar
            textCharacteristic = textChar
            jsonWriteType = pickWriteType(jsonChar)
            textWriteType = pickWriteType(textChar)
            connected = true
            updateStatus(BleStatus(Phase.CONNECTED, deviceName = deviceNameOf(g.device)))
            // 连接确认：带手机时间
            writeJson(heartbeatJson())
            mainHandler.post {
                // The ready connection owns exactly one periodic heartbeat.
                mainHandler.removeCallbacks(heartbeatTask)
                if (started.get() && connected) {
                    mainHandler.postDelayed(heartbeatTask, HEARTBEAT_INTERVAL_MS)
                    connectedListener?.invoke()
                }
            }
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, statusCode: Int) {
            LockDiagnostics.onGattCallback(statusCode == BluetoothGatt.GATT_SUCCESS)
            if (statusCode != BluetoothGatt.GATT_SUCCESS) {
                Log.w(TAG, "write ${characteristic.uuid} failed: $statusCode")
            }
        }
    }

    private fun pickWriteType(char: BluetoothGattCharacteristic): Int {
        val props = char.properties
        return if (props and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE != 0) {
            BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
        } else {
            BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        }
    }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult?) {
            result?.let { addIfMatched(it) }
        }

        override fun onBatchScanResults(results: MutableList<ScanResult>?) {
            results?.forEach { addIfMatched(it) }
            notifyDevices()
        }

        override fun onScanFailed(errorCode: Int) {
            scanning = false
            updateStatus(BleStatus(Phase.ERROR, error = "扫描失败(code=$errorCode)"))
        }
    }

    /** 只有名称以 NaviRelay- 开头才加入设备列表。 */
    private fun addIfMatched(result: ScanResult) {
        val device = result.device ?: return
        val name = result.scanRecord?.deviceName?.takeIf { it.isNotBlank() }
            ?: runCatching { device.name }.getOrNull()?.takeIf { it.isNotBlank() }
        val deviceName = name ?: return
        if (!deviceName.startsWith(DEVICE_NAME_PREFIX, ignoreCase = true)) return
        devicesMap[device.address ?: ""] =
            BleDeviceInfo(deviceName, device.address ?: "-", result.rssi, device)
        notifyDevices()
    }

    private fun notifyDevices() {
        val list = devicesMap.values.sortedByDescending { it.rssi }.toList()
        mainHandler.post { devicesListener?.invoke(list) }
    }

    private fun heartbeatJson(): String {
        val now = System.currentTimeMillis()
        val clock = SimpleDateFormat("HH:mm", Locale.US).format(Date(now))
        return "{\"v\":2,\"ts\":$now,\"clock\":\"$clock\",\"status\":\"connected\"}"
    }

    private fun deviceNameOf(device: BluetoothDevice?): String {
        if (device == null) return "-"
        return runCatching { device.name }.getOrNull()?.takeIf { it.isNotBlank() } ?: (device.address ?: "-")
    }

    @SuppressLint("MissingPermission")
    private fun disconnectInternal() {
        mainHandler.removeCallbacks(heartbeatTask)
        mainHandler.removeCallbacks(snapshotDrainTask)
        pendingSnapshot = null
        try {
            gatt?.disconnect()
        } catch (e: Exception) {
            Log.w(TAG, "disconnect failed: ${e.message}")
        }
        try {
            gatt?.close()
        } catch (e: Exception) {
            Log.w(TAG, "gatt close failed: ${e.message}")
        }
        gatt = null
        jsonCharacteristic = null
        textCharacteristic = null
        connected = false
    }

    private fun updateStatus(newStatus: BleStatus) {
        status = newStatus
        statusListener?.let { listener ->
            mainHandler.post { listener(newStatus) }
        }
    }
}
