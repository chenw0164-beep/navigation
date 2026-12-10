package com.example.myapplication

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.example.myapplication.ui.theme.MyApplicationTheme
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlin.math.roundToInt

private const val DEFAULT_CARD_OPACITY = 0.7f
private const val MIN_CARD_OPACITY = 0.1f
private val STATUS_RED = Color(0xFFDC2626)
private val STATUS_GREEN = Color(0xFF15803D)
private val STATUS_AMBER = Color(0xFFD97706)

class MainActivity : ComponentActivity() {

    private var service by mutableStateOf<NaviRelayService?>(null)
    private var bound = false
    private var homeTitle by mutableStateOf(DEFAULT_HOME_TITLE)
    private var cardOpacity by mutableFloatStateOf(DEFAULT_CARD_OPACITY)
    private var backgroundReadiness by mutableStateOf(BackgroundReadiness())
    private var showBackgroundLocationDialog by mutableStateOf(false)

    private val uiPrefs by lazy { getSharedPreferences("ui_prefs", Context.MODE_PRIVATE) }

    private val conn = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val connectedService = (binder as? NaviRelayService.LocalBinder)?.service
            service = connectedService
            bound = true
            connectedService?.autoConnectEsp()
            connectedService?.autoConnectAmap()
            if (lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)) {
                connectedService?.startCruiseFromForeground()
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            service = null
            bound = false
        }
    }

    private val permLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        if (grants.values.all { it }) {
            startAndBind()
        }
    }

    private val cruisePermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        refreshBackgroundReadiness()
        service?.startCruiseFromForeground()
    }

    private val backgroundLocationLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {
        refreshBackgroundReadiness()
        service?.startCruiseFromForeground()
    }

    private val settingsLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        refreshBackgroundReadiness()
    }

    private fun refreshBackgroundReadiness() {
        backgroundReadiness = BackgroundReadiness.read(this)
    }

    private fun appDetails(packageName: String = this.packageName) = Intent(
        Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")
    )

    private fun launchSettings(primary: Intent, fallback: Intent = appDetails()) {
        try {
            settingsLauncher.launch(primary)
        } catch (_: Exception) {
            try { settingsLauncher.launch(fallback) } catch (_: Exception) {
                Toast.makeText(this, "系统未提供此设置入口，请在系统设置中打开应用信息", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun requestBatteryExemption() {
        refreshBackgroundReadiness()
        if (backgroundReadiness.batteryExempt) {
            launchSettings(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            return
        }
        // Only a deliberate button tap reaches this system confirmation. Never
        // auto-prompt on resume, silently grant, or retry a declined request.
        launchSettings(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
            Uri.parse("package:$packageName")), Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
    }

    private fun requestBackgroundLocation() {
        refreshBackgroundReadiness()
        if (!backgroundReadiness.preciseLocation) {
            Toast.makeText(this, "请先授予精确定位，再选择是否允许后台恢复", Toast.LENGTH_LONG).show()
            requestCruiseLocation()
            return
        }
        if (Build.VERSION.SDK_INT < 29 || backgroundReadiness.backgroundLocation) {
            launchSettings(appDetails())
        } else {
            showBackgroundLocationDialog = true
        }
    }

    private fun confirmBackgroundLocation() {
        showBackgroundLocationDialog = false
        if (Build.VERSION.SDK_INT == 29) {
            backgroundLocationLauncher.launch(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
        } else {
            // Android 11+ grants Always allow from the app's system permission
            // screen. It is intentionally separate from foreground GPS consent.
            launchSettings(appDetails())
        }
    }

    private fun openPilotBackgroundSettings() {
        refreshBackgroundReadiness()
        if (!backgroundReadiness.pilotInstalled) {
            Toast.makeText(this, "请先安装红绿灯领航桥接版", Toast.LENGTH_LONG).show()
            return
        }
        launchSettings(Intent().setComponent(ComponentName(
            NaviRelayService.TRAFFIC_PILOT_PACKAGE,
            "com.navhud.trafficpilot.BackgroundSettingsActivity"
        )), appDetails(NaviRelayService.TRAFFIC_PILOT_PACKAGE))
    }

    private fun requestCruiseLocation() {
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED) {
            service?.startCruiseFromForeground()
        } else {
            cruisePermissionLauncher.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        homeTitle = normalizeHomeTitle(uiPrefs.getString("home_title", DEFAULT_HOME_TITLE))
        cardOpacity = uiPrefs.getFloat("card_opacity", DEFAULT_CARD_OPACITY)
            .coerceIn(MIN_CARD_OPACITY, 1f)
        refreshBackgroundReadiness()
        setContent {
            MyApplicationTheme(darkTheme = false) {
                LaunchedEffect(Unit) {
                    WindowCompat.getInsetsController(window, window.decorView).apply {
                        isAppearanceLightStatusBars = true
                        isAppearanceLightNavigationBars = true
                    }
                }
                AppScreen(
                    service = service,
                    homeTitle = homeTitle,
                    onSaveHomeTitle = { value ->
                        val normalized = normalizeHomeTitle(value)
                        homeTitle = normalized
                        uiPrefs.edit().putString("home_title", normalized).apply()
                        service?.setHomeTitle(normalized)
                    },
                    cardOpacity = cardOpacity,
                    onCardOpacityChange = { cardOpacity = it },
                    onCardOpacityChangeFinished = {
                        uiPrefs.edit().putFloat("card_opacity", cardOpacity).apply()
                    },
                    onRetryPermissions = { requestPermissionsIfNeeded() },
                    onCruisePermission = { requestCruiseLocation() },
                    backgroundReadiness = backgroundReadiness,
                    onBatterySettings = { requestBatteryExemption() },
                    onBackgroundLocation = { requestBackgroundLocation() },
                    onSystemLocation = { launchSettings(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)) },
                    onPilotBackground = { openPilotBackgroundSettings() }
                )
                if (showBackgroundLocationDialog) {
                    AlertDialog(
                        onDismissRequest = { showBackgroundLocationDialog = false },
                        title = { Text("可选：允许后台恢复定位") },
                        text = { Text("正常骑行时，先在此页面启动巡航，再锁屏即可继续取速。\n\n如果希望系统回收进程后，重建服务时自动恢复定位，可在定位权限中选择“始终允许”，并保持精确位置开启。你也可以不授予此权限，重建后手动打开本 APP 恢复。") },
                        confirmButton = { TextButton(onClick = { confirmBackgroundLocation() }) { Text(if (Build.VERSION.SDK_INT == 29) "继续系统授权" else "打开权限设置") } },
                        dismissButton = { TextButton(onClick = { showBackgroundLocationDialog = false }) { Text("暂不需要") } }
                    )
                }
            }
        }
        requestPermissionsIfNeeded()
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (isActive) {
                    refreshBackgroundReadiness()
                    delay(2000L)
                }
            }
        }
    }

    override fun onDestroy() {
        try {
            if (bound) unbindService(conn)
        } catch (_: Exception) {
        }
        super.onDestroy()
    }

    override fun onResume() {
        super.onResume()
        refreshBackgroundReadiness()
        service?.autoConnectAmap()
        service?.startCruiseFromForeground()
    }

    private fun neededPermissions(): Array<String> {
        val list = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            list += Manifest.permission.BLUETOOTH_SCAN
            list += Manifest.permission.BLUETOOTH_CONNECT
            list += Manifest.permission.BLUETOOTH_ADVERTISE
        } else {
            list += Manifest.permission.BLUETOOTH
            list += Manifest.permission.BLUETOOTH_ADMIN
            list += Manifest.permission.ACCESS_FINE_LOCATION
        }
        if (Build.VERSION.SDK_INT >= 33) {
            list += Manifest.permission.POST_NOTIFICATIONS
        }
        return list.toTypedArray()
    }

    private fun hasAllPermissions(): Boolean =
        neededPermissions().all { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }

    private fun requestPermissionsIfNeeded() {
        if (hasAllPermissions()) {
            startAndBind()
        } else {
            permLauncher.launch(neededPermissions())
        }
    }

    private fun startAndBind() {
        if (bound) return
        val intent = Intent(this, NaviRelayService::class.java)
        if (Build.VERSION.SDK_INT >= 26) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
        bindService(intent, conn, Context.BIND_AUTO_CREATE)
    }
}

// ---------------- UI ----------------

@Composable
private fun AppScreen(
    service: NaviRelayService?,
    homeTitle: String,
    onSaveHomeTitle: (String) -> Unit,
    cardOpacity: Float,
    onCardOpacityChange: (Float) -> Unit,
    onCardOpacityChangeFinished: () -> Unit,
    onRetryPermissions: () -> Unit,
    onCruisePermission: () -> Unit,
    backgroundReadiness: BackgroundReadiness,
    onBatterySettings: () -> Unit,
    onBackgroundLocation: () -> Unit,
    onSystemLocation: () -> Unit,
    onPilotBackground: () -> Unit
) {
    var uiState by remember { mutableStateOf(NaviUiState()) }
    var bleText by remember { mutableStateOf("未连接") }
    var scanState by remember { mutableStateOf("idle") }
    var devList by remember { mutableStateOf<List<BleDeviceInfo>>(emptyList()) }
    var collecting by remember { mutableStateOf(false) }
    var relaying by remember { mutableStateOf(false) }
    var pilotEnabled by remember { mutableStateOf(true) }
    var pilotDirection by remember { mutableStateOf(2) }
    var cruiseEnabled by remember { mutableStateOf(true) }
    var testVisible by remember { mutableStateOf(false) }
    var titleDraft by remember { mutableStateOf(homeTitle) }
    var showAmapRequiredDialog by remember { mutableStateOf(false) }
    var manualAmapAttempt by remember { mutableStateOf(false) }

    LaunchedEffect(homeTitle) {
        titleDraft = homeTitle
    }

    val svc = service
    LaunchedEffect(svc) {
        if (svc == null) return@LaunchedEffect
        launch { svc.states.collect { uiState = it } }
        launch { svc.bleStatus.collect { bleText = it } }
        launch { svc.scanState.collect { scanState = it } }
        launch { svc.devices.collect { devList = it } }
        launch { svc.collecting.collect { collecting = it } }
        launch { svc.relaying.collect { relaying = it } }
        launch { svc.trafficPilotEnabled.collect { pilotEnabled = it } }
        launch { svc.trafficPilotDirection.collect { pilotDirection = it } }
        launch { svc.cruiseGpsEnabled.collect { cruiseEnabled = it } }
        launch {
            svc.navLinkFailures.collect {
                if (manualAmapAttempt) {
                    manualAmapAttempt = false
                    showAmapRequiredDialog = true
                }
            }
        }
    }

    LaunchedEffect(uiState.amapConnected) {
        if (uiState.amapConnected) manualAmapAttempt = false
    }

    Box(
        modifier = Modifier.fillMaxSize()
    ) {
        Image(
            painter = painterResource(R.drawable.back),
            contentDescription = null,
            modifier = Modifier.fillMaxSize(),
            contentScale = ContentScale.Crop
        )

        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Header(svc != null, cardOpacity)
            BackgroundReadinessCard(backgroundReadiness, cardOpacity, onBatterySettings,
                onBackgroundLocation, onSystemLocation, onPilotBackground)

            if (svc == null) {
                Card(colors = CardDefaults.cardColors(containerColor = cardContainerColor(cardOpacity))) {
                    Column(
                        Modifier.fillMaxWidth().padding(18.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Text("服务未启动", style = MaterialTheme.typography.titleMedium)
                        Text(
                            "需要授权蓝牙与通知权限，服务才能在后台持续运行并把数据发给 ESP32。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Button(onClick = onRetryPermissions) { Text("授权并启动服务") }
                    }
                }
            } else {
                StatusCard(uiState, bleText, relaying, cardOpacity)
                CruiseCard(svc, uiState, cruiseEnabled, cardOpacity, onCruisePermission)
                TrafficPilotCard(svc, uiState, pilotEnabled, pilotDirection, cardOpacity)
                HomeTitleCard(
                    title = titleDraft,
                    onTitleChange = { titleDraft = limitHomeTitleInput(it) },
                    onSave = { onSaveHomeTitle(titleDraft) },
                    cardOpacity = cardOpacity
                )
                Row(
                    Modifier.fillMaxWidth().height(IntrinsicSize.Min),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Esp32Card(
                        svc, scanState, bleText, devList,
                        cardOpacity = cardOpacity,
                        modifier = Modifier.weight(1f).fillMaxHeight()
                    )
                    DataCard(
                        svc, collecting, uiState.status,
                        cardOpacity = cardOpacity,
                        onStartCollection = {
                            manualAmapAttempt = true
                            if (!svc.startDataCollection()) {
                                manualAmapAttempt = false
                                showAmapRequiredDialog = true
                            }
                        },
                        modifier = Modifier.weight(1f).fillMaxHeight()
                    )
                }
                TestCard(
                    uiState = uiState,
                    onSendDemo = { service?.sendDemoNavigateFrame() },
                    testVisible = testVisible,
                    cardOpacity = cardOpacity,
                    onOpacityChange = onCardOpacityChange,
                    onOpacityChangeFinished = onCardOpacityChangeFinished,
                    onToggle = { testVisible = !testVisible }
                )
            }
        }
    }

    if (showAmapRequiredDialog) {
        AlertDialog(
            onDismissRequest = { showAmapRequiredDialog = false },
            title = { Text("高德地图未打开") },
            text = { Text("请先打开高德地图") },
            confirmButton = {
                TextButton(
                    onClick = {
                        showAmapRequiredDialog = false
                        svc?.openAmap()
                    }
                ) {
                    Text("去打开")
                }
            },
            dismissButton = {
                TextButton(onClick = { showAmapRequiredDialog = false }) {
                    Text("取消")
                }
            }
        )
    }
}

@Composable
private fun cardContainerColor(opacity: Float): Color =
    MaterialTheme.colorScheme.surfaceVariant.copy(
        alpha = opacity.coerceIn(MIN_CARD_OPACITY, 1f)
    )

@Composable
private fun HomeTitleCard(
    title: String,
    onTitleChange: (String) -> Unit,
    onSave: () -> Unit,
    cardOpacity: Float
) {
    Card(colors = CardDefaults.cardColors(containerColor = cardContainerColor(cardOpacity))) {
        Row(
            Modifier.fillMaxWidth().padding(10.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            OutlinedTextField(
                value = title,
                onValueChange = onTitleChange,
                modifier = Modifier.weight(1f),
                singleLine = true,
                label = {
                    Text(
                        "首页标题 ${title.codePointCount(0, title.length)}/$MAX_HOME_TITLE_CHARS"
                    )
                }
            )
            OutlinedButton(
                onClick = onSave,
                modifier = Modifier.width(78.dp),
                enabled = title.trim().isNotEmpty()
            ) {
                Text("保存")
            }
        }
    }
}

@Composable
private fun Header(serviceRunning: Boolean, cardOpacity: Float) {
    Card(colors = CardDefaults.cardColors(containerColor = cardContainerColor(cardOpacity))) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp)
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    "Navigation",
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.primary
                )
            }
            if (serviceRunning) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .clip(RoundedCornerShape(50))
                        .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.15f))
                        .padding(horizontal = 10.dp, vertical = 5.dp)
                ) {
                    StatusDot(true, Color(0xFF22C55E))
                    Spacer(Modifier.width(6.dp))
                    Text("后台运行中", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                }
            }
        }
    }
}

