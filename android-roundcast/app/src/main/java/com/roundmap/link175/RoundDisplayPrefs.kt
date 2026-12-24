package com.roundmap.link175

import android.content.Context
import java.util.Calendar
import java.util.Locale

enum class AppThemeMode(val wire: String, val label: String) {
    SYSTEM("system", "跟随系统"),
    LIGHT("light", "浅色"),
    DARK("dark", "深色");

    companion object {
        fun fromWire(v: String?): AppThemeMode = entries.firstOrNull { it.wire == v } ?: SYSTEM
    }
}

enum class ScreenDisplayMode(val wire: String, val label: String) {
    AUTO("auto", "自动"),
    DAY("day", "日间"),
    NIGHT("night", "夜间");

    companion object {
        fun fromWire(v: String?): ScreenDisplayMode = entries.firstOrNull { it.wire == v } ?: AUTO
    }
}

enum class ReceiverPage(val wire: String, val label: String) {
    HOME("home", "主页"),
    NAV_MAP("roadmap", "导航页"),
    CLASSIC("classic_nav", "经典版"),
    CRUISE("classic_cruise", "巡航页");

    companion object {
        fun fromWire(v: String?): ReceiverPage = when (v) {
            "home", "classic_clock" -> HOME
            "roadmap", "nav" -> NAV_MAP
            "classic_nav", "classic" -> CLASSIC
            "classic_cruise", "cruise" -> CRUISE
            else -> HOME
        }
    }
}

enum class ScreenLayoutMode(val wire: String, val label: String) {
    CLASSIC("classic_nav", "经典版"),
    LIVEMAP("roadmap", "导航页");

    companion object {
        fun fromWire(v: String?): ScreenLayoutMode = when (v) {
            "classic", "classic_nav" -> CLASSIC
            "roadmap", "nav" -> LIVEMAP
            else -> LIVEMAP
        }
    }
}

enum class ClassicStandbyMode(val wire: String, val label: String) {
    TIME_SPEED("classic_clock", "时间速度"),
    TRAFFIC_CRUISE("classic_cruise", "红绿灯巡航");

    companion object {
        fun fromWire(v: String?): ClassicStandbyMode = entries.firstOrNull { it.wire == v } ?: TRAFFIC_CRUISE
    }
}

enum class MapSourceMode(val wire: String, val label: String) {
    ONLINE_ONLY("online_only", "仅用在线地图"),
    OFFLINE_ONLY("offline_only", "仅用离线地图"),
    ONLINE_FIRST("online_first", "在线地图优先"),
    OFFLINE_FIRST("offline_first", "离线地图优先");

    companion object {
        fun fromWire(v: String?): MapSourceMode = entries.firstOrNull { it.wire == v } ?: OFFLINE_FIRST
    }
}

data class ScannedDisplay(
    val name: String,
    val address: String,
    val rssi: Int
)

data class RoundCastSettings(
    val appThemeMode: AppThemeMode = AppThemeMode.SYSTEM,
    val screenDisplayMode: ScreenDisplayMode = ScreenDisplayMode.AUTO,
    val dayStartMinute: Int = 7 * 60,
    val nightStartMinute: Int = 19 * 60,
    val screenLayout: ScreenLayoutMode = ScreenLayoutMode.LIVEMAP,
    val classicStandby: ClassicStandbyMode = ClassicStandbyMode.TRAFFIC_CRUISE,
    val mapSourceMode: MapSourceMode = MapSourceMode.OFFLINE_FIRST,
    val mapViewRadiusM: Int = 150,
    val screenBrightness: Int = 100,
    val savedAddress: String = "",
    val savedName: String = ""
) {
    fun highwayViewRadiusM(): Int =
        kotlin.math.round(mapViewRadiusM.coerceIn(80, 360) * (0.72 / 0.42)).toInt().coerceAtMost(620)
    fun effectiveScreenDark(minuteOfDay: Int = currentMinuteOfDay()): Boolean = when (screenDisplayMode) {
        ScreenDisplayMode.DAY -> false
        ScreenDisplayMode.NIGHT -> true
        ScreenDisplayMode.AUTO -> !isDaylightMinute(minuteOfDay, dayStartMinute, nightStartMinute)
    }

    fun effectiveNavStyleWire(): String = when (screenLayout) {
        ScreenLayoutMode.LIVEMAP -> "roadmap"
        ScreenLayoutMode.CLASSIC -> "classic_nav"
    }

    fun effectiveUiLayoutWire(): String = when (screenLayout) {
        ScreenLayoutMode.LIVEMAP -> "roadmap"
        ScreenLayoutMode.CLASSIC -> "classic_nav"
    }

    companion object {
        fun currentMinuteOfDay(): Int {
            val c = Calendar.getInstance()
            return c.get(Calendar.HOUR_OF_DAY) * 60 + c.get(Calendar.MINUTE)
        }

        fun isDaylightMinute(nowMin: Int, dayStart: Int, nightStart: Int): Boolean {
            val n = ((nowMin % 1440) + 1440) % 1440
            val d = ((dayStart % 1440) + 1440) % 1440
            val ng = ((nightStart % 1440) + 1440) % 1440
            if (d == ng) return true
            return if (d < ng) (n in d until ng) else (n >= d || n < ng)
        }

        fun formatMinutes(totalMin: Int): String {
            val m = ((totalMin % 1440) + 1440) % 1440
            return String.format(Locale.US, "%02d:%02d", m / 60, m % 60)
        }
    }
}

