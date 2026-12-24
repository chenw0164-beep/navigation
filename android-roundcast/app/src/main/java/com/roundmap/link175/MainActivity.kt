package com.roundmap.link175

import android.Manifest
import android.app.TimePickerDialog
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.roundmap.link175.ui.LocalRoundPalette
import com.roundmap.link175.ui.RoundCastTheme
import com.roundmap.link175.ui.RoundClassicPreviewCard
import com.roundmap.link175.ui.RoundLiveMapPreviewCard
import kotlinx.coroutines.flow.MutableStateFlow
import java.util.Locale

class MainActivity : ComponentActivity() {

    private var service: RoundCastService? = null
    private val serviceState = MutableStateFlow<RoundCastService?>(null)
    private var bound = false

    private val conn = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val s = (binder as? RoundCastService.LocalBinder)?.service
            service = s
            serviceState.value = s
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            service = null
            serviceState.value = null
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        val svcIntent = Intent(this, RoundCastService::class.java)
        try {
            ContextCompat.startForegroundService(this, svcIntent)
        } catch (_: Exception) {
            startService(svcIntent)
        }
        bound = bindService(svcIntent, conn, Context.BIND_AUTO_CREATE)

        setContent {
            val svc by serviceState.collectAsState()
            val uiState by (svc?.state ?: remember { MutableStateFlow(RoundCastUiState()) }).collectAsState()

            RoundCastTheme(themeMode = uiState.settings.appThemeMode) {
                RoundCastRootScreen(
                    ui = uiState,
                    onRequestPermissions = { svc?.refreshPermissionsAndSensors() },
                    onConnectPrimary = {
                        if (uiState.bleConnected) svc?.disconnectDevice()
                        else svc?.startConnectOrScan(autoConnect = true)
                    },
                    onScanAll = { svc?.startConnectOrScan(autoConnect = false) },
                    onSelectDevice = { svc?.connectDevice(it) },
                    onDisconnect = { svc?.disconnectDevice() },
                    onUnbind = { svc?.unbindSavedDevice() },
                    onReturnStandby = {
                        svc?.sendReturnStandby()
                        Toast.makeText(this, "已发送返回主页指令", Toast.LENGTH_SHORT).show()
                    },
                    onSwitchReceiverPage = { page -> svc?.switchReceiverPage(page) },
                    onResetTrip = { svc?.resetTripDistance() },
                    onOpenAmap = { svc?.openAmapApp() },
                    onReconnectAmap = {
                        svc?.reconnectAmap()
                        Toast.makeText(this, "正在彻底重连高德服务...", Toast.LENGTH_SHORT).show()
                    },
                    onUpdateSettings = { svc?.updateSettings(it) },
                    onClearCache = {
                        svc?.clearOnlineTileCache()
                        Toast.makeText(this, "已清理在线瓦片缓存", Toast.LENGTH_SHORT).show()
                    },
                    onImportFile = { uri, isSig ->
                        val res = svc?.importOfflineFile(uri, isSig)
                        if (res != null) Toast.makeText(this, res.second, Toast.LENGTH_LONG).show()
                    },
                    onFetchProvinceCatalog = { svc?.fetchProvinceCatalog() },
                    onDownloadProvince = { prov ->
                        svc?.downloadProvinceMap(prov) { _, msg ->
                            Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
                        }
                    },
                    onCancelDownload = { svc?.cancelOfflineDownload() },
                    onResetDownloadUi = { svc?.resetOfflineDownloadUi() },
                    onDeleteProvince = { id, name ->
                        if (svc?.deleteDownloadedProvince(id) == true) {
                            Toast.makeText(this, "已删除 $name 离线地图", Toast.LENGTH_SHORT).show()
                        }
                    },
                    onUpdateNationwideSignals = { onDone ->
                        svc?.updateNationwideSignals { ok, msg ->
                            Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
                            if (ok || msg.contains("取消")) onDone()
                        }
                    }
                )
            }
        }
    }

    override fun onDestroy() {
        if (bound) {
            try { unbindService(conn) } catch (_: Exception) {}
            bound = false
        }
        super.onDestroy()
    }
}