@Composable
private fun StatusCard(
    uiState: NaviUiState,
    bleText: String,
    relaying: Boolean,
    cardOpacity: Float
) {
    Card(colors = CardDefaults.cardColors(containerColor = cardContainerColor(cardOpacity))) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("运行状态", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                StatusDot(
                    active = relaying,
                    color = STATUS_GREEN,
                    inactiveColor = STATUS_RED
                )
            }
            StatusLine("高德数据", uiState.status)
            StatusLine("导航中", if (uiState.navActive) "是" else "否")
            StatusLine("ESP32", bleText)
            StatusLine("转发", if (relaying) "实时转发中" else "未转发")
        }
    }
}

@Composable
private fun BackgroundReadinessCard(
    state: BackgroundReadiness,
    cardOpacity: Float,
    onBatterySettings: () -> Unit,
    onBackgroundLocation: () -> Unit,
    onSystemLocation: () -> Unit,
    onPilotBackground: () -> Unit
) {
    val diagnosticContext = LocalContext.current
    Card(colors = CardDefaults.cardColors(containerColor = cardContainerColor(cardOpacity))) {
        Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(7.dp)) {
            Text("锁屏与后台运行", style = MaterialTheme.typography.titleMedium)
            Text("可记录100秒内的运行状态，不含坐标、地址或账号信息。开始后熄屏约1分钟，再返回此处复制；诊断本身不会保持后台运行。",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            OutlinedButton(onClick = {
                val ok = LockDiagnostics.start(diagnosticContext)
                Toast.makeText(diagnosticContext, if (ok) "诊断已开始，请熄屏约1分钟后返回复制" else "无法保存诊断记录", Toast.LENGTH_LONG).show()
            }, modifier = Modifier.fillMaxWidth()) { Text("开始熄屏诊断") }
            OutlinedButton(onClick = {
                val text = LockDiagnostics.copyText(diagnosticContext)
                val clipboard = diagnosticContext.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                if (text != null && clipboard != null) {
                    clipboard.setPrimaryClip(ClipData.newPlainText("Navigation 熄屏诊断", text))
                    Toast.makeText(diagnosticContext, "诊断已复制，可主动粘贴发送", Toast.LENGTH_SHORT).show()
                } else Toast.makeText(diagnosticContext, "暂无记录，请先开始熄屏诊断", Toast.LENGTH_SHORT).show()
            }, modifier = Modifier.fillMaxWidth()) { Text("复制诊断记录") }

            StatusLine("Navigation 电池", if (state.batteryExempt) "已不受电池优化限制" else "仍受系统电池优化限制")
            StatusLine("红绿灯领航电池", when {
                !state.pilotInstalled -> "未安装"
                state.pilotBatteryExempt -> "已不受电池优化限制"
                else -> "仍受系统电池优化限制"
            })
            StatusLine("系统 GPS", if (state.gpsEnabled) "已开启" else "未开启")
            StatusLine("精确定位", if (state.preciseLocation) "已授权" else "未授权")
            StatusLine("后台定位（可选）", when {
                !state.separateBackgroundPermission -> "系统无需单独授权"
                state.backgroundLocation -> "已允许后台恢复"
                else -> "未授权，重建后需打开 APP"
            })
            Text("先启动巡航再锁屏，前台定位服务仍可运行；两款 APP 的后台设置需要分别配置。电池豁免不会保持屏幕常亮。",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            OutlinedButton(onClick = onBatterySettings, modifier = Modifier.fillMaxWidth()) {
                Text(if (state.batteryExempt) "查看 Navigation 电池设置" else "允许 Navigation 后台运行")
            }
            OutlinedButton(onClick = onPilotBackground, enabled = state.pilotInstalled, modifier = Modifier.fillMaxWidth()) {
                Text("红绿灯领航后台设置")
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = onSystemLocation, modifier = Modifier.weight(1f)) { Text("系统定位设置") }
                if (state.separateBackgroundPermission) {
                    OutlinedButton(onClick = onBackgroundLocation, modifier = Modifier.weight(1f)) { Text("后台定位设置") }
                }
            }
        }
    }
}