enum class OfflineDownloadPhase {
    IDLE,
    FETCHING_CATALOG,
    CATALOG_READY,
    DOWNLOADING,
    ERROR
}

data class OfflineDownloadUiState(
    val phase: OfflineDownloadPhase = OfflineDownloadPhase.IDLE,
    val statusText: String = "",
    val catalog: ProvincialMapCatalog? = null,
    val activeProvinceName: String = "",
    val downloadedBytes: Long = 0L,
    val totalBytes: Long = 0L,
    val errorMessage: String = ""
)

data class RoundCastUiState(
    val bleConnected: Boolean = false,
    val bleScanning: Boolean = false,
    val bleStatus: String = "未连接",
    val connectedDeviceName: String = "",
    val connectedDeviceAddress: String = "",
    val scannedDevices: List<ScannedDisplay> = emptyList(),
    val locationStatus: String = "等待定位",
    val hasLocationPermission: Boolean = false,
    val hasBluetoothPermission: Boolean = false,
    val latWgs84: Double = Double.NaN,
    val lonWgs84: Double = Double.NaN,
    val accuracyM: Double = Double.NaN,
    val speedKph: Double = -1.0,
    val headingDeg: Double = 0.0,
    val headingLabel: String = "北",
    val currentRoadName: String = "无名道路",
    val mapStatus: String = "等待定位",
    val liveSegmentCount: Int = 0,
    val cachedTileCount: Int = 0,
    val downloadedProvinces: List<DownloadedProvinceMap> = emptyList(),
    val offlineDownloadUi: OfflineDownloadUiState = OfflineDownloadUiState(),
    val offlineRoadStatus: String = "未下载离线地图",
    val offlineSignalStatus: String = "内置东莞红绿灯路口库",
    val osmSignalDistM: Int = -1,
    val tripDistanceMeters: Double = 0.0,
    val amapConnected: Boolean = false,
    val amapStatus: String = "等待高德导航",
    val amapNavActive: Boolean = false,
    val amapSummary: String = "高德未在导航",
    val speedLimitKph: Int = -1,
    val speedLimitDistM: Long = -1L,
    val speedLimitSource: String = "",
    val portableCastConflict: Boolean = false,
    val amapDiagLogs: List<String> = emptyList(),
    val receiverPage: ReceiverPage = ReceiverPage.HOME,
    val settings: RoundCastSettings = RoundCastSettings()
)

class RoundDisplayPrefs(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("round_map_175", Context.MODE_PRIVATE)

    fun loadSettings(): RoundCastSettings = RoundCastSettings(
        appThemeMode = AppThemeMode.fromWire(prefs.getString("app_theme", null)),
        screenDisplayMode = ScreenDisplayMode.fromWire(prefs.getString("screen_display_mode", null)),
        dayStartMinute = prefs.getInt("day_start_min", 7 * 60).coerceIn(0, 1439),
        nightStartMinute = prefs.getInt("night_start_min", 19 * 60).coerceIn(0, 1439),
        screenLayout = ScreenLayoutMode.fromWire(prefs.getString("screen_layout", null)),
        classicStandby = ClassicStandbyMode.fromWire(prefs.getString("classic_standby", null)),
        mapSourceMode = MapSourceMode.fromWire(prefs.getString("map_source_mode", null)),
        mapViewRadiusM = prefs.getInt("map_view_radius_m", 150).coerceIn(80, 360),
        screenBrightness = prefs.getInt("screen_brightness", 100).coerceIn(15, 100),
        savedAddress = prefs.getString("saved_addr", "") ?: "",
        savedName = prefs.getString("saved_name", "") ?: ""
    )

    fun saveSettings(s: RoundCastSettings) {
        prefs.edit()
            .putString("app_theme", s.appThemeMode.wire)
            .putString("screen_display_mode", s.screenDisplayMode.wire)
            .putInt("day_start_min", s.dayStartMinute)
            .putInt("night_start_min", s.nightStartMinute)
            .putString("screen_layout", s.screenLayout.wire)
            .putString("classic_standby", s.classicStandby.wire)
            .putString("map_source_mode", s.mapSourceMode.wire)
            .putInt("map_view_radius_m", s.mapViewRadiusM.coerceIn(80, 360))
            .putInt("screen_brightness", s.screenBrightness)
            .putString("saved_addr", s.savedAddress)
            .putString("saved_name", s.savedName)
            .apply()
    }

    fun loadTripMeters(): Double = java.lang.Double.longBitsToDouble(
        prefs.getLong("trip_meters_bits", java.lang.Double.doubleToRawLongBits(0.0))
    ).takeIf { it.isFinite() && it >= 0.0 } ?: 0.0

    fun saveTripMeters(meters: Double) {
        prefs.edit()
            .putLong("trip_meters_bits", java.lang.Double.doubleToRawLongBits(meters.coerceAtLeast(0.0)))
            .apply()
    }
}