@Composable
private fun RoundCastRootScreen(
    ui: RoundCastUiState,
    onRequestPermissions: () -> Unit,
    onConnectPrimary: () -> Unit,
    onScanAll: () -> Unit,
    onSelectDevice: (ScannedDisplay) -> Unit,
    onDisconnect: () -> Unit,
    onUnbind: () -> Unit,
    onReturnStandby: () -> Unit,
    onSwitchReceiverPage: (ReceiverPage) -> Unit,
    onResetTrip: () -> Unit,
    onOpenAmap: () -> Unit,
    onReconnectAmap: () -> Unit,
    onUpdateSettings: ((RoundCastSettings) -> RoundCastSettings) -> Unit,
    onClearCache: () -> Unit,
    onImportFile: (android.net.Uri, Boolean) -> Unit,
    onFetchProvinceCatalog: () -> Unit,
    onDownloadProvince: (ProvinceMapItem) -> Unit,
    onCancelDownload: () -> Unit,
    onResetDownloadUi: () -> Unit,
    onDeleteProvince: (String, String) -> Unit,
    onUpdateNationwideSignals: (() -> Unit) -> Unit
) {
    val palette = LocalRoundPalette.current
    var selectedTab by rememberSaveable { mutableIntStateOf(0) }
    var showManageScreens by remember { mutableStateOf(false) }
    var showMapSettings by remember { mutableStateOf(false) }
    var showDownloadMaps by remember { mutableStateOf(false) }
    var showOfflineManager by remember { mutableStateOf(false) }
    var showVersionDialog by remember { mutableStateOf(false) }

    val permLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { onRequestPermissions() }

    val roadImportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri -> if (uri != null) onImportFile(uri, false) }

    val signalImportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri -> if (uri != null) onImportFile(uri, true) }

    val launchNeededPermissions = {
        val list = mutableListOf(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            list += Manifest.permission.BLUETOOTH_SCAN
            list += Manifest.permission.BLUETOOTH_CONNECT
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            list += Manifest.permission.POST_NOTIFICATIONS
        }
        permLauncher.launch(list.toTypedArray())
    }

    Scaffold(
        containerColor = palette.bg,
        bottomBar = {
            RoundBottomNavBar(
                selectedTab = selectedTab,
                onSelect = { selectedTab = it }
            )
        }
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .statusBarsPadding()
        ) {
            when (selectedTab) {
                0 -> HomeTabScreen(
                    ui = ui,
                    onConnectOrManage = {
                        if (!ui.hasBluetoothPermission) launchNeededPermissions()
                        else if (ui.bleConnected) showManageScreens = true
                        else onConnectPrimary()
                    },
                    onOpenManageScreens = {
                        if (!ui.hasBluetoothPermission) launchNeededPermissions()
                        else {
                            onScanAll()
                            showManageScreens = true
                        }
                    },
                    onResetTrip = onResetTrip,
                    onSwitchReceiverPage = onSwitchReceiverPage,
                    onOpenAmap = onOpenAmap,
                    onReconnectAmap = onReconnectAmap,
                    onGrantPermissions = launchNeededPermissions
                )
                1 -> ThemeTabScreen(
                    ui = ui,
                    onUpdateSettings = onUpdateSettings,
                    onSwitchReceiverPage = onSwitchReceiverPage
                )
                else -> SettingsTabScreen(
                    ui = ui,
                    onOpenManageScreens = {
                        if (!ui.hasBluetoothPermission) launchNeededPermissions()
                        else {
                            onScanAll()
                            showManageScreens = true
                        }
                    },
                    onOpenMapSettings = { showMapSettings = true },
                    onOpenVersion = { showVersionDialog = true },
                    onReturnStandby = onReturnStandby,
                    onUnbind = onUnbind,
                    onBrightnessChange = { b -> onUpdateSettings { it.copy(screenBrightness = b) } },
                    onMapViewRadiusChange = { r -> onUpdateSettings { it.copy(mapViewRadiusM = r) } }
                )
            }
        }
    }

    if (showManageScreens) {
        ManageScreensDialog(
            ui = ui,
            onScan = onScanAll,
            onSelect = {
                onSelectDevice(it)
                showManageScreens = false
            },
            onDisconnect = {
                onDisconnect()
                showManageScreens = false
            },
            onDismiss = { showManageScreens = false }
        )
    }

    if (showMapSettings) {
        MapSettingsDialog(
            current = ui.settings.mapSourceMode,
            onSelect = { mode -> onUpdateSettings { it.copy(mapSourceMode = mode) } },
            onOpenDownloadMaps = {
                showMapSettings = false
                showDownloadMaps = true
                onFetchProvinceCatalog()
            },
            onOpenOfflineManager = {
                showMapSettings = false
                showOfflineManager = true
            },
            onDismiss = { showMapSettings = false }
        )
    }

    if (showDownloadMaps) {
        DownloadOfflineMapDialog(
            ui = ui,
            onRetry = onFetchProvinceCatalog,
            onDownload = onDownloadProvince,
            onCancel = {
                onCancelDownload()
                if (ui.offlineDownloadUi.phase != OfflineDownloadPhase.DOWNLOADING) {
                    showDownloadMaps = false
                    onResetDownloadUi()
                }
            },
            onDismiss = {
                onResetDownloadUi()
                showDownloadMaps = false
            }
        )
    }

    if (showOfflineManager) {
        OfflineMapManagerDialog(
            ui = ui,
            onOpenDownloadMaps = {
                showOfflineManager = false
                showDownloadMaps = true
                onFetchProvinceCatalog()
            },
            onUpdateSignals = {
                showOfflineManager = false
                showDownloadMaps = true
                onUpdateNationwideSignals { showDownloadMaps = false }
            },
            onDeleteProvince = onDeleteProvince,
            onImportRoads = { roadImportLauncher.launch(arrayOf("*/*")) },
            onImportSignals = { signalImportLauncher.launch(arrayOf("*/*")) },
            onClearCache = onClearCache,
            onDismiss = { showOfflineManager = false }
        )
    }

    if (showVersionDialog) {
        AlertDialog(
            onDismissRequest = { showVersionDialog = false },
            containerColor = palette.card,
            title = { Text("版本信息", color = palette.textPrimary, fontWeight = FontWeight.SemiBold) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("应用名称：圆屏路网", color = palette.textPrimary, fontSize = 14.sp)
                    Text("应用版本：v1.3.10 (独立版 · 多源限速融合 + 路网视野可调)", color = palette.textSecondary, fontSize = 13.sp)
                    Text("独立包名：com.roundmap.link175", color = palette.textSecondary, fontSize = 13.sp)
                    Text("离线地图源：github.com", color = palette.textSecondary, fontSize = 12.sp)
                    Text("适配硬件：1.75″ 圆形 AMOLED (NaviRelay-175)", color = palette.textSecondary, fontSize = 13.sp)
                    Text(
                        "已连设备：${ui.connectedDeviceName.ifBlank { "未连接" }}",
                        color = palette.textSecondary,
                        fontSize = 13.sp
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = { showVersionDialog = false }) {
                    Text("关闭", color = palette.primary)
                }
            }
        )
    }
}

// ============================================================================
// Tab 1: 首页 (1:1 visual layout modeled on reference app's Home page)
// ============================================================================