@Composable
private fun CruiseCard(
    svc: NaviRelayService, state: NaviUiState, enabled: Boolean,
    cardOpacity: Float, onPermission: () -> Unit
) {
    Card(colors = CardDefaults.cardColors(containerColor = cardContainerColor(cardOpacity))) {
        Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("车速巡航", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                Switch(checked = enabled, onCheckedChange = { svc.setCruiseGpsEnabled(it) })
            }
            Text(state.cruiseSpeedText, style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
            Text(state.cruiseGpsStatus, style = MaterialTheme.typography.bodySmall)
            Text(state.cruiseLimitText, style = MaterialTheme.typography.bodyMedium)
            Text("短按接收端关机键：主界面 ↔ 巡航。持续超速 2 秒后红色提醒；无有效定位或限速时显示 --。",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            OutlinedButton(onClick = onPermission, enabled = enabled, modifier = Modifier.fillMaxWidth()) {
                Text("授权／启动巡航定位")
            }
        }
    }
}

@Composable
private fun TrafficPilotCard(
    svc: NaviRelayService,
    state: NaviUiState,
    enabled: Boolean,
    direction: Int,
    cardOpacity: Float
) {
    Card(colors = CardDefaults.cardColors(containerColor = cardContainerColor(cardOpacity))) {
        Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("红绿灯领航", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                Switch(checked = enabled, onCheckedChange = { svc.setTrafficPilotEnabled(it) })
            }
            Text(state.trafficPilotStatus, style = MaterialTheme.typography.bodySmall,
                color = if (state.trafficPilotFresh) STATUS_GREEN else STATUS_AMBER)
            Text(state.trafficPilotText, style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.SemiBold)
            Text("信号方向", style = MaterialTheme.typography.labelMedium)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                listOf(1 to "左转", 2 to "直行", 3 to "右转", 4 to "掉头").forEach { (value, label) ->
                    TextButton(onClick = { svc.setTrafficPilotDirection(value) },
                        enabled = enabled, modifier = Modifier.weight(1f)) {
                        Text(if (direction == value) "●$label" else label, maxLines = 1)
                    }
                }
            }
            Text("启用后只显示所选方向的桥接灯态；暂无数据时隐藏。关闭后使用高德灯态。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            OutlinedButton(onClick = { svc.openTrafficPilot() }, modifier = Modifier.fillMaxWidth()) {
                Text("打开红绿灯领航")
            }
        }
    }
}

