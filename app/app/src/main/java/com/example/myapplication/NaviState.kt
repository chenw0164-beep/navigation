package com.example.myapplication

const val DEFAULT_HOME_TITLE = "小牛来的导航器"
const val MAX_HOME_TITLE_CHARS = 8

fun limitHomeTitleInput(value: String): String {
    val singleLine = value.replace("\r", "").replace("\n", "")
    val count = singleLine.codePointCount(0, singleLine.length)
    if (count <= MAX_HOME_TITLE_CHARS) return singleLine
    val end = singleLine.offsetByCodePoints(0, MAX_HOME_TITLE_CHARS)
    return singleLine.substring(0, end)
}

fun normalizeHomeTitle(value: String?): String {
    val cleaned = limitHomeTitleInput(value.orEmpty()).trim()
    return cleaned.ifEmpty { DEFAULT_HOME_TITLE }
}

/**
 * 导航 UI 状态（由高德数据解析而来，供 UI 与 BLE 下发共用）。
 */
data class NaviUiState(
    var status: String = "未连接",
    var road: String = "-",
    var nextRoad: String = "-",
    var remainingMeters: String = "-",
    var remainingTime: String = "-",
    var speed: String = "-",
    var nextActionMeters: String = "-",
    var lightCount: String = "-",
    var lane: String = "-",
    var trafficLight: String = "-",
    var location: String = "-",
    var heading: String = "-",
    var lastUpdateTime: String = "-",
    var updateCount: Int = 0,
    var structuredInfo: String = "-",
    var nextAction: String = "-",
    var speedLimit: String = "-",
    var serviceArea: String = "-",
    var camera: String = "-",
    // 结构化原始值：供蓝牙快照下发到 ESP32 屏
    var speedLimitKph: Int = -1,
    var speedLimitDistM: Long = -1L,
    var speedLimitTs: Long = 0L,   // 最近一次限速更新时刻(ms)
    var cameraCount: Int = -1,
    var cameraDistM: Long = -1L,
    var tollGate: String = "-",
    var congestion: String = "-",
    var broadcast: String = "-",
    var arrival: String = "-",
    var maneuverId: Int = -1,
    var bleStatus: String = "未启动",
    var remainingMetersRaw: Long = -1L,
    var remainingSecondsRaw: Long = -1L,
    var nextActionMetersRaw: Long = -1L,
    var speedRaw: Double = -1.0,
    var lightCountRaw: Long = -1L,
    var trafficLightSecondsRaw: Long = -1L,
    var trafficLightStatusRaw: Int = -1,
    var trafficLightUpdateMs: Long = 0L,
    // 独立桥接来源：不借用 navActive，也不覆盖高德自己的灯态缓存。
    var trafficPilotStatus: String = "等待桥接版数据",
    var trafficPilotText: String = "-",
    var trafficPilotFresh: Boolean = false,
    var cruiseGpsStatus: String = "请授权巡航定位",
    var cruiseSpeedText: String = "-- km/h",
    var cruiseLimitText: String = "限速 --",
    // --- 协议 v2：导航激活状态 + 结构化车道（FFE1 JSON / FFE2 位图共用） ---
    var navActive: Boolean = false,
    var arrived: Boolean = false,
    var arrivalEventMs: Long = 0L,
    var amapConnected: Boolean = false,
    var lastNavUpdateMs: Long = 0L,
    var laneArrows: IntArray = IntArray(0),
    var laneOpt: IntArray = IntArray(0),
    var laneRecDir: IntArray = IntArray(0),
    var laneCur: Int = -1,
    var laneTotal: Int = 0,
    var lastLaneUpdateMs: Long = 0L
)