@Composable
private fun HomeTabScreen(
    ui: RoundCastUiState,
    onConnectOrManage: () -> Unit,
    onOpenManageScreens: () -> Unit,
    onResetTrip: () -> Unit,
    onSwitchReceiverPage: (ReceiverPage) -> Unit,
    onOpenAmap: () -> Unit,
    onReconnectAmap: () -> Unit,
    onGrantPermissions: () -> Unit
) {
    val palette = LocalRoundPalette.current
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 18.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        // Header row
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column {
                Text(
                    text = "圆屏路网",
                    fontSize = 30.sp,
                    fontWeight = FontWeight.Bold,
                    color = palette.textPrimary
                )
                Text(
                    text = "1.75″ 圆形投屏设备",
                    fontSize = 13.sp,
                    color = palette.textSecondary
                )
            }
            Box(
                modifier = Modifier
                    .size(44.dp)
                    .clip(CircleShape)
                    .background(if (ui.bleConnected) palette.primarySoft else palette.card)
                    .border(1.dp, if (ui.bleConnected) palette.primary else palette.cardBorder, CircleShape)
                    .clickable(onClick = onOpenManageScreens),
                contentAlignment = Alignment.Center
            ) {
                BluetoothIcon(
                    connected = ui.bleConnected,
                    tint = if (ui.bleConnected) palette.primary else palette.textSecondary
                )
            }
        }

        // Hero Cast / Connect Card
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(20.dp))
                .background(Brush.horizontalGradient(listOf(palette.heroStart, palette.heroEnd)))
                .border(1.dp, palette.cardBorder, RoundedCornerShape(20.dp))
                .padding(20.dp)
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = if (ui.bleConnected) ui.connectedDeviceName.ifBlank { "NaviRelay-175" } else "实时路网",
                        fontSize = 20.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = palette.textPrimary
                    )
                    if (ui.bleConnected) {
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(99.dp))
                                .background(palette.primary)
                                .padding(horizontal = 9.dp, vertical = 2.dp)
                        ) {
                            Text("已连接", fontSize = 11.sp, color = palette.onPrimary, fontWeight = FontWeight.Medium)
                        }
                    }
                }

                Text(
                    text = if (ui.bleConnected) {
                        "${ui.mapStatus} · 当前推图 ${ui.liveSegmentCount} 条道路 · 方向 ${ui.headingLabel}"
                    } else if (ui.bleScanning) {
                        "正在搜索附近的 1.75″ 圆屏（NaviRelay-175）..."
                    } else {
                        "给 1.75″ 圆屏通电并放在手机旁，连接后自动显示实时街道"
                    },
                    fontSize = 13.sp,
                    color = palette.textSecondary,
                    lineHeight = 19.sp
                )

                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Button(
                        onClick = onConnectOrManage,
                        shape = RoundedCornerShape(14.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = palette.primary,
                            contentColor = palette.onPrimary
                        ),
                        contentPadding = PaddingValues(horizontal = 24.dp, vertical = 12.dp)
                    ) {
                        Text(
                            text = when {
                                ui.bleConnected -> "管理屏幕"
                                ui.bleScanning -> "搜索中..."
                                else -> "连接屏幕"
                            },
                            fontSize = 15.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                    if (!ui.bleConnected) {
                        OutlinedButton(
                            onClick = onOpenManageScreens,
                            shape = RoundedCornerShape(14.dp),
                            border = androidx.compose.foundation.BorderStroke(1.dp, palette.primary.copy(alpha = 0.45f)),
                            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp)
                        ) {
                            Text("选择设备", fontSize = 14.sp, color = palette.primary, fontWeight = FontWeight.Medium)
                        }
                    }
                }
            }
        }

        // Quick 4-Page Receiver Switcher (主页 → 导航页 → 经典版 → 巡航页)
        SectionCard {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("圆屏页面切换", fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = palette.textPrimary)
                Text(
                    text = "当前：${ui.receiverPage.label}",
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                    color = palette.primary
                )
            }
            Spacer(Modifier.height(10.dp))
            SegmentedBar(
                options = ReceiverPage.entries.map { it.label },
                selectedIndex = ReceiverPage.entries.indexOf(ui.receiverPage),
                onSelect = { idx -> onSwitchReceiverPage(ReceiverPage.entries[idx]) }
            )
            Spacer(Modifier.height(8.dp))
            Text(
                text = "圆屏支持 BOOT 键或左右滑动循环；收到高德导航信号自动跳入「${ui.settings.screenLayout.label}」",
                fontSize = 12.sp,
                color = palette.textSecondary,
                lineHeight = 17.sp
            )
        }

        // Trip Distance Card (matches reference app)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column {
                Text("本次里程", fontSize = 16.sp, fontWeight = FontWeight.Medium, color = palette.textPrimary)
                Spacer(Modifier.height(4.dp))
                Row(verticalAlignment = Alignment.Bottom) {
                    Text(
                        text = String.format(Locale.US, "%.1f", ui.tripDistanceMeters / 1000.0),
                        fontSize = 36.sp,
                        fontWeight = FontWeight.Bold,
                        color = palette.textPrimary
                    )
                    Spacer(Modifier.width(6.dp))
                    Text("km", fontSize = 15.sp, color = palette.textSecondary, modifier = Modifier.padding(bottom = 5.dp))
                }
                Text("从上次清除后开始累计", fontSize = 12.sp, color = palette.textSecondary)
            }
            OutlinedButton(
                onClick = onResetTrip,
                shape = RoundedCornerShape(12.dp),
                border = androidx.compose.foundation.BorderStroke(1.dp, palette.cardBorder)
            ) {
                Text("清除本次里程", fontSize = 13.sp, color = palette.textPrimary)
            }
        }

        HorizontalDivider(color = palette.divider)

        // Live AMap Navigation & Road Status Card
        var showDiagDialog by remember { mutableStateOf(false) }
        SectionCard {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("高德导航与实时路网", fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = palette.textPrimary)
                Text(
                    text = if (ui.amapNavActive) "导航中" else if (ui.amapConnected) "已联动" else "未连接",
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = if (ui.amapNavActive || ui.amapConnected) palette.primary else palette.textSecondary
                )
            }
            if (ui.portableCastConflict) {
                Spacer(Modifier.height(10.dp))
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(Color(0x26D97706))
                        .border(1.dp, Color(0x88D97706), RoundedCornerShape(10.dp))
                        .padding(horizontal = 12.dp, vertical = 8.dp)
                ) {
                    Text(
                        text = "检测到“手机无线便携投屏”仍在启用，会在后台抢占高德同步通道导致导航卡死。请在系统应用管理中停用或卸载它。",
                        fontSize = 12.sp,
                        lineHeight = 17.sp,
                        color = Color(0xFFD97706)
                    )
                }
            }
            Spacer(Modifier.height(10.dp))
            InfoRow("高德导航指引", ui.amapSummary)
            HorizontalDivider(color = palette.divider, modifier = Modifier.padding(vertical = 10.dp))
            InfoRow("当前道路", ui.currentRoadName)
            HorizontalDivider(color = palette.divider, modifier = Modifier.padding(vertical = 10.dp))
            InfoRow(
                "当前车速 / 方向",
                "${if (ui.speedKph >= 0.0) String.format(Locale.US, "%.0f km/h", ui.speedKph) else "0 km/h"}  ·  ${ui.headingLabel} (${ui.headingDeg.toInt()}°)"
            )
            HorizontalDivider(color = palette.divider, modifier = Modifier.padding(vertical = 10.dp))
            val speedLimitText = if (ui.speedLimitKph in 1..200) {
                val srcLabel = when (ui.speedLimitSource) {
                    "road" -> "路段限速"
                    "facility" -> if (ui.speedLimitDistM > 0L) "限速牌 · ${ui.speedLimitDistM}m" else "限速牌"
                    "camera" -> if (ui.speedLimitDistM > 0L) "测速拍照 · ${ui.speedLimitDistM}m" else "测速拍照"
                    "cruise" -> "巡航限速"
                    else -> "高德限速"
                }
                "${ui.speedLimitKph} km/h（$srcLabel）"
            } else if (ui.amapNavActive) {
                "高德当前路段未下发限速"
            } else {
                "等待高德限速数据"
            }
            InfoRow("当前限速", speedLimitText)
            HorizontalDivider(color = palette.divider, modifier = Modifier.padding(vertical = 10.dp))
            InfoRow(
                "前方红绿灯路口",
                if (ui.osmSignalDistM >= 0) "前方路口 ${ui.osmSignalDistM} 米（OSM）" else "巡航监测中（${ui.offlineSignalStatus}）"
            )
            HorizontalDivider(color = palette.divider, modifier = Modifier.padding(vertical = 10.dp))
            InfoRow(
                "定位状态",
                if (!ui.latWgs84.isNaN()) {
                    "${ui.locationStatus}\n${String.format(Locale.US, "%.5f, %.5f", ui.latWgs84, ui.lonWgs84)}"
                } else ui.locationStatus
            )
            Spacer(Modifier.height(14.dp))
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedButton(
                    onClick = onOpenAmap,
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(14.dp),
                    border = androidx.compose.foundation.BorderStroke(1.dp, palette.primary.copy(alpha = 0.45f)),
                    contentPadding = PaddingValues(vertical = 11.dp)
                ) {
                    Text("打开高德地图", fontSize = 13.sp, color = palette.primary, fontWeight = FontWeight.Medium)
                }
                OutlinedButton(
                    onClick = onReconnectAmap,
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(14.dp),
                    border = androidx.compose.foundation.BorderStroke(1.dp, palette.cardBorder),
                    contentPadding = PaddingValues(vertical = 11.dp)
                ) {
                    Text("重连高德服务", fontSize = 13.sp, color = palette.textPrimary)
                }
            }
            Spacer(Modifier.height(8.dp))
            OutlinedButton(
                onClick = { showDiagDialog = true },
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(14.dp),
                border = androidx.compose.foundation.BorderStroke(1.dp, palette.cardBorder),
                contentPadding = PaddingValues(vertical = 10.dp)
            ) {
                Text("高德连接与限速日志（${ui.amapDiagLogs.size}条）", fontSize = 13.sp, color = palette.textSecondary)
            }
            Spacer(Modifier.height(8.dp))
            OutlinedButton(
                onClick = onGrantPermissions,
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(14.dp),
                border = androidx.compose.foundation.BorderStroke(1.dp, palette.cardBorder),
                contentPadding = PaddingValues(vertical = 11.dp)
            ) {
                Text(
                    text = if (ui.hasLocationPermission && ui.hasBluetoothPermission) {
                        "定位与蓝牙已授权 · 点击刷新权限"
                    } else {
                        "点击授予精确定位与蓝牙权限"
                    },
                    fontSize = 13.sp,
                    color = palette.textPrimary
                )
            }
        }
        if (showDiagDialog) {
            AlertDialog(
                onDismissRequest = { showDiagDialog = false },
                title = { Text("高德连接与限速日志", fontSize = 16.sp, fontWeight = FontWeight.SemiBold) },
                text = {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 320.dp)
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        val logs = ui.amapDiagLogs.asReversed()
                        if (logs.isEmpty()) {
                            Text("暂无连接事件记录", fontSize = 12.sp, color = palette.textSecondary)
                        } else {
                            logs.forEach { line ->
                                Text(line, fontSize = 11.sp, lineHeight = 16.sp, color = palette.textPrimary)
                            }
                        }
                    }
                },
                confirmButton = {
                    TextButton(onClick = { showDiagDialog = false }) { Text("关闭") }
                }
            )
        }
    }
}