@Composable
private fun Esp32Card(
    svc: NaviRelayService,
    scanState: String,
    bleText: String,
    devList: List<BleDeviceInfo>,
    cardOpacity: Float,
    modifier: Modifier = Modifier
) {
    Card(
        modifier = modifier,
        colors = CardDefaults.cardColors(containerColor = cardContainerColor(cardOpacity))
    ) {
        Column(Modifier.fillMaxWidth().padding(10.dp), verticalArrangement = Arrangement.spacedBy(7.dp)) {
            Text("ESP32", style = MaterialTheme.typography.titleMedium)
            Button(
                onClick = {
                    when (scanState) {
                        "scanning" -> svc.stopScan()
                        "connected" -> svc.disconnectBle()
                        else -> svc.startScan()
                    }
                },
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    when (scanState) {
                        "scanning" -> "停止扫描"
                        "connected" -> "断开连接"
                        else -> "扫描设备"
                    }
                )
            }
            when (scanState) {
                "scanning" -> Row(verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(Modifier.size(13.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(6.dp))
                    Text("搜索 NaviRelay-", style = MaterialTheme.typography.bodySmall)
                }
                "connecting" -> Text("正在连接…", style = MaterialTheme.typography.bodySmall)
                "connected" -> {
                    Text(
                        "已连接",
                        style = MaterialTheme.typography.bodyMedium,
                        color = Color(0xFF15803D),
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(bleText, style = MaterialTheme.typography.bodySmall)
                }
                "disconnected" -> Text("未连接", style = MaterialTheme.typography.bodySmall)
                "error" -> Text("连接失败", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                else -> Text("等待自动连接", style = MaterialTheme.typography.bodySmall)
            }
            if (devList.isNotEmpty() && scanState == "scanning") {
                HorizontalDivider()
                devList.forEach { d ->
                    CompactDeviceRow(d, cardOpacity) { svc.connectTo(d.device) }
                }
            }
        }
    }
}

@Composable
private fun CompactDeviceRow(
    info: BleDeviceInfo,
    cardOpacity: Float,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .background(MaterialTheme.colorScheme.surface.copy(alpha = cardOpacity))
            .clickable(onClick = onClick)
            .padding(horizontal = 7.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            info.name,
            modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.bodySmall,
            fontWeight = FontWeight.Medium,
            maxLines = 1
        )
        Text("连接", color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelSmall)
    }
}

@Composable
private fun DataCard(
    svc: NaviRelayService,
    collecting: Boolean,
    statusText: String,
    cardOpacity: Float,
    onStartCollection: () -> Unit,
    modifier: Modifier = Modifier
) {
    Card(
        modifier = modifier,
        colors = CardDefaults.cardColors(containerColor = cardContainerColor(cardOpacity))
    ) {
        Column(Modifier.fillMaxWidth().padding(10.dp), verticalArrangement = Arrangement.spacedBy(7.dp)) {
            Text("高德地图", style = MaterialTheme.typography.titleMedium)
            OutlinedButton(onClick = { svc.openAmap() }, Modifier.fillMaxWidth()) {
                Text("打开高德APP")
            }
            Button(
                onClick = { if (collecting) svc.stopDataCollection() else onStartCollection() },
                Modifier.fillMaxWidth(),
                colors = if (collecting) {
                    ButtonDefaults.buttonColors(containerColor = Color(0xFFEF4444))
                } else {
                    ButtonDefaults.buttonColors()
                }
            ) {
                Text(if (collecting) "停止获取" else "启动连接")
            }
            Text(
                "状态：$statusText",
                style = MaterialTheme.typography.bodySmall,
                color = statusValueColor(statusText)
            )
        }
    }
}

@Composable
private fun TestCard(
    uiState: NaviUiState,
    onSendDemo: () -> Unit,
    testVisible: Boolean,
    cardOpacity: Float,
    onOpacityChange: (Float) -> Unit,
    onOpacityChangeFinished: () -> Unit,
    onToggle: () -> Unit
) {
    Card(colors = CardDefaults.cardColors(containerColor = cardContainerColor(cardOpacity))) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("测试模式", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                Text(
                    "查看导航指标实时刷新",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            OutlinedButton(onClick = onToggle, Modifier.fillMaxWidth()) {
                Text(if (testVisible) "收起指标" else "测试")
            }
            // 高德在模拟导航/无数据路段不下发限速和电子眼, 这里手动灌一帧给屏幕看效果
            OutlinedButton(onClick = onSendDemo, Modifier.fillMaxWidth()) {
                Text("发送演示帧（限速60 + 电子眼200m）")
            }
            if (testVisible) {
                HorizontalDivider()
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "卡片不透明度",
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.weight(1f)
                    )
                    Text(
                        "${(cardOpacity * 100).roundToInt()}%",
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.primary,
                        fontWeight = FontWeight.SemiBold
                    )
                }
                Slider(
                    value = cardOpacity,
                    onValueChange = onOpacityChange,
                    onValueChangeFinished = onOpacityChangeFinished,
                    valueRange = MIN_CARD_OPACITY..1f
                )
                HorizontalDivider()
                val rows = listOf(
                    "状态" to uiState.status,
                    "当前道路" to uiState.road,
                    "下一道路" to uiState.nextRoad,
                    "时速" to uiState.speed,
                    "剩余距离" to uiState.remainingMeters,
                    "剩余时间" to uiState.remainingTime,
                    "预计到达" to uiState.arrival,
                    "下一动作" to uiState.nextAction,
                    "动作距离" to uiState.nextActionMeters,
                    "红绿灯数量" to uiState.lightCount,
                    "高德灯态（原始）" to uiState.trafficLight,
                    "车道" to uiState.lane,
                    "播报" to uiState.broadcast,
                    "限速" to uiState.speedLimit,
                    "电子眼" to uiState.camera,
                    "收费站" to uiState.tollGate,
                    "拥堵" to uiState.congestion,
                    "定位" to uiState.location,
                    "方向" to uiState.heading,
                    "结构化" to uiState.structuredInfo,
                    "更新次数" to uiState.updateCount.toString(),
                    "最近更新" to uiState.lastUpdateTime
                )
                rows.forEach { (k, v) -> StatusLine(k, v) }
            }
        }
    }
}