// ============================================================================
// Tab 2: 主题 (1:1 mirror of reference app's Theme page)
// ============================================================================

@Composable
private fun ThemeTabScreen(
    ui: RoundCastUiState,
    onUpdateSettings: ((RoundCastSettings) -> RoundCastSettings) -> Unit,
    onSwitchReceiverPage: (ReceiverPage) -> Unit
) {
    val settings = ui.settings
    val palette = LocalRoundPalette.current
    val context = LocalContext.current
    val effectivePreviewDark = settings.effectiveScreenDark()

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 18.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        Text("主题", fontSize = 30.sp, fontWeight = FontWeight.Bold, color = palette.textPrimary)

        // Section: APP 外观
        Text("APP 外观", fontSize = 13.sp, color = palette.textSecondary, modifier = Modifier.padding(start = 4.dp))
        SectionCard {
            Text("APP 主题", fontSize = 17.sp, fontWeight = FontWeight.SemiBold, color = palette.textPrimary)
            Spacer(Modifier.height(4.dp))
            Text("只改变手机界面，不影响 1.75″ 圆屏主题。", fontSize = 12.sp, color = palette.textSecondary)
            Spacer(Modifier.height(14.dp))
            SegmentedBar(
                options = AppThemeMode.entries.map { it.label },
                selectedIndex = AppThemeMode.entries.indexOf(settings.appThemeMode),
                onSelect = { idx -> onUpdateSettings { it.copy(appThemeMode = AppThemeMode.entries[idx]) } }
            )
        }

        // Section: 便携屏外观
        Text("圆屏外观", fontSize = 13.sp, color = palette.textSecondary, modifier = Modifier.padding(start = 4.dp))
        SectionCard {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("便携屏显示模式", fontSize = 17.sp, fontWeight = FontWeight.SemiBold, color = palette.textPrimary)
                Text(
                    text = settings.screenDisplayMode.label,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium,
                    color = palette.primary
                )
            }
            Spacer(Modifier.height(12.dp))
            SegmentedBar(
                options = ScreenDisplayMode.entries.map { it.label },
                selectedIndex = ScreenDisplayMode.entries.indexOf(settings.screenDisplayMode),
                onSelect = { idx -> onUpdateSettings { it.copy(screenDisplayMode = ScreenDisplayMode.entries[idx]) } }
            )

            if (settings.screenDisplayMode == ScreenDisplayMode.AUTO) {
                Spacer(Modifier.height(12.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    OutlinedButton(
                        onClick = {
                            TimePickerDialog(
                                context,
                                { _, h, m -> onUpdateSettings { it.copy(dayStartMinute = h * 60 + m) } },
                                settings.dayStartMinute / 60,
                                settings.dayStartMinute % 60,
                                true
                            ).show()
                        },
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(12.dp),
                        border = androidx.compose.foundation.BorderStroke(1.dp, palette.cardBorder),
                        contentPadding = PaddingValues(vertical = 10.dp)
                    ) {
                        Text(
                            "日间开始 ${RoundCastSettings.formatMinutes(settings.dayStartMinute)}",
                            fontSize = 13.sp,
                            color = palette.textPrimary
                        )
                    }
                    OutlinedButton(
                        onClick = {
                            TimePickerDialog(
                                context,
                                { _, h, m -> onUpdateSettings { it.copy(nightStartMinute = h * 60 + m) } },
                                settings.nightStartMinute / 60,
                                settings.nightStartMinute % 60,
                                true
                            ).show()
                        },
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(12.dp),
                        border = androidx.compose.foundation.BorderStroke(1.dp, palette.cardBorder),
                        contentPadding = PaddingValues(vertical = 10.dp)
                    ) {
                        Text(
                            "夜间开始 ${RoundCastSettings.formatMinutes(settings.nightStartMinute)}",
                            fontSize = 13.sp,
                            color = palette.textPrimary
                        )
                    }
                }
            }

            Spacer(Modifier.height(20.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("便携屏导航样式", fontSize = 17.sp, fontWeight = FontWeight.SemiBold, color = palette.textPrimary)
                Text(
                    text = settings.screenLayout.label,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium,
                    color = palette.primary
                )
            }
            Spacer(Modifier.height(4.dp))
            Text("点击立即切换 1.75″ 圆屏，并作为高德开始导航时的默认页面。", fontSize = 12.sp, color = palette.textSecondary)
            Spacer(Modifier.height(12.dp))
            SegmentedBar(
                options = ScreenLayoutMode.entries.map { it.label },
                selectedIndex = ScreenLayoutMode.entries.indexOf(settings.screenLayout),
                onSelect = { idx -> onUpdateSettings { it.copy(screenLayout = ScreenLayoutMode.entries[idx]) } }
            )

            Spacer(Modifier.height(14.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                RoundClassicPreviewCard(
                    selected = settings.screenLayout == ScreenLayoutMode.CLASSIC,
                    previewDark = effectivePreviewDark,
                    onClick = { onUpdateSettings { it.copy(screenLayout = ScreenLayoutMode.CLASSIC) } },
                    modifier = Modifier.weight(1f)
                )
                RoundLiveMapPreviewCard(
                    selected = settings.screenLayout == ScreenLayoutMode.LIVEMAP,
                    previewDark = effectivePreviewDark,
                    onClick = { onUpdateSettings { it.copy(screenLayout = ScreenLayoutMode.LIVEMAP) } },
                    modifier = Modifier.weight(1f)
                )
            }

            Spacer(Modifier.height(18.dp))
            HorizontalDivider(color = palette.divider)
            Spacer(Modifier.height(14.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("当前显示页面", fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = palette.textPrimary)
                Text(
                    text = ui.receiverPage.label,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium,
                    color = palette.primary
                )
            }
            Spacer(Modifier.height(10.dp))
            SegmentedBar(
                options = ReceiverPage.entries.map { it.label },
                selectedIndex = ReceiverPage.entries.indexOf(ui.receiverPage),
                onSelect = { idx -> onSwitchReceiverPage(ReceiverPage.entries[idx]) }
            )
            Spacer(Modifier.height(8.dp))
            Text("开机默认主页；BOOT 键 / 左右滑动按「主页 → 导航页 → 经典版 → 巡航页」循环", fontSize = 12.sp, color = palette.textSecondary)
        }
    }
}

// ============================================================================
// Tab 3: 设置 (1:1 mirror of reference app's Settings page)
// ============================================================================

@Composable
private fun SettingsTabScreen(
    ui: RoundCastUiState,
    onOpenManageScreens: () -> Unit,
    onOpenMapSettings: () -> Unit,
    onOpenVersion: () -> Unit,
    onReturnStandby: () -> Unit,
    onUnbind: () -> Unit,
    onBrightnessChange: (Int) -> Unit,
    onMapViewRadiusChange: (Int) -> Unit
) {
    val palette = LocalRoundPalette.current
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 18.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Text("设置", fontSize = 30.sp, fontWeight = FontWeight.Bold, color = palette.textPrimary)

        Text("便携屏", fontSize = 13.sp, color = palette.textSecondary, modifier = Modifier.padding(start = 4.dp))
        SectionCard {
            SettingsActionRow(
                title = "管理屏幕",
                subtitle = "${if (ui.bleConnected) "已连接 ${ui.connectedDeviceName}" else "添加屏幕或切换连接"}\n定位：${ui.locationStatus}",
                onClick = onOpenManageScreens
            )
            HorizontalDivider(color = palette.divider, modifier = Modifier.padding(vertical = 12.dp))
            Column {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text("屏幕亮度", fontSize = 16.sp, fontWeight = FontWeight.Medium, color = palette.textPrimary)
                    Text("${ui.settings.screenBrightness}%", fontSize = 14.sp, color = palette.primary, fontWeight = FontWeight.Medium)
                }
                Slider(
                    value = ui.settings.screenBrightness.toFloat(),
                    onValueChange = { onBrightnessChange(it.toInt().coerceIn(20, 100)) },
                    valueRange = 20f..100f,
                    colors = SliderDefaults.colors(
                        thumbColor = palette.primary,
                        activeTrackColor = palette.primary,
                        inactiveTrackColor = palette.segmentTrack
                    )
                )
            }
        }

        Text("地图", fontSize = 13.sp, color = palette.textSecondary, modifier = Modifier.padding(start = 4.dp))
        SectionCard {
            Column {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("路网视野", fontSize = 16.sp, fontWeight = FontWeight.Medium, color = palette.textPrimary)
                    Text(
                        "${ui.settings.mapViewRadiusM}m",
                        fontSize = 15.sp,
                        color = palette.primary,
                        fontWeight = FontWeight.SemiBold
                    )
                }
                Spacer(Modifier.height(3.dp))
                Text(
                    "市区前方 ${ui.settings.mapViewRadiusM}m · 高速自动延展 ${ui.settings.highwayViewRadiusM()}m（拖动实时同步圆屏）",
                    fontSize = 12.sp,
                    color = palette.textSecondary
                )
                Slider(
                    value = ui.settings.mapViewRadiusM.toFloat(),
                    onValueChange = { raw ->
                        val snapped = ((raw / 5f).toInt() * 5).coerceIn(80, 360)
                        if (snapped != ui.settings.mapViewRadiusM) {
                            onMapViewRadiusChange(snapped)
                        }
                    },
                    valueRange = 80f..360f,
                    colors = SliderDefaults.colors(
                        thumbColor = palette.primary,
                        activeTrackColor = palette.primary,
                        inactiveTrackColor = palette.segmentTrack
                    )
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    listOf(95, 120, 150, 180, 245, 320).forEach { preset ->
                        val active = ui.settings.mapViewRadiusM == preset
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(8.dp))
                                .background(if (active) palette.primary else palette.segmentTrack)
                                .clickable { onMapViewRadiusChange(preset) }
                                .padding(vertical = 6.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = "${preset}m",
                                fontSize = 11.sp,
                                fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                                color = if (active) palette.onPrimary else palette.textPrimary
                            )
                        }
                    }
                }
            }
            HorizontalDivider(color = palette.divider, modifier = Modifier.padding(vertical = 12.dp))
            SettingsActionRow(
                title = "地图设置",
                subtitle = "当前使用方式 · ${ui.settings.mapSourceMode.label}",
                onClick = onOpenMapSettings
            )
        }
        Text(
            text = "位置由手机提供。地图数据 © OpenStreetMap 贡献者（ODbL 1.0）。在线地图由 OpenFreeMap 和 OpenMapTiles 提供。",
            fontSize = 12.sp,
            color = palette.textSecondary,
            lineHeight = 18.sp,
            modifier = Modifier.padding(horizontal = 4.dp)
        )

        Text("帮助与关于", fontSize = 13.sp, color = palette.textSecondary, modifier = Modifier.padding(start = 4.dp))
        SectionCard {
            SettingsActionRow(
                title = "版本信息",
                subtitle = "圆屏路网 v1.3.10 · 1.75″ 独立版",
                onClick = onOpenVersion
            )
        }

        Text("连接操作", fontSize = 13.sp, color = palette.textSecondary, modifier = Modifier.padding(start = 4.dp))
        SectionCard {
            SettingsActionRow(
                title = "返回主页",
                subtitle = "让 1.75″ 圆屏切回默认主页",
                onClick = onReturnStandby
            )
            HorizontalDivider(color = palette.divider, modifier = Modifier.padding(vertical = 12.dp))
            SettingsActionRow(
                title = "解绑当前设备",
                subtitle = "移除已保存的 1.75″ 屏幕配对记录",
                titleColor = palette.danger,
                onClick = onUnbind
            )
        }
        Spacer(Modifier.height(8.dp))
    }
}

// ============================================================================
// Dialogs (Map Settings, Offline Map Manager, Manage Screens)
// ============================================================================

@Composable
private fun MapSettingsDialog(
    current: MapSourceMode,
    onSelect: (MapSourceMode) -> Unit,
    onOpenDownloadMaps: () -> Unit,
    onOpenOfflineManager: () -> Unit,
    onDismiss: () -> Unit
) {
    val palette = LocalRoundPalette.current
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = palette.card,
        title = { Text("地图设置", fontSize = 20.sp, fontWeight = FontWeight.SemiBold, color = palette.textPrimary) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                MapSourceMode.entries.forEach { mode ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .clickable { onSelect(mode) }
                            .padding(vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        RadioButton(
                            selected = mode == current,
                            onClick = { onSelect(mode) },
                            colors = RadioButtonDefaults.colors(selectedColor = palette.primary)
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(mode.label, fontSize = 16.sp, color = palette.textPrimary)
                    }
                }
                Spacer(Modifier.height(10.dp))
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalAlignment = Alignment.End,
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    TextButton(onClick = onOpenDownloadMaps) {
                        Text("下载离线地图", fontSize = 15.sp, color = palette.primary, fontWeight = FontWeight.Medium)
                    }
                    TextButton(onClick = onOpenOfflineManager) {
                        Text("管理离线地图", fontSize = 15.sp, color = palette.primary, fontWeight = FontWeight.Medium)
                    }
                    TextButton(onClick = onDismiss) {
                        Text("关闭", fontSize = 15.sp, color = palette.textSecondary)
                    }
                }
            }
        },
        confirmButton = {}
    )
}