@Composable
private fun StatusLine(label: String, value: String) {
    val displayValue = value.ifEmpty { "-" }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(
            label,
            modifier = Modifier.width(90.dp),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Text(
            displayValue,
            modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.bodySmall,
            fontWeight = FontWeight.Medium,
            color = statusValueColor(displayValue)
        )
    }
}

private fun statusValueColor(value: String): Color {
    val text = value.trim()
    val inactiveKeywords = listOf(
        "已断开", "断开", "未连接", "连接失败", "监听失败", "服务断开",
        "缺少权限", "蓝牙未开启", "错误", "未转发", "未启动", "未开始",
        "已停止", "未找到"
    )
    val activeKeywords = listOf(
        "已连接", "已监听", "实时转发", "导航中", "运行中"
    )
    val pendingKeywords = listOf(
        "正在", "扫描中", "连接中", "等待", "连接高德"
    )
    return when {
        inactiveKeywords.any { text.contains(it) } -> STATUS_RED
        text == "否" -> STATUS_RED
        activeKeywords.any { text.contains(it) } -> STATUS_GREEN
        text == "是" -> STATUS_GREEN
        pendingKeywords.any { text.contains(it) } -> STATUS_AMBER
        else -> Color(0xFF1F2937)
    }
}

@Composable
private fun StatusDot(
    active: Boolean,
    color: Color = STATUS_GREEN,
    inactiveColor: Color = Color(0xFF6B7280)
) {
    val c = if (active) color else inactiveColor
    Spacer(Modifier.size(8.dp).clip(RoundedCornerShape(4)).background(c))
}