@Composable
private fun DownloadOfflineMapDialog(
    ui: RoundCastUiState,
    onRetry: () -> Unit,
    onDownload: (ProvinceMapItem) -> Unit,
    onCancel: () -> Unit,
    onDismiss: () -> Unit
) {
    val palette = LocalRoundPalette.current
    val dl = ui.offlineDownloadUi
    val installedById = remember(ui.downloadedProvinces) {
        ui.downloadedProvinces.associateBy { it.id }
    }

    when (dl.phase) {
        OfflineDownloadPhase.IDLE, OfflineDownloadPhase.FETCHING_CATALOG -> {
            AlertDialog(
                onDismissRequest = onCancel,
                containerColor = palette.card,
                title = { Text("正在获取省份列表", fontSize = 19.sp, fontWeight = FontWeight.SemiBold, color = palette.textPrimary) },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                        Text(
                            text = dl.statusText.ifBlank { "正在连接 github.com" },
                            fontSize = 14.sp,
                            color = palette.textSecondary
                        )
                        LinearProgressIndicator(
                            modifier = Modifier.fillMaxWidth(),
                            color = palette.primary,
                            trackColor = palette.segmentTrack
                        )
                    }
                },
                confirmButton = {
                    TextButton(onClick = onCancel) {
                        Text("取消", color = palette.primary)
                    }
                }
            )
        }
        OfflineDownloadPhase.DOWNLOADING -> {
            val pct = if (dl.totalBytes > 0L) (dl.downloadedBytes.toFloat() / dl.totalBytes.toFloat()).coerceIn(0f, 1f) else 0f
            AlertDialog(
                onDismissRequest = {},
                containerColor = palette.card,
                title = { Text("下载 ${dl.activeProvinceName} 离线地图", fontSize = 18.sp, fontWeight = FontWeight.SemiBold, color = palette.textPrimary) },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text(
                            text = "${dl.statusText}  ${OfflinePcmapRepository.formatFileSize(dl.downloadedBytes)} / ${OfflinePcmapRepository.formatFileSize(dl.totalBytes)} (${(pct * 100).toInt()}%)",
                            fontSize = 13.sp,
                            color = palette.textSecondary
                        )
                        LinearProgressIndicator(
                            progress = { pct },
                            modifier = Modifier.fillMaxWidth(),
                            color = palette.primary,
                            trackColor = palette.segmentTrack
                        )
                    }
                },
                confirmButton = {
                    TextButton(onClick = onCancel) {
                        Text("取消", color = palette.danger)
                    }
                }
            )
        }
        OfflineDownloadPhase.ERROR -> {
            AlertDialog(
                onDismissRequest = onDismiss,
                containerColor = palette.card,
                title = { Text("获取离线地图失败", fontSize = 19.sp, fontWeight = FontWeight.SemiBold, color = palette.textPrimary) },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(dl.errorMessage.ifBlank { "请检查网络连接后重试" }, fontSize = 14.sp, color = palette.textPrimary)
                        Text("数据源：github.com", fontSize = 12.sp, color = palette.textSecondary)
                    }
                },
                dismissButton = {
                    TextButton(onClick = onDismiss) {
                        Text("关闭", color = palette.textSecondary)
                    }
                },
                confirmButton = {
                    TextButton(onClick = onRetry) {
                        Text("重试", color = palette.primary, fontWeight = FontWeight.SemiBold)
                    }
                }
            )
        }
        OfflineDownloadPhase.CATALOG_READY -> {
            val catalog = dl.catalog
            AlertDialog(
                onDismissRequest = onDismiss,
                containerColor = palette.card,
                title = {
                    Column {
                        Text("选择省份", fontSize = 20.sp, fontWeight = FontWeight.SemiBold, color = palette.textPrimary)
                        if (catalog != null) {
                            Text(
                                "数据日期 ${catalog.date} · 点击省份开始下载",
                                fontSize = 12.sp,
                                color = palette.textSecondary
                            )
                        }
                    }
                },
                text = {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 420.dp)
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(2.dp)
                    ) {
                        catalog?.provinces?.forEach { prov ->
                            val local = installedById[prov.id]
                            val isLatest = local != null && local.sha256.equals(prov.sha256, ignoreCase = true)
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(10.dp))
                                    .clickable { onDownload(prov) }
                                    .padding(horizontal = 6.dp, vertical = 11.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = "${prov.name} · ${OfflinePcmapRepository.formatFileSize(prov.bytes)}",
                                    fontSize = 15.sp,
                                    color = palette.textPrimary,
                                    modifier = Modifier.weight(1f)
                                )
                                when {
                                    isLatest -> Text("已下载", fontSize = 12.sp, color = palette.primary, fontWeight = FontWeight.SemiBold)
                                    local != null -> Text("可更新", fontSize = 12.sp, color = palette.primary)
                                }
                            }
                        }
                    }
                },
                confirmButton = {
                    TextButton(onClick = onDismiss) {
                        Text("关闭", color = palette.primary)
                    }
                }
            )
        }
    }
}

@Composable
private fun OfflineMapManagerDialog(
    ui: RoundCastUiState,
    onOpenDownloadMaps: () -> Unit,
    onUpdateSignals: () -> Unit,
    onDeleteProvince: (String, String) -> Unit,
    onImportRoads: () -> Unit,
    onImportSignals: () -> Unit,
    onClearCache: () -> Unit,
    onDismiss: () -> Unit
) {
    val palette = LocalRoundPalette.current
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = palette.card,
        title = { Text("管理离线地图", fontSize = 19.sp, fontWeight = FontWeight.SemiBold, color = palette.textPrimary) },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 440.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text("离线地图：${ui.offlineRoadStatus}", fontSize = 13.sp, color = palette.textPrimary, fontWeight = FontWeight.Medium)
                if (ui.downloadedProvinces.isEmpty()) {
                    Text(
                        "尚未下载省级离线包（.pcmap），可点击下方从 github.com 在线下载。",
                        fontSize = 12.sp,
                        color = palette.textSecondary
                    )
                } else {
                    ui.downloadedProvinces.forEach { prov ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .background(palette.segmentTrack)
                                .padding(horizontal = 10.dp, vertical = 8.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(prov.name, fontSize = 14.sp, fontWeight = FontWeight.Medium, color = palette.textPrimary)
                                Text(
                                    "${OfflinePcmapRepository.formatFileSize(prov.bytes)} · ${prov.tileCount} 瓦片 · ${prov.release}",
                                    fontSize = 11.sp,
                                    color = palette.textSecondary
                                )
                            }
                            TextButton(onClick = { onDeleteProvince(prov.id, prov.name) }) {
                                Text("删除", fontSize = 13.sp, color = palette.danger)
                            }
                        }
                    }
                }
                HorizontalDivider(color = palette.divider)
                Text("红绿灯路口库：${ui.offlineSignalStatus}", fontSize = 13.sp, color = palette.textPrimary)
                Text("已缓存在线瓦片：${ui.cachedTileCount} 块（断网可复用）", fontSize = 12.sp, color = palette.textSecondary)
                Button(
                    onClick = onOpenDownloadMaps,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = palette.primary, contentColor = palette.onPrimary)
                ) {
                    Text("从 github.com 下载省级离线地图", fontSize = 14.sp)
                }
                OutlinedButton(onClick = onUpdateSignals, modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(12.dp)) {
                    Text("从 github.com 更新全国红绿灯库", color = palette.primary, fontSize = 13.sp)
                }
                OutlinedButton(onClick = onImportRoads, modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(12.dp)) {
                    Text("从手机导入离线地图 (.pcmap / .alr1)", color = palette.primary, fontSize = 13.sp)
                }
                OutlinedButton(onClick = onImportSignals, modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(12.dp)) {
                    Text("从手机导入红绿灯路口库 (.als1)", color = palette.primary, fontSize = 13.sp)
                }
                TextButton(onClick = onClearCache, modifier = Modifier.fillMaxWidth()) {
                    Text("清理已缓存的在线瓦片", color = palette.textSecondary)
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text("返回", color = palette.primary)
            }
        }
    )
}

@Composable
private fun ManageScreensDialog(
    ui: RoundCastUiState,
    onScan: () -> Unit,
    onSelect: (ScannedDisplay) -> Unit,
    onDisconnect: () -> Unit,
    onDismiss: () -> Unit
) {
    val palette = LocalRoundPalette.current
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = palette.card,
        title = { Text("管理 1.75″ 屏幕", fontSize = 19.sp, fontWeight = FontWeight.SemiBold, color = palette.textPrimary) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("状态：${ui.bleStatus}", fontSize = 13.sp, color = palette.primary)
                if (ui.bleConnected) {
                    OutlinedButton(onClick = onDisconnect, modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(12.dp)) {
                        Text("断开当前屏幕", color = palette.danger)
                    }
                }
                if (ui.scannedDevices.isEmpty()) {
                    Text(
                        if (ui.bleScanning) "正在扫描附近的 NaviRelay-175..." else "点击下方重新扫描附近设备",
                        fontSize = 13.sp,
                        color = palette.textSecondary
                    )
                } else {
                    ui.scannedDevices.forEach { dev ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .background(palette.segmentTrack)
                                .clickable { onSelect(dev) }
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column {
                                Text(dev.name, fontSize = 14.sp, fontWeight = FontWeight.Medium, color = palette.textPrimary)
                                Text(dev.address, fontSize = 11.sp, color = palette.textSecondary)
                            }
                            Text("${dev.rssi} dBm", fontSize = 12.sp, color = palette.primary)
                        }
                    }
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onScan) {
                Text("重新扫描", color = palette.primary)
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text("关闭", color = palette.textSecondary)
            }
        }
    )
}

// ============================================================================
// Reusable UI Building Blocks
// ============================================================================

@Composable
private fun SectionCard(content: @Composable () -> Unit) {
    val palette = LocalRoundPalette.current
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(palette.card)
            .border(1.dp, palette.cardBorder, RoundedCornerShape(18.dp))
            .padding(16.dp)
    ) {
        content()
    }
}

@Composable
private fun InfoRow(label: String, value: String) {
    val palette = LocalRoundPalette.current
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.Top
    ) {
        Text(label, fontSize = 14.sp, color = palette.textSecondary)
        Spacer(Modifier.width(12.dp))
        Text(
            text = value,
            fontSize = 14.sp,
            fontWeight = FontWeight.Medium,
            color = palette.textPrimary,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun SettingsActionRow(
    title: String,
    subtitle: String,
    titleColor: Color = Color.Unspecified,
    onClick: () -> Unit
) {
    val palette = LocalRoundPalette.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                fontSize = 16.sp,
                fontWeight = FontWeight.Medium,
                color = if (titleColor == Color.Unspecified) palette.textPrimary else titleColor
            )
            Spacer(Modifier.height(3.dp))
            Text(text = subtitle, fontSize = 12.sp, color = palette.textSecondary, lineHeight = 17.sp)
        }
        Text("›", fontSize = 22.sp, color = palette.textSecondary, modifier = Modifier.padding(start = 8.dp))
    }
}

@Composable
private fun SegmentedBar(
    options: List<String>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit
) {
    val palette = LocalRoundPalette.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(palette.segmentTrack)
            .padding(4.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        options.forEachIndexed { idx, label ->
            val selected = idx == selectedIndex
            Box(
                modifier = Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(10.dp))
                    .background(if (selected) palette.segmentSelected else Color.Transparent)
                    .then(
                        if (selected) Modifier.border(1.dp, palette.cardBorder, RoundedCornerShape(10.dp))
                        else Modifier
                    )
                    .clickable { onSelect(idx) }
                    .padding(vertical = 10.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = label,
                    fontSize = 14.sp,
                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                    color = if (selected) palette.primary else palette.textPrimary
                )
            }
        }
    }
}

@Composable
private fun RoundBottomNavBar(selectedTab: Int, onSelect: (Int) -> Unit) {
    val palette = LocalRoundPalette.current
    val items = listOf("首页", "主题", "设置")
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(palette.navBar)
    ) {
        HorizontalDivider(color = palette.divider)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(vertical = 8.dp),
            horizontalArrangement = Arrangement.SpaceEvenly
        ) {
            items.forEachIndexed { idx, label ->
                val selected = idx == selectedTab
                val tint = if (selected) palette.primary else palette.textSecondary
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .clickable { onSelect(idx) },
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(16.dp))
                            .background(if (selected) palette.primarySoft else Color.Transparent)
                            .padding(horizontal = 20.dp, vertical = 5.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        TabIcon(index = idx, tint = tint)
                    }
                    Spacer(Modifier.height(3.dp))
                    Text(
                        text = label,
                        fontSize = 12.sp,
                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                        color = tint
                    )
                }
            }
        }
    }
}

@Composable
private fun TabIcon(index: Int, tint: Color) {
    Canvas(modifier = Modifier.size(20.dp)) {
        val w = size.width; val h = size.height
        val stroke = Stroke(width = 3.6f, cap = StrokeCap.Round, join = StrokeJoin.Round)
        when (index) {
            0 -> { // Home house icon
                val p = Path().apply {
                    moveTo(w * 0.14f, h * 0.46f)
                    lineTo(w * 0.50f, h * 0.15f)
                    lineTo(w * 0.86f, h * 0.46f)
                    lineTo(w * 0.86f, h * 0.86f)
                    lineTo(w * 0.14f, h * 0.86f)
                    close()
                }
                drawPath(p, color = tint, style = stroke)
            }
            1 -> { // Theme moon/sparkle icon
                drawCircle(color = tint, radius = w * 0.30f, center = Offset(w * 0.45f, h * 0.55f), style = stroke)
                drawLine(tint, Offset(w * 0.72f, h * 0.18f), Offset(w * 0.72f, h * 0.36f), strokeWidth = 3.4f, cap = StrokeCap.Round)
                drawLine(tint, Offset(w * 0.63f, h * 0.27f), Offset(w * 0.81f, h * 0.27f), strokeWidth = 3.4f, cap = StrokeCap.Round)
            }
            else -> { // Settings gear circle
                drawCircle(color = tint, radius = w * 0.22f, center = Offset(w * 0.5f, h * 0.5f), style = stroke)
                drawCircle(color = tint, radius = w * 0.38f, center = Offset(w * 0.5f, h * 0.5f), style = Stroke(width = 2.6f))
            }
        }
    }
}

@Composable
private fun BluetoothIcon(connected: Boolean, tint: Color) {
    Canvas(modifier = Modifier.size(20.dp)) {
        val w = size.width; val h = size.height
        val p = Path().apply {
            moveTo(w * 0.30f, h * 0.30f)
            lineTo(w * 0.72f, h * 0.68f)
            lineTo(w * 0.50f, h * 0.88f)
            lineTo(w * 0.50f, h * 0.12f)
            lineTo(w * 0.72f, h * 0.32f)
            lineTo(w * 0.30f, h * 0.70f)
        }
        drawPath(p, color = tint, style = Stroke(width = 3.5f, cap = StrokeCap.Round, join = StrokeJoin.Round))
        if (!connected) {
            drawLine(tint, Offset(w * 0.15f, h * 0.15f), Offset(w * 0.85f, h * 0.85f), strokeWidth = 3.2f, cap = StrokeCap.Round)
        }
    }
}
