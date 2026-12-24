package com.roundmap.link175

import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.ServiceConnection
import android.os.Build
import android.os.DeadObjectException
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.RemoteException
import android.os.SystemClock
import android.util.Base64
import android.util.Log
import com.amap.linksdk.aidldefine.ILinkSdkCallback
import com.amap.linksdk.aidldefine.ILinkSdkControl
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
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

data class AmapNavSnapshot(
    val amapConnected: Boolean = false,
    val amapStatus: String = "等待高德导航",
    val navActive: Boolean = false,
    val arrived: Boolean = false,
    val explicitEnd: Boolean = false,
    val arrivalEventMs: Long = 0L,
    val road: String = "",
    val nextRoad: String = "",
    val maneuverId: Int = -1,
    val actionLabel: String = "",
    val nextMeters: Long = -1L,
    val remainMeters: Long = -1L,
    val remainSeconds: Long = -1L,
    val eta: String = "-",
    val speedKph: Double = -1.0,
    val lightCount: Long = -1L,
    val speedLimitKph: Int = -1,
    val speedLimitDistM: Long = -1L,
    val roadSpeedLimitKph: Int = -1,
    val roadSpeedLimitElapMs: Long = 0L,
    val roadLimitRefreshPending: Boolean = false,
    val facilitySpeedLimitKph: Int = -1,
    val facilitySpeedLimitDistM: Long = -1L,
    val facilitySpeedLimitElapMs: Long = 0L,
    val facilitySpeedLimitRoad: String = "",
    val cameraSpeedLimitKph: Int = -1,
    val cameraSpeedLimitDistM: Long = -1L,
    val cameraSpeedLimitElapMs: Long = 0L,
    val cameraSpeedLimitRoad: String = "",
    val speedLimitSource: String = "",
    val cameraCount: Int = -1,
    val cameraDistM: Long = -1L,
    val trafficLightSeconds: Long = -1L,
    val trafficLightStatus: Int = -1,
    val trafficLightUpdatedMs: Long = 0L,
    val trafficLightUpdatedElapMs: Long = 0L,
    val laneArrows: IntArray = IntArray(0),
    val laneOpt: IntArray = IntArray(0),
    val laneRecDir: IntArray = IntArray(0),
    val laneCur: Int = -1,
    val latWgs84: Double = Double.NaN,
    val lonWgs84: Double = Double.NaN,
    val headingDeg: Double = Double.NaN,
    val locationUpdatedMs: Long = 0L,
    val locationUpdatedElapMs: Long = 0L,
    val navUpdatedMs: Long = 0L,
    val navUpdatedElapMs: Long = 0L,
    val routePathId: Long = 0L,
    val routeUpdatedMs: Long = 0L,
    val routeTotalMeters: Long = -1L,
    val routeSegmentsWgs84: List<RoadSegment> = emptyList()
) {
    companion object {
        /** While bound to AMap, allow long parking / red-light silence without falsely ending navigation. */
        const val NAV_SILENCE_BOUND_MS = 120_000L
        /** When AMap process is disconnected/dead, exit stale nav after 30s if it doesn't recover. */
        const val NAV_SILENCE_UNBOUND_MS = 30_000L
        const val LOC_FRESH_MS = 8_000L
        const val TRAFFIC_LIGHT_FRESH_MS = 5_000L
        /** Hold active road speed limit across brief intersection maxSpeed=0 blips on the same road. */
        const val ROAD_LIMIT_ZERO_GRACE_MS = 35_000L
        /** Keep AMap background-cruise road speed limit fresh up to 45s when not actively navigating. */
        const val CRUISE_ROAD_LIMIT_FRESH_MS = 45_000L
        /** Keep upcoming/active type=21 roadFacility speed-sign limit fresh up to 45s across road changes / cruise. */
        const val FACILITY_LIMIT_FRESH_MS = 45_000L
        /** While actively navigating on the SAME road, keep a posted type=21 facility limit up to 3 min. */
        const val NAV_SAME_ROAD_FACILITY_FRESH_MS = 180_000L
        /** Keep approaching speed-camera limit fresh up to 25s (60s while on same road in active nav). */
        const val CAMERA_LIMIT_FRESH_MS = 25_000L
        const val NAV_SAME_ROAD_CAMERA_FRESH_MS = 60_000L
    }

    private fun isSameLimitRoad(savedRoad: String): Boolean {
        if (!AmapAidlBridge.isMeaningfulRoadName(savedRoad) || !AmapAidlBridge.isMeaningfulRoadName(road)) return false
        return savedRoad.trim() == road.trim() || !AmapAidlBridge.isSignificantRoadTransition(savedRoad, road)
    }

    /**
     * Resolves active navigation speed limit (km/h), distance (m), and source tag by fusing:
     * 1) current-road posted limit (`type=27` / `type=4`),
     * 2) upcoming/active speed-limit sign (`type=21` `actionKey="speed_limit"` or `type=8` TTS),
     * 3) approaching speed-camera limit (`type=21` `actionKey="camera"` / `subCameraExt` or `type=8` TTS).
     * When both facility and camera limits are fresh, the more recently updated source wins
     * (with facility preferred on equal timestamps).
     */
    fun effectiveSpeedLimitDetail(nowElapMs: Long = SystemClock.elapsedRealtime()): Triple<Int, Long, String> {
        if (roadSpeedLimitKph in 1..200) {
            return Triple(roadSpeedLimitKph, 0L, "road")
        }
        val facTtl = if (navActive && isSameLimitRoad(facilitySpeedLimitRoad)) {
            NAV_SAME_ROAD_FACILITY_FRESH_MS
        } else {
            FACILITY_LIMIT_FRESH_MS
        }
        val facFresh = facilitySpeedLimitKph in 1..200 && facilitySpeedLimitElapMs > 0L &&
            (nowElapMs - facilitySpeedLimitElapMs) in 0L..facTtl
        val camTtl = if (navActive && isSameLimitRoad(cameraSpeedLimitRoad)) {
            NAV_SAME_ROAD_CAMERA_FRESH_MS
        } else {
            CAMERA_LIMIT_FRESH_MS
        }
        val camFresh = cameraSpeedLimitKph in 1..200 && cameraSpeedLimitElapMs > 0L &&
            (nowElapMs - cameraSpeedLimitElapMs) in 0L..camTtl
        if (camFresh && (!facFresh || cameraSpeedLimitElapMs > facilitySpeedLimitElapMs)) {
            return Triple(cameraSpeedLimitKph, cameraSpeedLimitDistM, "camera")
        }
        if (facFresh) {
            return Triple(facilitySpeedLimitKph, facilitySpeedLimitDistM, "facility")
        }
        if (speedLimitKph in 1..200 && roadSpeedLimitElapMs == 0L &&
            facilitySpeedLimitElapMs == 0L && cameraSpeedLimitElapMs == 0L
        ) {
            return Triple(speedLimitKph, speedLimitDistM, speedLimitSource.ifBlank { "road" })
        }
        return Triple(-1, -1L, "")
    }

    fun effectiveSpeedLimit(nowElapMs: Long = SystemClock.elapsedRealtime()): Pair<Int, Long> {
        val (lim, dist, _) = effectiveSpeedLimitDetail(nowElapMs)
        return lim to dist
    }

    /**
     * Resolves fresh speed limit (km/h) & distance (m) for cruise mode (non-nav),
     * enforcing bounded freshness on road/facility/camera sources so stale limits expire cleanly.
     */
    fun effectiveCruiseSpeedLimit(nowElapMs: Long = SystemClock.elapsedRealtime()): Pair<Int, Long> {
        if (roadSpeedLimitKph in 1..200 && roadSpeedLimitElapMs > 0L &&
            (nowElapMs - roadSpeedLimitElapMs) in 0L..CRUISE_ROAD_LIMIT_FRESH_MS
        ) {
            return roadSpeedLimitKph to 0L
        }
        if (facilitySpeedLimitKph in 1..200 && facilitySpeedLimitElapMs > 0L &&
            (nowElapMs - facilitySpeedLimitElapMs) in 0L..FACILITY_LIMIT_FRESH_MS
        ) {
            return facilitySpeedLimitKph to facilitySpeedLimitDistM
        }
        if (cameraSpeedLimitKph in 1..200 && cameraSpeedLimitElapMs > 0L &&
            (nowElapMs - cameraSpeedLimitElapMs) in 0L..CAMERA_LIMIT_FRESH_MS
        ) {
            return cameraSpeedLimitKph to cameraSpeedLimitDistM
        }
        return -1 to -1L
    }

    fun isNavFresh(
        nowWallMs: Long = System.currentTimeMillis(),
        nowElapMs: Long = -1L,
        amapBound: Boolean = amapConnected
    ): Boolean {
        if (!navActive) return false
        val ttl = if (amapBound) NAV_SILENCE_BOUND_MS else NAV_SILENCE_UNBOUND_MS
        if (nowElapMs >= 0L && navUpdatedElapMs > 0L) {
            return (nowElapMs - navUpdatedElapMs) in 0L..ttl
        }
        return navUpdatedMs > 0L && (nowWallMs - navUpdatedMs) in 0L..ttl
    }

    fun locationAgeMs(
        nowWallMs: Long = System.currentTimeMillis(),
        nowElapMs: Long = -1L
    ): Long {
        if (latWgs84.isNaN() || lonWgs84.isNaN()) return Long.MAX_VALUE
        if (nowElapMs >= 0L && locationUpdatedElapMs > 0L) {
            return (nowElapMs - locationUpdatedElapMs).coerceAtLeast(0L)
        }
        if (locationUpdatedMs > 0L) {
            return (nowWallMs - locationUpdatedMs).coerceAtLeast(0L)
        }
        return Long.MAX_VALUE
    }

    fun isLocationFresh(
        nowWallMs: Long = System.currentTimeMillis(),
        nowElapMs: Long = -1L
    ): Boolean = locationAgeMs(nowWallMs, nowElapMs) in 0L..LOC_FRESH_MS

    fun isTrafficLightFresh(
        nowWallMs: Long = System.currentTimeMillis(),
        nowElapMs: Long = -1L
    ): Boolean {
        if (trafficLightSeconds <= 0L || trafficLightStatus <= 0) return false
        if (nowElapMs >= 0L && trafficLightUpdatedElapMs > 0L) {
            return (nowElapMs - trafficLightUpdatedElapMs) in 0L..TRAFFIC_LIGHT_FRESH_MS
        }
        return trafficLightUpdatedMs > 0L && (nowWallMs - trafficLightUpdatedMs) in 0L..TRAFFIC_LIGHT_FRESH_MS
    }
}

enum class AmapPollAction {
    NONE,
    REAUTH,
    CMD_STATUS_5,
    CMD_ROUTE_7
}

/**
 * Pure event-driven polling policy for AmapLinkService.
 * AMap's LargeDataManager (`sq3`) leaks 2 FDs + 1 mmap per >1700B payload, so we NEVER spam
 * `cmd=5`/`cmd=7` at 600ms: we rely on push callbacks while active, only fetch `cmd=7` when
 * a route track is missing, only probe `cmd=5` after >=8s silence (max once per 10s), and
 * proactively renew the 60-minute auth token at 45 minutes.
 */
object AmapPollPolicy {
    const val TOKEN_PROACTIVE_REFRESH_MS = 45 * 60_000L
    const val CALLBACK_SILENCE_PROBE_MS = 8_000L
    const val CMD5_PROBE_GAP_MS = 10_000L
    const val CMD7_BASE_RETRY_GAP_MS = 10_000L
    const val CMD7_MAX_RETRY_GAP_MS = 60_000L
    const val TL_SILENCE_PROBE_MS = 3_500L
    const val TL_CMD5_GAP_MS = 4_000L
    const val ROAD_LIMIT_CMD5_GAP_MS = 8_000L
    const val NO_LIMIT_CMD5_GAP_MS = 30_000L
    const val FACILITY_LIMIT_REFRESH_GAP_MS = 60_000L

    fun cmd7BackoffMs(retryCount: Int): Long {
        val shift = retryCount.coerceIn(0, 3)
        return (CMD7_BASE_RETRY_GAP_MS shl shift).coerceAtMost(CMD7_MAX_RETRY_GAP_MS)
    }

    fun decide(
        nowElapMs: Long,
        authObtainedElapMs: Long,
        lastCallbackElapMs: Long,
        lastCmd5ElapMs: Long,
        lastCmd7ElapMs: Long,
        navActive: Boolean,
        hasRouteSegments: Boolean,
        initialStatusPending: Boolean,
        navSessionCmd5Pending: Boolean = false,
        hasActiveTrafficLight: Boolean = false,
        lastTrafficLightElapMs: Long = 0L,
        roadLimitCmd5Pending: Boolean = false,
        cmd7RetryCount: Int = 0,
        hasSpeedLimit: Boolean = true,
        hasRoadSpeedLimit: Boolean = true
    ): AmapPollAction {
        if (authObtainedElapMs <= 0L || (nowElapMs - authObtainedElapMs) >= TOKEN_PROACTIVE_REFRESH_MS) {
            return AmapPollAction.REAUTH
        }
        if (initialStatusPending || navSessionCmd5Pending) {
            return AmapPollAction.CMD_STATUS_5
        }
        if (navActive && !hasRouteSegments) {
            val gap = cmd7BackoffMs(cmd7RetryCount)
            if (lastCmd7ElapMs <= 0L || (nowElapMs - lastCmd7ElapMs) >= gap) {
                return AmapPollAction.CMD_ROUTE_7
            }
        }
        // After a real road-name transition, issue one debounced cmd=5 snapshot so AMap refreshes
        // type=27/type=21 speed limits for the new road without spamming LargeDataManager.
        if (navActive && roadLimitCmd5Pending &&
            (lastCmd5ElapMs <= 0L || (nowElapMs - lastCmd5ElapMs) >= ROAD_LIMIT_CMD5_GAP_MS)
        ) {
            return AmapPollAction.CMD_STATUS_5
        }
        // Keep active traffic-light countdown from flickering out at the 5s freshness cutoff
        // if AMap briefly pauses pushes while waiting at a red light (lightweight cmd=5 only, never cmd=7).
        if (navActive && hasActiveTrafficLight && lastTrafficLightElapMs > 0L &&
            (nowElapMs - lastTrafficLightElapMs) >= TL_SILENCE_PROBE_MS &&
            (lastCmd5ElapMs <= 0L || (nowElapMs - lastCmd5ElapMs) >= TL_CMD5_GAP_MS)
        ) {
            return AmapPollAction.CMD_STATUS_5
        }
        // Only probe cmd=5 on silence or gentle speed-limit refresh while ACTIVELY navigating!
        // Never spam cmd=5 while idle (avoids waking AMap overnight and prevents FD leaks).
        if (navActive) {
            val silentLongEnough = lastCallbackElapMs <= 0L ||
                (nowElapMs - lastCallbackElapMs) >= CALLBACK_SILENCE_PROBE_MS
            if (silentLongEnough &&
                (lastCmd5ElapMs <= 0L || (nowElapMs - lastCmd5ElapMs) >= CMD5_PROBE_GAP_MS)
            ) {
                return AmapPollAction.CMD_STATUS_5
            }
            if (!hasSpeedLimit &&
                (lastCmd5ElapMs <= 0L || (nowElapMs - lastCmd5ElapMs) >= NO_LIMIT_CMD5_GAP_MS)
            ) {
                return AmapPollAction.CMD_STATUS_5
            }
            if (!hasRoadSpeedLimit &&
                (lastCmd5ElapMs <= 0L || (nowElapMs - lastCmd5ElapMs) >= FACILITY_LIMIT_REFRESH_GAP_MS)
            ) {
                return AmapPollAction.CMD_STATUS_5
            }
        }
        return AmapPollAction.NONE
    }
}

/**
 * Direct lightweight AmapLinkService AIDL bridge for 圆屏路网.
 * Connects directly to the user's running AMap (高德地图) app — zero SDK bloat, zero API key required.
 */
class AmapAidlBridge(
    private val context: Context,
    private val onUpdate: (AmapNavSnapshot) -> Unit
) : ServiceConnection {

    companion object {
        private const val TAG = "RoundAmapAidl"
        const val AMAP_PACKAGE = "com.autonavi.minimap"
        const val PORTABLE_CAST_PACKAGE = "com.wuyongnaodong.portablecast"
        const val AMAP_SERVICE = "com.amap.bundle.wearable.connect.glass.AmapLinkService"
        const val AMAP_ACTION_NAV = "com.autonavi.minimap.service.NAVIGATION_SERVICE"
        const val AMAP_ACTION_TRAFFIC_LIGHT_NEW = "com.autonavi.minimap.action.TRAFFIC_LIGHT_NEW"
        const val AMAP_TRAFFIC_LIGHT_SERVICE = "com.autonavi.bundle.routecommon.trafficlight.TrafficLightNewService"
        const val AMAP_ACTION_IMMERSE_NAVI = "com.amap.minimap.immersenavi.AMapImmerseNaviService"
        const val AMAP_IMMERSE_NAVI_SERVICE = "com.autonavi.minimap.immersenavi.AMapImmerseNaviService"
        const val ACTION_AMAP_STANDARD_BROADCAST = "AUTONAVI_STANDARD_BROADCAST_SEND"
        private const val BIND_FLAGS_HIGH_PRIORITY =
            Context.BIND_AUTO_CREATE or Context.BIND_ABOVE_CLIENT or Context.BIND_IMPORTANT or 0x1000
        private const val EXTRA_API_KEY = "com.amap.linksdk.extra.API_KEY"
        private const val EXTRA_CLIENT_VERSION = "com.amap.linksdk.extra.CLIENT_VERSION"
        private const val EXTRA_AUTH_TS = "com.amap.linksdk.extra.API_KEY_AUTH_TS"
        private const val EXTRA_AUTH_SCODE = "com.amap.linksdk.extra.API_KEY_AUTH_SCODE"
        private const val EXTRA_AUTH_DOMAIN = "com.amap.linksdk.extra.API_KEY_AUTH_DOMAIN"
        private const val MAX_LANES = 6
        private const val ROUTE_REPARSE_INTERVAL_MS = 5_000L
        private const val WATCHDOG_INTERVAL_MS = 2_000L
        private const val REBIND_BACKOFF_MS = 1_500L
        private const val NAV_SILENCE_SOFT_REREG_MS = 25_000L
        private const val NAV_SILENCE_HARD_REBIND_MS = 55_000L
        private const val ROAD_LIMIT_REFRESH_TIMEOUT_MS = 12_000L
        private const val MAX_DIAG_LOGS = 32

        fun isPortableCastEnabled(context: Context): Boolean {
            return try {
                val ai = context.packageManager.getApplicationInfo(PORTABLE_CAST_PACKAGE, 0)
                ai.enabled
            } catch (_: Exception) {
                false
            }
        }

        data class RouteProgressResult(
            val remainingSegments: List<RoadSegment>,
            val totalMeters: Long,
            val tbar: String,
            val snappedOnRoute: Boolean
        )

        /**
         * Parses AMap AmapLinkService type=2 route geometry JSON (`highlightRoute` +
         * `info[routeId].segmentInfo[].linkInfo[]` GCJ-02 coordinates & traffic status)
         * into WGS-84 RoadSegments with roadClass 4 (clear), 5 (slow), or 6 (congested),
         * while storing the exact AMap 1..4 traffic status in `RoadSegment.flags` for `tbar`.
         */
        fun parseType2RouteJson(obj: JSONObject): Pair<Long, List<RoadSegment>> {
            val info = obj.optJSONObject("info") ?: return 0L to emptyList()
            var pathId = obj.optLong("highlightRoute", 0L)
            var routeObj: JSONObject? = if (pathId != 0L) info.optJSONObject(pathId.toString()) else null
            if (routeObj == null) {
                val keys = info.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    val cand = info.optJSONObject(k)
                    if (cand != null) {
                        routeObj = cand
                        if (pathId == 0L) pathId = k.toLongOrNull() ?: 0L
                        break
                    }
                }
            }
            val segments = routeObj?.optJSONArray("segmentInfo") ?: return pathId to emptyList()
            val out = ArrayList<RoadSegment>(512)
            var prevEndLat = Double.NaN
            var prevEndLon = Double.NaN

            for (sIdx in 0 until segments.length()) {
                val segObj = segments.optJSONObject(sIdx) ?: continue
                val links = segObj.optJSONArray("linkInfo") ?: continue
                for (lIdx in 0 until links.length()) {
                    val link = links.optJSONObject(lIdx) ?: continue
                    val lats = link.optJSONArray("lat") ?: continue
                    val lons = link.optJSONArray("lon") ?: continue
                    val n = minOf(lats.length(), lons.length())
                    if (n <= 0) continue

                    val rawStatus = link.optInt("status", 0)
                    val fineStatus = link.optInt("fineStatus", 0)
                    val effStatus = when {
                        rawStatus in 1..4 -> rawStatus
                        fineStatus in 1..4 -> fineStatus
                        else -> 1
                    }
                    val roadClass = when (effStatus) {
                        2 -> LiveMapFrameEncoder.ROAD_CLASS_ROUTE_SLOW
                        3, 4 -> LiveMapFrameEncoder.ROAD_CLASS_ROUTE_JAM
                        else -> LiveMapFrameEncoder.ROAD_CLASS_ROUTE_CLEAR
                    }

                    var lastLat = Double.NaN
                    var lastLon = Double.NaN
                    for (pIdx in 0 until n) {
                        val gLat = lats.optDouble(pIdx, Double.NaN)
                        val gLon = lons.optDouble(pIdx, Double.NaN)
                        if (!gLat.isFinite() || !gLon.isFinite() || (gLat == 0.0 && gLon == 0.0)) continue
                        val wgs = GeoMath.gcj02ToWgs84(gLat, gLon)
                        if (pIdx == 0 && !prevEndLat.isNaN() && !prevEndLon.isNaN()) {
                            val dLat = kotlin.math.abs(wgs.lat - prevEndLat)
                            val dLon = kotlin.math.abs(wgs.lon - prevEndLon)
                            // Bridge tiny link-boundary gaps (> ~1m, < ~90m) for seamless rendering
                            if ((dLat > 1e-5 || dLon > 1e-5) && dLat < 0.0008 && dLon < 0.0008) {
                                out += RoadSegment(prevEndLat, prevEndLon, wgs.lat, wgs.lon, roadClass, effStatus)
                            }
                        }
                        if (!lastLat.isNaN() && !lastLon.isNaN()) {
                            if (wgs.lat != lastLat || wgs.lon != lastLon) {
                                out += RoadSegment(lastLat, lastLon, wgs.lat, wgs.lon, roadClass, effStatus)
                            }
                        }
                        lastLat = wgs.lat
                        lastLon = wgs.lon
                    }
                    if (!lastLat.isNaN() && !lastLon.isNaN()) {
                        prevEndLat = lastLat
                        prevEndLon = lastLon
                    }
                }
            }
            return pathId to out
        }

        fun extractType2DeclaredLengthMeters(obj: JSONObject, pathId: Long): Long {
            val info = obj.optJSONObject("info") ?: return -1L
            var routeObj: JSONObject? = if (pathId != 0L) info.optJSONObject(pathId.toString()) else null
            if (routeObj == null) {
                val keys = info.keys()
                while (keys.hasNext()) {
                    val cand = info.optJSONObject(keys.next())
                    if (cand != null) { routeObj = cand; break }
                }
            }
            if (routeObj == null) return -1L
            val candidates = longArrayOf(
                routeObj.optLong("length", -1L),
                routeObj.optLong("routeLength", -1L),
                routeObj.optLong("totalLength", -1L)
            )
            return candidates.firstOrNull { it > 0L } ?: -1L
        }

        fun computeRouteLengthMeters(segs: List<RoadSegment>): Long {
            if (segs.isEmpty()) return 0L
            var total = 0.0
            for (s in segs) {
                total += GeoMath.haversineMeters(s.lat1, s.lon1, s.lat2, s.lon2)
            }
            return kotlin.math.round(total).toLong()
        }

        /**
         * Snaps the vehicle to the active AMap route polyline (disambiguating U-turns/overpasses via
         * heading alignment and AMap remainMeters), trims away every segment already driven behind
         * the vehicle, and builds a 24-slot distance-weighted AMap congestion bar (`tbar`) covering
         * the remaining route from the vehicle to the destination.
         */
        fun analyzeRouteProgress(
            routeSegments: List<RoadSegment>,
            latWgs84: Double,
            lonWgs84: Double,
            headingDeg: Double,
            remainMeters: Long,
            knownTotalMeters: Long = -1L,
            tbarSlots: Int = 24
        ): RouteProgressResult {
            if (routeSegments.isEmpty()) {
                val totalFallback = maxOf(knownTotalMeters, remainMeters)
                return RouteProgressResult(emptyList(), if (totalFallback > 0L) totalFallback else -1L, "", false)
            }

            val n = routeSegments.size
            val segLens = DoubleArray(n)
            val cumBefore = DoubleArray(n)
            var geomTotal = 0.0
            for (i in 0 until n) {
                val s = routeSegments[i]
                cumBefore[i] = geomTotal
                val len = GeoMath.haversineMeters(s.lat1, s.lon1, s.lat2, s.lon2)
                segLens[i] = len
                geomTotal += len
            }
            val effectiveTotal = maxOf(
                knownTotalMeters,
                kotlin.math.round(geomTotal).toLong(),
                remainMeters
            )

            // Snap vehicle to best matching segment on the route polyline
            var bestIdx = -1
            var bestT = 0.0
            var bestCrossM = Double.POSITIVE_INFINITY
            var bestScore = Double.POSITIVE_INFINITY

            if (latWgs84.isFinite() && lonWgs84.isFinite()) {
                val mPerLat = 111_320.0
                val mPerLon = 111_320.0 * kotlin.math.cos(Math.toRadians(latWgs84))
                val hasHdg = headingDeg.isFinite()
                val hasRem = remainMeters >= 0L && geomTotal > 80.0

                for (i in 0 until n) {
                    val s = routeSegments[i]
                    val ax = (s.lon1 - lonWgs84) * mPerLon
                    val ay = (s.lat1 - latWgs84) * mPerLat
                    val bx = (s.lon2 - lonWgs84) * mPerLon
                    val by = (s.lat2 - latWgs84) * mPerLat
                    // Quick bounding reject (> 140m from both endpoints)
                    if (kotlin.math.min(kotlin.math.abs(ax), kotlin.math.abs(bx)) > 140.0 &&
                        (ax * bx > 0.0)
                    ) continue
                    if (kotlin.math.min(kotlin.math.abs(ay), kotlin.math.abs(by)) > 140.0 &&
                        (ay * by > 0.0)
                    ) continue

                    val dx = bx - ax
                    val dy = by - ay
                    val len2 = dx * dx + dy * dy
                    val t = if (len2 < 1e-4) 0.0 else (-(ax * dx + ay * dy) / len2).coerceIn(0.0, 1.0)
                    val px = ax + t * dx
                    val py = ay + t * dy
                    val crossM = kotlin.math.hypot(px, py)
                    if (crossM > 120.0) continue

                    var hdgPenalty = 0.0
                    if (hasHdg && len2 >= 1.0) {
                        val segBearing = ((Math.toDegrees(kotlin.math.atan2(dx, dy)) % 360.0) + 360.0) % 360.0
                        val diff = GeoMath.headingDeltaDeg(headingDeg, segBearing)
                        hdgPenalty = when {
                            diff <= 55.0 -> 0.0
                            diff <= 105.0 -> (diff - 55.0) * 0.7
                            else -> 35.0 + (diff - 105.0) * 0.55
                        }
                    }

                    var remPenalty = 0.0
                    if (hasRem) {
                        val segRemM = (geomTotal - (cumBefore[i] + t * segLens[i])).coerceAtLeast(0.0)
                        val remErr = kotlin.math.abs(segRemM - remainMeters.toDouble())
                        remPenalty = 0.04 * kotlin.math.min(remErr, 4000.0)
                    }

                    val score = crossM + hdgPenalty + remPenalty
                    if (score < bestScore) {
                        bestScore = score
                        bestCrossM = crossM
                        bestIdx = i
                        bestT = t
                    }
                }
            }

            val snapped = bestIdx >= 0 && bestCrossM <= 90.0
            val remaining = ArrayList<RoadSegment>(n)
            val remLens = ArrayList<Double>(n)

            if (snapped) {
                val cur = routeSegments[bestIdx]
                if (bestT < 0.98) {
                    val pLat = cur.lat1 + bestT * (cur.lat2 - cur.lat1)
                    val pLon = cur.lon1 + bestT * (cur.lon2 - cur.lon1)
                    val partLen = segLens[bestIdx] * (1.0 - bestT)
                    if (partLen >= 0.5) {
                        remaining += RoadSegment(pLat, pLon, cur.lat2, cur.lon2, cur.roadClass, cur.flags)
                        remLens += partLen
                    }
                }
                for (i in (bestIdx + 1) until n) {
                    remaining += routeSegments[i]
                    remLens += segLens[i]
                }
            } else {
                // Off-route (>90m): keep full route visible until AMap reroutes so user never loses guidance
                for (i in 0 until n) {
                    remaining += routeSegments[i]
                    remLens += segLens[i]
                }
            }

            val tbar = buildTrafficBar(remaining, remLens, tbarSlots)
            return RouteProgressResult(
                remainingSegments = remaining,
                totalMeters = if (effectiveTotal > 0L) effectiveTotal else -1L,
                tbar = tbar,
                snappedOnRoute = snapped
            )
        }

        private fun segmentTrafficCode(s: RoadSegment): Int {
            if (s.flags in 1..4) return s.flags
            return when (s.roadClass) {
                LiveMapFrameEncoder.ROAD_CLASS_ROUTE_SLOW -> 2
                LiveMapFrameEncoder.ROAD_CLASS_ROUTE_JAM -> 3
                else -> 1
            }
        }

        private fun buildTrafficBar(
            segs: List<RoadSegment>,
            lens: List<Double>,
            slots: Int
        ): String {
            if (segs.isEmpty() || slots <= 0) return ""
            var totalLen = 0.0
            for (l in lens) totalLen += l
            if (totalLen < 1.0) {
                val code = segmentTrafficCode(segs.first())
                return CharArray(slots) { ('0'.code + code).toChar() }.concatToString()
            }

            val bucketW = Array(slots) { DoubleArray(5) }
            val step = totalLen / slots.toDouble()
            var cursor = 0.0
            for (i in segs.indices) {
                val l = lens[i]
                if (l <= 0.0) continue
                val segStart = cursor
                val segEnd = cursor + l
                cursor = segEnd
                val code = segmentTrafficCode(segs[i]).coerceIn(1, 4)
                val b0 = kotlin.math.floor(segStart / step).toInt().coerceIn(0, slots - 1)
                val b1 = kotlin.math.floor((segEnd - 1e-6) / step).toInt().coerceIn(0, slots - 1)
                for (b in b0..b1) {
                    val ovStart = maxOf(segStart, b * step)
                    val ovEnd = minOf(segEnd, (b + 1) * step)
                    val ov = (ovEnd - ovStart).coerceAtLeast(0.0)
                    bucketW[b][code] += ov
                }
            }

            val chars = CharArray(slots)
            for (b in 0 until slots) {
                val w = bucketW[b]
                val sum = w[1] + w[2] + w[3] + w[4]
                val picked = when {
                    sum <= 0.0 -> 1
                    w[4] >= sum * 0.22 -> 4
                    (w[3] + w[4]) >= sum * 0.25 -> 3
                    (w[2] + w[3] + w[4]) >= sum * 0.30 -> 2
                    else -> 1
                }
                chars[b] = ('0'.code + picked).toChar()
            }
            return chars.concatToString()
        }

        /**
         * Extracts a valid posted speed limit (1..200 km/h) from an AMap JSON object, supporting
         * scalar numbers/strings and single-element arrays (e.g. `speed: [60]` in `cameraExtData`).
         */
        fun extractSpeedLimitKph(obj: JSONObject?, vararg keys: String): Int {
            if (obj == null) return -1
            for (k in keys) {
                if (!obj.has(k)) continue
                val v = obj.opt(k)
                when (v) {
                    is Number -> {
                        val n = v.toInt()
                        if (n in 1..200) return n
                    }
                    is String -> {
                        val n = v.trim().toIntOrNull() ?: -1
                        if (n in 1..200) return n
                    }
                    is JSONArray -> {
                        for (i in 0 until v.length()) {
                            val n = v.optInt(i, -1)
                            if (n in 1..200) return n
                        }
                    }
                }
            }
            return -1
        }

        fun isMeaningfulRoadName(name: String): Boolean {
            val t = name.trim()
            return t.isNotEmpty() && t != "-" && t != "无名道路" && t != "内部道路"
        }

        private fun normalizeRoadBase(name: String): String {
            var s = name.trim()
            for (suffix in arrayOf("辅路", "主路", "入口", "出口", "匝道")) {
                if (s.length > suffix.length && s.endsWith(suffix)) {
                    s = s.removeSuffix(suffix)
                }
            }
            return s
        }

        fun isSignificantRoadTransition(prevRoad: String, nextRoad: String): Boolean {
            if (!isMeaningfulRoadName(nextRoad)) return false
            if (!isMeaningfulRoadName(prevRoad)) {
                // Leaving an unnamed/internal road (e.g. "无名道路"/"内部道路") onto a real named road
                // MUST trigger a cmd=5 speed-limit refresh; only ignore empty initial prevRoad.
                return prevRoad.trim().isNotEmpty()
            }
            if (prevRoad.trim() == nextRoad.trim()) return false
            return normalizeRoadBase(prevRoad) != normalizeRoadBase(nextRoad)
        }

        /**
         * Extracts a posted speed limit (10..150 km/h, multiple of 5) from AMap `type=8` live TTS text,
         * e.g. `"一百米处,有不礼让行人和限速六十拍照,"` -> `60`, `"前方限速120"` -> `120`, `"限速一百二"` -> `120`.
         */
        fun extractSpeedLimitFromTtsText(text: String): Int {
            if (text.isBlank()) return -1
            if (text.contains("解除限速") || text.contains("限速解除")) return -1
            var searchIdx = 0
            while (true) {
                val idx = text.indexOf("限速", searchIdx)
                if (idx < 0) return -1
                searchIdx = idx + 2
                var p = idx + 2
                while (p < text.length && (text[p] == ' ' || text[p] == ':' || text[p] == '：' || text[p] == '为' || text[p] == '是')) {
                    p++
                }
                if (p >= text.length) return -1
                if (text[p] in '0'..'9') {
                    var end = p
                    while (end < text.length && text[end] in '0'..'9' && (end - p) < 4) end++
                    val n = text.substring(p, end).toIntOrNull() ?: -1
                    if (n in 10..150 && n % 5 == 0) return n
                    continue
                }
                val cnChars = "零〇一二两三四五六七八九十百"
                var end = p
                while (end < text.length && text[end] in cnChars && (end - p) < 6) end++
                if (end > p) {
                    val n = parseChineseSpeedNumber(text.substring(p, end))
                    if (n in 10..150 && n % 5 == 0) return n
                }
            }
        }

        private fun cnDigitValue(c: Char): Int = when (c) {
            '一' -> 1; '二', '两' -> 2; '三' -> 3; '四' -> 4
            '五' -> 5; '六' -> 6; '七' -> 7; '八' -> 8; '九' -> 9
            else -> -1
        }

        private fun parseChineseTens(s: String): Int {
            if (s.isEmpty()) return 0
            val tIdx = s.indexOf('十')
            if (tIdx < 0) {
                val d = if (s.length == 1) cnDigitValue(s[0]) else -1
                return if (d in 1..9) d else -1
            }
            val before = s.substring(0, tIdx)
            val after = s.substring(tIdx + 1)
            val tens = when {
                before.isEmpty() -> 1
                before.length == 1 -> cnDigitValue(before[0])
                else -> -1
            }
            if (tens !in 1..9) return -1
            val ones = when {
                after.isEmpty() -> 0
                after.length == 1 -> cnDigitValue(after[0])
                else -> -1
            }
            if (ones !in 0..9) return -1
            return tens * 10 + ones
        }

        private fun parseChineseSpeedNumber(raw: String): Int {
            if (raw.isEmpty()) return -1
            val bIdx = raw.indexOf('百')
            if (bIdx >= 0) {
                val before = raw.substring(0, bIdx)
                val after = raw.substring(bIdx + 1)
                val hundreds = when {
                    before.isEmpty() -> 1
                    before.length == 1 -> cnDigitValue(before[0])
                    else -> -1
                }
                if (hundreds !in 1..2) return -1
                if (after.isEmpty()) return hundreds * 100
                if (after[0] == '零' || after[0] == '〇') {
                    val rem = parseChineseTens(after.substring(1))
                    return if (rem in 1..99) hundreds * 100 + rem else -1
                }
                if (after.length == 1) {
                    val d = cnDigitValue(after[0])
                    return if (d in 1..9) hundreds * 100 + d * 10 else -1
                }
                val rem = parseChineseTens(after)
                return if (rem in 10..99) hundreds * 100 + rem else -1
            }
            if ('十' !in raw) return -1
            return parseChineseTens(raw)
        }

        fun parsePayloadForTest(
            prev: AmapNavSnapshot,
            plain: String,
            nowWall: Long,
            nowElap: Long
        ): AmapNavSnapshot = parsePayloadInternal(prev, plain, nowWall, nowElap)

        private fun parsePayloadInternal(
            prev: AmapNavSnapshot,
            plain: String,
            nowWall: Long,
            nowElap: Long
        ): AmapNavSnapshot {
            var cur = prev.copy(amapConnected = true, explicitEnd = false)
            var activeSnapSeen = false
            var activeStateSeen = false
            var activeKeepaliveSeen = false
            var arrivalSeen = false
            var explicitStopSeen = false

            val root = JSONObject(plain)
            val items = JSONArray(root.optString("datas", "[]"))
            for (i in 0 until items.length()) {
                val item = items.optJSONObject(i) ?: continue
                val typeId = item.optInt("type", -1)
                val data = item.opt("data")
                when (typeId) {
                    2 -> {
                        cur = parseType2Static(cur, data, nowWall)
                        activeKeepaliveSeen = true
                    }
                    4 -> {
                        cur = parseType4Static(cur, toJsonStatic(data), nowWall, nowElap)
                        activeSnapSeen = true
                    }
                    5 -> {
                        cur = parseType5Static(cur, toJsonStatic(data))
                        activeKeepaliveSeen = true
                    }
                    8 -> {
                        cur = parseType8Static(cur, toJsonStatic(data), nowElap)
                        activeKeepaliveSeen = true
                    }
                    12, 13 -> {
                        cur = parseType12Static(cur, toJsonStatic(data), nowWall, nowElap)
                        activeKeepaliveSeen = true
                    }
                    14 -> {
                        cur = parseLaneJsonStatic(cur, data?.toString())
                        activeKeepaliveSeen = true
                    }
                    16 -> {
                        cur = parseType16Static(cur, toJsonStatic(data), nowWall, nowElap)
                        activeKeepaliveSeen = true
                    }
                    21 -> {
                        cur = parseType21Static(cur, toJsonStatic(data), nowElap)
                        activeKeepaliveSeen = true
                    }
                    27 -> {
                        cur = parseType27Static(cur, toJsonStatic(data), nowElap)
                        activeKeepaliveSeen = true
                    }
                    200 -> {
                        val obj = toJsonStatic(data)
                        if (obj.optBoolean("isArrived", false)) {
                            arrivalSeen = true
                        } else {
                            val st = obj.optInt("naviState", -1)
                            if (st in 1..4) activeStateSeen = true
                            else if (st == 0) explicitStopSeen = true
                        }
                    }
                }
            }

            if (arrivalSeen && activeSnapSeen && !(cur.maneuverId == 15 && cur.remainMeters <= 0L && cur.remainSeconds <= 0L)) {
                arrivalSeen = false
            }
            if (!arrivalSeen && (activeSnapSeen || activeStateSeen || (prev.navActive && activeKeepaliveSeen && !explicitStopSeen))) {
                val activeBase = cur.copy(navActive = true)
                val (effLim, effLimDist, effSrc) = activeBase.effectiveSpeedLimitDetail(nowElap)
                cur = activeBase.copy(
                    navActive = true,
                    arrived = false,
                    explicitEnd = false,
                    arrivalEventMs = 0L,
                    speedLimitKph = effLim,
                    speedLimitDistM = effLimDist,
                    speedLimitSource = effSrc,
                    navUpdatedMs = nowWall,
                    navUpdatedElapMs = nowElap,
                    amapStatus = "高德导航中"
                )
            } else if (arrivalSeen) {
                cur = clearSpeedLimits(cur).copy(
                    navActive = false,
                    arrived = true,
                    explicitEnd = false,
                    arrivalEventMs = if (prev.arrived && prev.arrivalEventMs > 0L) prev.arrivalEventMs else nowWall,
                    amapStatus = "已到达目的地",
                    routePathId = 0L,
                    routeUpdatedMs = 0L,
                    routeTotalMeters = -1L,
                    routeSegmentsWgs84 = emptyList()
                )
            } else if (explicitStopSeen && !activeSnapSeen && cur.navActive) {
                cur = clearSpeedLimits(cur).copy(
                    navActive = false,
                    arrived = false,
                    explicitEnd = true,
                    amapStatus = "已连高德 · 导航已结束",
                    routePathId = 0L,
                    routeUpdatedMs = 0L,
                    routeTotalMeters = -1L,
                    routeSegmentsWgs84 = emptyList()
                )
            } else {
                val (effLim, effLimDist, effSrc) = cur.effectiveSpeedLimitDetail(nowElap)
                cur = cur.copy(speedLimitKph = effLim, speedLimitDistM = effLimDist, speedLimitSource = effSrc)
            }
            return cur
        }

        private fun clearSpeedLimits(s: AmapNavSnapshot): AmapNavSnapshot = s.copy(
            speedLimitKph = -1,
            speedLimitDistM = -1L,
            speedLimitSource = "",
            roadSpeedLimitKph = -1,
            roadSpeedLimitElapMs = 0L,
            roadLimitRefreshPending = false,
            facilitySpeedLimitKph = -1,
            facilitySpeedLimitDistM = -1L,
            facilitySpeedLimitElapMs = 0L,
            facilitySpeedLimitRoad = "",
            cameraSpeedLimitKph = -1,
            cameraSpeedLimitDistM = -1L,
            cameraSpeedLimitElapMs = 0L,
            cameraSpeedLimitRoad = ""
        )

        private fun parseType2Static(prev: AmapNavSnapshot, data: Any?, nowWall: Long): AmapNavSnapshot {
            if (prev.routeSegmentsWgs84.isNotEmpty() &&
                prev.routePathId != 0L &&
                nowWall - prev.routeUpdatedMs in 0L until ROUTE_REPARSE_INTERVAL_MS
            ) {
                val fastSame = when (data) {
                    is JSONObject -> data.optLong("highlightRoute", 0L) == prev.routePathId
                    is String -> data.take(120).contains("\"highlightRoute\":${prev.routePathId}")
                    else -> false
                }
                if (fastSame) return prev
            }
            val obj = toJsonStatic(data)
            val (pathId, segs) = parseType2RouteJson(obj)
            if (segs.isEmpty()) return prev
            val declaredLen = extractType2DeclaredLengthMeters(obj, pathId)
            val geomLen = computeRouteLengthMeters(segs)
            val sameRoute = (pathId != 0L && pathId == prev.routePathId)
            val prevTotal = if (sameRoute) prev.routeTotalMeters else -1L
            val routeTotalM = maxOf(declaredLen, geomLen, prevTotal, if (sameRoute) prev.remainMeters else -1L)
            return prev.copy(
                routePathId = pathId,
                routeUpdatedMs = nowWall,
                routeTotalMeters = if (routeTotalM > 0L) routeTotalM else prev.routeTotalMeters,
                routeSegmentsWgs84 = segs
            )
        }

        private fun parseType4Static(prev: AmapNavSnapshot, obj: JSONObject, nowWall: Long, nowElap: Long): AmapNavSnapshot {
            val inRoad = obj.optString("curRouteName").ifBlank { prev.road }
            val roadChanged = prev.road.isNotBlank() && inRoad.isNotBlank() && prev.road != inRoad
            val sigRoadChanged = isSignificantRoadTransition(prev.road, inRoad)
            val nextRoad = obj.optString("nextRouteName").ifBlank { "" }
            val remainDist = if (obj.has("routeRemainDist")) obj.optLong("routeRemainDist", -1L) else prev.remainMeters
            val remainTime = if (obj.has("routeRemainTime")) obj.optLong("routeRemainTime", -1L) else prev.remainSeconds
            val segDist = obj.optLong("segmentRemainDist", -1L)
            val tbtDist = obj.optLong("drivenTBTDist", -1L)
            val nextM = if (segDist > 0L) segDist else if (tbtDist > 0L) tbtDist else prev.nextMeters
            val speed = if (obj.has("speed")) obj.optDouble("speed", -1.0) else prev.speedKph
            val lights = if (obj.has("routeRemainLightCount")) obj.optLong("routeRemainLightCount", -1L) else prev.lightCount
            val rawAct = obj.optInt("curManeuverID", -1)
            val act = if (rawAct > 0) normalizeActionStatic(rawAct) else prev.maneuverId
            val laneObj = obj.optJSONObject("laneMatchResult")
            val laneCur = if (laneObj != null && laneObj.optInt("laneCnt", 0) > 0) laneObj.optInt("laneNum", -1) else -1
            val eta = if (remainTime >= 0L) {
                SimpleDateFormat("HH:mm", Locale.US).format(Date(nowWall + remainTime * 1000L))
            } else prev.eta
            val updatedTotalM = when {
                !prev.navActive && remainDist > 0L -> maxOf(prev.routeTotalMeters, remainDist)
                remainDist > 0L && (prev.routeTotalMeters <= 0L || remainDist > prev.routeTotalMeters) -> remainDist
                else -> prev.routeTotalMeters
            }
            val inlineLim = extractSpeedLimitKph(
                obj,
                "limitSpeed", "curSpeedLimit", "roadLimitSpeed", "curRoadSpeedLimit", "speedLimit", "maxSpeed"
            )
            val nextRoadLim = if (inlineLim in 1..200) inlineLim else prev.roadSpeedLimitKph
            val nextRoadLimElap = if (inlineLim in 1..200) nowElap else prev.roadSpeedLimitElapMs
            val nextRefreshPending = when {
                inlineLim in 1..200 -> false
                sigRoadChanged -> true
                else -> prev.roadLimitRefreshPending
            }

            val type16SpeedFresh = prev.speedKph >= 0.0 && prev.locationUpdatedElapMs > 0L &&
                (nowElap - prev.locationUpdatedElapMs) in 0L..2_500L
            val resolvedSpeed = when {
                type16SpeedFresh -> prev.speedKph
                speed >= 0.0 -> speed
                else -> prev.speedKph
            }

            return prev.copy(
                navActive = true,
                arrived = false,
                road = inRoad,
                nextRoad = nextRoad,
                maneuverId = act,
                actionLabel = if (act > 0) actionTextStatic(act) else prev.actionLabel,
                nextMeters = nextM,
                remainMeters = remainDist,
                routeTotalMeters = updatedTotalM,
                remainSeconds = remainTime,
                eta = eta,
                speedKph = resolvedSpeed,
                lightCount = lights,
                laneCur = laneCur,
                trafficLightSeconds = if (roadChanged) -1L else prev.trafficLightSeconds,
                trafficLightStatus = if (roadChanged) -1 else prev.trafficLightStatus,
                trafficLightUpdatedMs = if (roadChanged) 0L else prev.trafficLightUpdatedMs,
                trafficLightUpdatedElapMs = if (roadChanged) 0L else prev.trafficLightUpdatedElapMs,
                // Keep posted road limit across road-name transitions while refreshing via cmd=5
                roadSpeedLimitKph = nextRoadLim,
                roadSpeedLimitElapMs = nextRoadLimElap,
                roadLimitRefreshPending = nextRefreshPending,
                navUpdatedMs = nowWall,
                navUpdatedElapMs = nowElap
            )
        }

        private fun parseType5Static(prev: AmapNavSnapshot, obj: JSONObject): AmapNavSnapshot {
            val raw = obj.optInt("maneuverID", -1)
            if (raw <= 0) return prev
            val act = normalizeActionStatic(raw)
            return prev.copy(maneuverId = act, actionLabel = actionTextStatic(act))
        }

        private fun parseType8Static(prev: AmapNavSnapshot, obj: JSONObject, nowElap: Long): AmapNavSnapshot {
            val text = obj.optString("text", "")
            val ttsLim = extractSpeedLimitFromTtsText(text)
            if (ttsLim !in 10..150) return prev
            val isCamera = text.contains("拍照") || text.contains("测速") ||
                text.contains("电子眼") || text.contains("监控")
            return if (isCamera) {
                prev.copy(
                    cameraSpeedLimitKph = ttsLim,
                    cameraSpeedLimitDistM = -1L,
                    cameraSpeedLimitElapMs = nowElap,
                    cameraSpeedLimitRoad = prev.road
                )
            } else {
                prev.copy(
                    facilitySpeedLimitKph = ttsLim,
                    facilitySpeedLimitDistM = -1L,
                    facilitySpeedLimitElapMs = nowElap,
                    facilitySpeedLimitRoad = prev.road
                )
            }
        }

        private fun parseType12Static(prev: AmapNavSnapshot, obj: JSONObject, nowWall: Long, nowElap: Long): AmapNavSnapshot {
            val arrs = ArrayList<JSONArray>()
            obj.optJSONArray("commonInfos")?.let { infos ->
                for (i in 0 until infos.length()) {
                    infos.optJSONObject(i)?.optJSONArray("statusInfos")?.let { arrs.add(it) }
                }
            }
            obj.optJSONArray("statusInfos")?.let { arrs.add(it) }
            if (arrs.isEmpty()) return prev

            var bestSec = -1L
            var bestStatus = -1
            var sawZero = false
            for (a in arrs) {
                for (j in 0 until a.length()) {
                    val it = a.optJSONObject(j) ?: continue
                    val sec = it.optLong("remainTime", -1L)
                    val rawSt = it.optInt("status", -1)
                    val wireSt = when (rawSt) {
                        2, 3 -> 2
                        4, 5 -> 4
                        8 -> 8
                        else -> -1
                    }
                    if (sec in 1L..900L && wireSt > 0) {
                        bestSec = sec
                        bestStatus = wireSt
                        break
                    } else if (sec == 0L) {
                        sawZero = true
                    }
                }
                if (bestSec > 0L) break
            }
            return when {
                bestSec > 0L -> prev.copy(
                    trafficLightSeconds = bestSec,
                    trafficLightStatus = bestStatus,
                    trafficLightUpdatedMs = nowWall,
                    trafficLightUpdatedElapMs = nowElap
                )
                sawZero -> prev.copy(
                    trafficLightSeconds = -1L,
                    trafficLightStatus = -1,
                    trafficLightUpdatedMs = 0L,
                    trafficLightUpdatedElapMs = 0L
                )
                else -> prev
            }
        }

        private fun parseType16Static(prev: AmapNavSnapshot, obj: JSONObject, nowWall: Long, nowElap: Long): AmapNavSnapshot {
            var latW = prev.latWgs84
            var lonW = prev.lonWgs84
            var locMs = prev.locationUpdatedMs
            var locElap = prev.locationUpdatedElapMs
            val coords = obj.optJSONObject("coords")
            if (coords != null) {
                val gLat = coords.optDouble("lat", Double.NaN)
                val gLon = coords.optDouble("lon", Double.NaN)
                if (gLat.isFinite() && gLon.isFinite() && (gLat != 0.0 || gLon != 0.0)) {
                    val wgs = GeoMath.gcj02ToWgs84(gLat, gLon)
                    latW = wgs.lat
                    lonW = wgs.lon
                    locMs = nowWall
                    locElap = nowElap
                }
            }
            val hdg = obj.optDouble("heading", Double.NaN)
            val spd = if (obj.has("speed")) obj.optDouble("speed", -1.0) else -1.0
            val locLim = extractSpeedLimitKph(obj, "limitSpeed", "speedLimit", "maxSpeed", "curSpeedLimit")
            return prev.copy(
                latWgs84 = latW,
                lonWgs84 = lonW,
                headingDeg = if (hdg.isFinite()) hdg else prev.headingDeg,
                speedKph = if (spd >= 0.0) spd else prev.speedKph,
                roadSpeedLimitKph = if (locLim in 1..200) locLim else prev.roadSpeedLimitKph,
                roadSpeedLimitElapMs = if (locLim in 1..200) nowElap else prev.roadSpeedLimitElapMs,
                roadLimitRefreshPending = if (locLim in 1..200) false else prev.roadLimitRefreshPending,
                locationUpdatedMs = locMs,
                locationUpdatedElapMs = locElap
            )
        }

        private fun parseType27Static(prev: AmapNavSnapshot, obj: JSONObject, nowElap: Long): AmapNavSnapshot {
            val max = extractSpeedLimitKph(obj, "maxSpeed", "limitSpeed", "speedLimit", "curSpeedLimit", "roadLimitSpeed")
            if (max in 1..200) {
                return prev.copy(
                    roadSpeedLimitKph = max,
                    roadSpeedLimitElapMs = nowElap,
                    roadLimitRefreshPending = false
                )
            }
            val explicitZero = (obj.has("maxSpeed") && obj.optInt("maxSpeed", -1) == 0) ||
                (obj.has("limitSpeed") && obj.optInt("limitSpeed", -1) == 0)
            if (explicitZero) {
                val roadAge = if (prev.roadSpeedLimitElapMs > 0L) (nowElap - prev.roadSpeedLimitElapMs) else Long.MAX_VALUE
                if (prev.roadLimitRefreshPending || roadAge >= AmapNavSnapshot.ROAD_LIMIT_ZERO_GRACE_MS) {
                    return prev.copy(
                        roadSpeedLimitKph = -1,
                        roadSpeedLimitElapMs = 0L,
                        roadLimitRefreshPending = false
                    )
                }
            }
            return prev
        }

        private fun parseType21Static(prev: AmapNavSnapshot, obj: JSONObject, nowElap: Long): AmapNavSnapshot {
            val rep = obj.optJSONObject("reportNaviData") ?: obj
            var cur = prev
            val topLim = extractSpeedLimitKph(rep, "maxSpeed", "limitSpeed", "speedLimit", "curSpeedLimit")
            if (topLim in 1..200) {
                cur = cur.copy(
                    roadSpeedLimitKph = topLim,
                    roadSpeedLimitElapMs = nowElap,
                    roadLimitRefreshPending = false
                )
            }
            val infoStr = rep.optString("navi_structured_info", "")
            if (infoStr.isEmpty()) return cur
            try {
                val arr = JSONArray(infoStr)
                for (i in 0 until arr.length()) {
                    val entry = arr.optJSONObject(i) ?: continue
                    // Real AMap type=21 entries use actionKey/actionValue; keep key/value fallback for safety.
                    val key = entry.optString("actionKey").ifBlank { entry.optString("key") }.trim()
                    val rawVal: Any? = if (entry.has("actionValue")) entry.opt("actionValue") else entry.opt("value")
                    if (key.isEmpty() || rawVal == null || rawVal == JSONObject.NULL) continue
                    when {
                        key == "next_lane" -> cur = parseLaneJsonStatic(cur, rawVal.toString())
                        key == "speed_limit" || key.contains("speed_limit") || key == "road_speed_limit" -> {
                            val slArr = toJsonArrayStatic(rawVal)
                            val slObj = if (slArr == null) toJsonStatic(rawVal) else JSONObject()
                            val fa = slArr
                                ?: slObj.optJSONArray("roadFacility")
                                ?: slObj.optJSONArray("facility")
                                ?: slObj.optJSONArray("speedLimits")
                            var bestLim = -1
                            var bestDist = Long.MAX_VALUE
                            if (fa != null) {
                                for (j in 0 until fa.length()) {
                                    val f = fa.optJSONObject(j) ?: continue
                                    val lim = extractSpeedLimitKph(f, "maxSpeed", "limitSpeed", "speedLimit", "curSpeedLimit", "speed")
                                    if (lim !in 1..200) continue
                                    val rawD = f.optLong("distance", -1L)
                                    val cmpD = if (rawD >= 0L) rawD else Long.MAX_VALUE - 1L
                                    if (cmpD < bestDist) {
                                        bestDist = cmpD
                                        bestLim = lim
                                    }
                                }
                            } else {
                                bestLim = extractSpeedLimitKph(slObj, "maxSpeed", "limitSpeed", "speedLimit", "curSpeedLimit", "speed")
                                val rawD = slObj.optLong("distance", -1L)
                                bestDist = if (rawD >= 0L) rawD else Long.MAX_VALUE
                            }
                            if (bestLim in 1..200) {
                                cur = cur.copy(
                                    facilitySpeedLimitKph = bestLim,
                                    facilitySpeedLimitDistM = if (bestDist >= Long.MAX_VALUE - 1L) -1L else bestDist,
                                    facilitySpeedLimitElapMs = nowElap,
                                    facilitySpeedLimitRoad = cur.road
                                )
                            }
                        }
                        key == "camera" -> {
                            val ca = toJsonArrayStatic(rawVal)
                                ?: toJsonStatic(rawVal).optJSONArray("cameraExtData")
                                ?: toJsonStatic(rawVal).optJSONArray("cameras")
                            if (ca != null && ca.length() > 0) {
                                var nearest = Long.MAX_VALUE
                                var bestCamLim = -1
                                var bestCamLimDist = Long.MAX_VALUE
                                for (j in 0 until ca.length()) {
                                    val c = ca.optJSONObject(j) ?: continue
                                    val rawD = c.optLong("distance", -1L)
                                    if (rawD in 0L until nearest) nearest = rawD
                                    var lim = extractSpeedLimitKph(c, "cameraSpeed", "speed", "maxSpeed", "limitSpeed", "speedLimit")
                                    if (lim !in 1..200) {
                                        val subs = c.optJSONArray("subCameraExt")
                                        if (subs != null) {
                                            for (k in 0 until subs.length()) {
                                                val subLim = extractSpeedLimitKph(
                                                    subs.optJSONObject(k),
                                                    "speed", "cameraSpeed", "maxSpeed", "limitSpeed", "speedLimit"
                                                )
                                                if (subLim in 1..200 && (lim !in 1..200 || subLim < lim)) {
                                                    lim = subLim
                                                }
                                            }
                                        }
                                    }
                                    if (lim in 1..200 && (rawD < 0L || rawD <= 2500L)) {
                                        val cmpD = if (rawD >= 0L) rawD else 2499L
                                        if (cmpD < bestCamLimDist) {
                                            bestCamLimDist = cmpD
                                            bestCamLim = lim
                                        }
                                    }
                                }
                                cur = cur.copy(
                                    cameraCount = ca.length(),
                                    cameraDistM = if (nearest == Long.MAX_VALUE) -1L else nearest,
                                    cameraSpeedLimitKph = if (bestCamLim in 1..200) bestCamLim else cur.cameraSpeedLimitKph,
                                    cameraSpeedLimitDistM = if (bestCamLim in 1..200) {
                                        if (bestCamLimDist >= 2499L && nearest == Long.MAX_VALUE) -1L else bestCamLimDist
                                    } else cur.cameraSpeedLimitDistM,
                                    cameraSpeedLimitElapMs = if (bestCamLim in 1..200) nowElap else cur.cameraSpeedLimitElapMs,
                                    cameraSpeedLimitRoad = if (bestCamLim in 1..200) cur.road else cur.cameraSpeedLimitRoad
                                )
                            } else {
                                cur = cur.copy(cameraCount = -1, cameraDistM = -1L)
                            }
                        }
                    }
                }
            } catch (_: Exception) {}
            return cur
        }

        private fun parseLaneJsonStatic(prev: AmapNavSnapshot, laneJson: String?): AmapNavSnapshot {
            if (laneJson.isNullOrBlank()) return prev.copy(laneArrows = IntArray(0), laneOpt = IntArray(0), laneRecDir = IntArray(0))
            return try {
                val obj = JSONObject(laneJson)
                val front = obj.optJSONArray("frontLane")
                val back = obj.optJSONArray("backLane")
                val optimal = obj.optJSONArray("optimalLane")
                var cnt = obj.optInt("laneCount", 0)
                if (cnt <= 0) cnt = maxOf(front?.length() ?: 0, back?.length() ?: 0, optimal?.length() ?: 0)
                if (cnt <= 0) return prev.copy(laneArrows = IntArray(0), laneOpt = IntArray(0), laneRecDir = IntArray(0))
                val use = cnt.coerceAtMost(MAX_LANES)
                val arrows = IntArray(use)
                val opt = IntArray(use)
                val recDir = IntArray(use)
                for (i in 0 until use) {
                    val f = front?.optInt(i, -1) ?: -1
                    val b = back?.optInt(i, -1) ?: -1
                    arrows[i] = when {
                        b in 0..23 -> b
                        f in 0..23 -> f
                        else -> -1
                    }
                    val rec = if (front != null) f else (optimal?.optInt(i, -1) ?: -1)
                    opt[i] = if (rec in 0..23) 1 else 0
                    recDir[i] = when (rec) {
                        0, 13 -> 1; 1, 5, 11, 14 -> 2; 2, 9, 16 -> 3
                        3, 8, 12 -> 4; 4, 10 -> 5; 6, 17, 18, 20 -> 6; 7, 19 -> 7
                        else -> 0
                    }
                }
                prev.copy(laneArrows = arrows, laneOpt = opt, laneRecDir = recDir)
            } catch (_: Exception) {
                prev
            }
        }

        private fun toJsonStatic(v: Any?): JSONObject = when (v) {
            is JSONObject -> v
            is String -> try { JSONObject(v) } catch (_: Exception) { JSONObject() }
            else -> JSONObject()
        }

        private fun toJsonArrayStatic(v: Any?): JSONArray? = when (v) {
            is JSONArray -> v
            is String -> {
                val t = v.trim()
                if (t.startsWith("[")) try { JSONArray(t) } catch (_: Exception) { null } else null
            }
            else -> null
        }

        private fun normalizeActionStatic(code: Int): Int = when (code) {
            65 -> 4
            66 -> 5
            else -> code
        }

        private fun actionTextStatic(code: Int): String = when (code) {
            2 -> "左转"; 3 -> "右转"; 4 -> "左前方"; 5 -> "右前方"
            6 -> "左后方"; 7 -> "右后方"; 8 -> "左转掉头"; 9 -> "直行"
            10 -> "途经点"; 11 -> "进入环岛"; 12 -> "驶出环岛"
            13 -> "服务区"; 14 -> "收费站"; 15 -> "到达目的地"
            16 -> "进入隧道"; 19 -> "右转掉头"; 20 -> "顺行"
            else -> "前方"
        }
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val ioExec = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "RoundAmapAidl").apply { isDaemon = true }
    }

    @Volatile private var started = false
    @Volatile private var bound = false
    @Volatile private var binding = false
    @Volatile private var listenerRegistered = false
    @Volatile private var control: ILinkSdkControl? = null
    @Volatile private var authToken: String? = null
    @Volatile private var authObtainedElap = 0L
    @Volatile private var lastReauthElap = 0L
    @Volatile private var lastRebindElap = 0L
    @Volatile private var lastFrameElap = 0L
    @Volatile private var lastCmd5Elap = 0L
    @Volatile private var lastCmd7Elap = 0L
    @Volatile private var cmd7RetryCount = 0
    @Volatile private var consecutiveExecErrors = 0
    @Volatile private var consecutive1202Count = 0
    @Volatile private var navSilenceReRegTried = false
    @Volatile private var navSilenceRebindTried = false
    @Volatile private var roadLimitCmd5SentElap = 0L
    @Volatile private var initialStatusPending = false
    @Volatile private var navSessionCmd5Pending = false
    @Volatile private var firstNavLogged = false
    @Volatile private var trafficLightBound = false
    @Volatile private var immerseBound = false
    @Volatile private var broadcastRegistered = false
    private var pollFuture: ScheduledFuture<*>? = null

    private val diagLock = Any()
    private val diagLogs = ArrayDeque<String>(MAX_DIAG_LOGS + 2)
    private val seenTypes = HashSet<Int>()
    private val seenType21Keys = HashSet<String>()
    private var lastRawType27Str = ""
    private val diagTimeFmt = SimpleDateFormat("HH:mm:ss", Locale.US)

    @Volatile private var snapshot = AmapNavSnapshot()

    private fun recordDiag(msg: String) {
        val ts = synchronized(diagLock) { diagTimeFmt.format(Date()) }
        val entry = "$ts $msg"
        synchronized(diagLock) {
            if (diagLogs.size >= MAX_DIAG_LOGS) diagLogs.removeFirst()
            diagLogs.addLast(entry)
        }
    }

    fun recentDiagnosticLogs(): List<String> = synchronized(diagLock) { diagLogs.toList() }

    // Companion hooks mirroring PortableCast's keep-alive / background-cruise bindings
    private val trafficLightConn = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            Log.i(TAG, "TrafficLightNewService connected (bg cruise hook)")
        }
        override fun onServiceDisconnected(name: ComponentName?) {
            trafficLightBound = false
        }
        override fun onBindingDied(name: ComponentName?) {
            Log.w(TAG, "TrafficLightNewService binding died")
            try { context.unbindService(this) } catch (_: Exception) {}
            trafficLightBound = false
        }
        override fun onNullBinding(name: ComponentName?) {
            Log.i(TAG, "TrafficLightNewService null binding (ROM oppo_switch=0)")
        }
    }

    private val immerseNaviConn = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            Log.i(TAG, "AMapImmerseNaviService connected (process anchor)")
        }
        override fun onServiceDisconnected(name: ComponentName?) {
            immerseBound = false
        }
        override fun onBindingDied(name: ComponentName?) {
            Log.w(TAG, "AMapImmerseNaviService binding died")
            try { context.unbindService(this) } catch (_: Exception) {}
            immerseBound = false
        }
        override fun onNullBinding(name: ComponentName?) {
            Log.i(TAG, "AMapImmerseNaviService null binding")
        }
    }

    // Compatibility fallback for Auto/Car AMap standard broadcasts when AmapLinkService has no active nav
    private val stdBroadcastReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            if (intent?.action != ACTION_AMAP_STANDARD_BROADCAST) return
            val keyType = intent.getIntExtra("KEY_TYPE", -1)
            val nowWall = System.currentTimeMillis()
            val nowElap = SystemClock.elapsedRealtime()
            if (keyType == 10001) {
                val cur = snapshot
                if (cur.isNavFresh(nowWall, nowElap, bound)) return // Primary AmapLinkService already active
                val rawAct = intent.getIntExtra("ICON", -1)
                val segRemain = intent.getIntExtra("SEG_REMAIN_DIS", -1).toLong()
                val routeRemain = intent.getIntExtra("ROUTE_REMAIN_DIS", -1).toLong()
                val routeTime = intent.getIntExtra("ROUTE_REMAIN_TIME", -1).toLong()
                val curRoad = intent.getStringExtra("CUR_ROAD_NAME").orEmpty()
                val nextRoad = intent.getStringExtra("NEXT_ROAD_NAME").orEmpty()
                val spd = intent.getIntExtra("CUR_SPEED", -1).toDouble()
                val lim = intent.getIntExtra("LIMITED_SPEED", -1)
                if (rawAct > 0 || routeRemain > 0L) {
                    val act = if (rawAct > 0) normalizeActionStatic(rawAct) else cur.maneuverId
                    val eta = if (routeTime >= 0L) {
                        SimpleDateFormat("HH:mm", Locale.US).format(Date(nowWall + routeTime * 1000L))
                    } else cur.eta
                    val updated = cur.copy(
                        amapConnected = true,
                        amapStatus = "高德导航中 (广播)",
                        navActive = true,
                        arrived = false,
                        explicitEnd = false,
                        road = curRoad.ifBlank { cur.road },
                        nextRoad = nextRoad.ifBlank { cur.nextRoad },
                        maneuverId = act,
                        actionLabel = if (act > 0) actionTextStatic(act) else cur.actionLabel,
                        nextMeters = if (segRemain >= 0L) segRemain else cur.nextMeters,
                        remainMeters = if (routeRemain >= 0L) routeRemain else cur.remainMeters,
                        remainSeconds = if (routeTime >= 0L) routeTime else cur.remainSeconds,
                        eta = eta,
                        speedKph = if (spd >= 0.0) spd else cur.speedKph,
                        speedLimitKph = if (lim in 1..200) lim else cur.speedLimitKph,
                        roadSpeedLimitKph = if (lim in 1..200) lim else cur.roadSpeedLimitKph,
                        roadSpeedLimitElapMs = if (lim in 1..200) nowElap else cur.roadSpeedLimitElapMs,
                        navUpdatedMs = nowWall,
                        navUpdatedElapMs = nowElap
                    )
                    snapshot = updated
                    mainHandler.post { onUpdate(updated) }
                } else if (lim in 1..200) {
                    // Cruise-mode standard broadcast without active route guidance: update speed limit only.
                    val updated = cur.copy(
                        amapConnected = true,
                        road = curRoad.ifBlank { cur.road },
                        speedKph = if (spd >= 0.0) spd else cur.speedKph,
                        speedLimitKph = lim,
                        roadSpeedLimitKph = lim,
                        roadSpeedLimitElapMs = nowElap
                    )
                    snapshot = updated
                    mainHandler.post { onUpdate(updated) }
                }
            } else if (keyType == 10019) {
                val cur = snapshot
                val camSpd = intent.getIntExtra("CAMERA_SPEED", -1)
                val camDist = intent.getIntExtra("CAMERA_DIST", -1).toLong()
                if (camSpd in 1..200 || camDist in 1L..500L) {
                    val updated = cur.copy(
                        amapConnected = true,
                        cameraCount = if (camDist in 1L..500L) 1 else cur.cameraCount,
                        cameraDistM = if (camDist in 1L..500L) camDist else cur.cameraDistM,
                        cameraSpeedLimitKph = if (camSpd in 1..200) camSpd else cur.cameraSpeedLimitKph,
                        cameraSpeedLimitDistM = if (camSpd in 1..200) camDist else cur.cameraSpeedLimitDistM,
                        cameraSpeedLimitElapMs = if (camSpd in 1..200) nowElap else cur.cameraSpeedLimitElapMs
                    )
                    snapshot = updated
                    mainHandler.post { onUpdate(updated) }
                }
            }
        }
    }

    private val reconnectTask = object : Runnable {
        override fun run() {
            if (!started) return
            if (!bound && !binding) bindInternal()
            if (!trafficLightBound || !immerseBound) bindCompanionHooks()
            val nowWall = System.currentTimeMillis()
            val nowElap = SystemClock.elapsedRealtime()
            val cur = snapshot
            // Only expire stale nav after generous long-stop silence (120s bound / 30s unbound),
            // and NEVER fabricate explicitEnd=true (nav_end=1) on mere silence!
            if (cur.navActive && !cur.isNavFresh(nowWall, nowElap, bound)) {
                Log.i(TAG, "AMap nav silence timeout (bound=$bound), returning to standby without nav_end")
                recordDiag("导航静默120s超时，退回待机 (bound=$bound)")
                firstNavLogged = false
                cmd7RetryCount = 0
                navSilenceReRegTried = false
                navSilenceRebindTried = false
                roadLimitCmd5SentElap = 0L
                snapshot = clearSpeedLimits(cur).copy(
                    navActive = false,
                    explicitEnd = false,
                    amapStatus = if (bound) "已连高德 · 等待开始导航" else "等待高德导航",
                    trafficLightSeconds = -1L,
                    trafficLightStatus = -1,
                    trafficLightUpdatedMs = 0L,
                    trafficLightUpdatedElapMs = 0L,
                    routePathId = 0L,
                    routeUpdatedMs = 0L,
                    routeTotalMeters = -1L,
                    routeSegmentsWgs84 = emptyList()
                )
                onUpdate(snapshot)
            }
            mainHandler.postDelayed(this, 4000L)
        }
    }

    private val bindTimeoutTask = Runnable {
        if (binding && !bound) {
            try { context.unbindService(this) } catch (_: Exception) {}
            binding = false
            snapshot = snapshot.copy(amapConnected = false, amapStatus = "等待高德地图启动")
            onUpdate(snapshot)
        }
    }

    private val callback = object : ILinkSdkCallback.Stub() {
        override fun onAmapCallback(data: String?) {
            if (!data.isNullOrEmpty()) handleRawData(data)
        }

        override fun onAmapCallbackWithFd(metadata: String?, fd: ParcelFileDescriptor?) {
            if (fd == null) return
            // Drain and close pipe FD immediately before JSON decrypt/parse so AMap's SharedMemoryPipeWriter never blocks
            val raw: String? = try {
                FileInputStream(fd.fileDescriptor).use { input ->
                    input.readBytes().toString(StandardCharsets.UTF_8)
                }
            } catch (e: Exception) {
                Log.w(TAG, "fd read error: ${e.message}")
                null
            } finally {
                try { fd.close() } catch (_: Exception) {}
            }
            if (!raw.isNullOrEmpty()) {
                handleRawData(raw)
            }
        }
    }

    fun start() {
        if (started) return
        started = true
        registerStandardBroadcast()
        bindInternal()
        bindCompanionHooks()
        mainHandler.removeCallbacks(reconnectTask)
        mainHandler.postDelayed(reconnectTask, 4000L)
    }

    fun reconnectNow(forceRebind: Boolean = false) {
        if (!started) {
            start()
            return
        }
        bindCompanionHooks()
        if (forceRebind) {
            recordDiag("手动彻底重连高德服务")
            rebindFromScratch("manual_reconnect", minIntervalMs = 2_000L)
            return
        }
        if (!bound) {
            if (!binding) bindInternal()
            return
        }
        // Soft check: never leak DeathRecipient when already bound & registered cleanly
        ioExec.execute {
            val ctrl = control ?: return@execute
            val pingOk = try { ctrl.ping() } catch (e: DeadObjectException) {
                handleRemoteDeath("soft_ping_dead", unbind = true)
                return@execute
            } catch (_: Exception) {
                false
            }
            if (!pingOk || !listenerRegistered || authToken == null) {
                recordDiag("软检查触发重认证注册 (ping=$pingOk reg=$listenerRegistered)")
                authenticateAndRegister(forceReRegister = true)
            } else {
                val now = SystemClock.elapsedRealtime()
                if (lastFrameElap <= 0L || (now - lastFrameElap) >= AmapPollPolicy.CALLBACK_SILENCE_PROBE_MS) {
                    initialStatusPending = true
                }
            }
        }
    }

    fun probeStatusIfBound() {
        if (!started || !bound) return
        initialStatusPending = true
    }

    fun stop() {
        started = false
        mainHandler.removeCallbacks(reconnectTask)
        mainHandler.removeCallbacks(bindTimeoutTask)
        pollFuture?.cancel(true)
        pollFuture = null
        try { control?.unregisterListener(callback) } catch (_: Exception) {}
        try { if (bound || binding) context.unbindService(this) } catch (_: Exception) {}
        try { if (trafficLightBound) context.unbindService(trafficLightConn) } catch (_: Exception) {}
        try { if (immerseBound) context.unbindService(immerseNaviConn) } catch (_: Exception) {}
        try { if (broadcastRegistered) context.unregisterReceiver(stdBroadcastReceiver) } catch (_: Exception) {}
        bound = false
        binding = false
        listenerRegistered = false
        trafficLightBound = false
        immerseBound = false
        broadcastRegistered = false
        control = null
        authToken = null
        ioExec.shutdownNow()
    }

    fun current(): AmapNavSnapshot = snapshot

    private fun registerStandardBroadcast() {
        if (broadcastRegistered) return
        try {
            val filter = IntentFilter(ACTION_AMAP_STANDARD_BROADCAST)
            if (Build.VERSION.SDK_INT >= 33) {
                context.registerReceiver(stdBroadcastReceiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                @Suppress("DEPRECATION")
                context.registerReceiver(stdBroadcastReceiver, filter)
            }
            broadcastRegistered = true
        } catch (e: Exception) {
            Log.w(TAG, "register std broadcast failed: ${e.message}")
        }
    }

    private fun bindCompanionHooks() {
        if (!trafficLightBound) {
            try {
                val tlIntent = Intent(AMAP_ACTION_TRAFFIC_LIGHT_NEW).apply {
                    setPackage(AMAP_PACKAGE)
                    component = ComponentName(AMAP_PACKAGE, AMAP_TRAFFIC_LIGHT_SERVICE)
                }
                trafficLightBound = context.bindService(tlIntent, trafficLightConn, Context.BIND_AUTO_CREATE)
            } catch (_: Exception) {
                trafficLightBound = false
            }
        }
        if (!immerseBound) {
            try {
                val imIntent = Intent(AMAP_ACTION_IMMERSE_NAVI).apply {
                    setPackage(AMAP_PACKAGE)
                    component = ComponentName(AMAP_PACKAGE, AMAP_IMMERSE_NAVI_SERVICE)
                }
                immerseBound = context.bindService(imIntent, immerseNaviConn, Context.BIND_AUTO_CREATE)
            } catch (_: Exception) {
                immerseBound = false
            }
        }
    }

    private fun bindInternal() {
        if (bound || binding) return
        val intent = Intent(AMAP_ACTION_NAV).apply {
            setPackage(AMAP_PACKAGE)
            component = ComponentName(AMAP_PACKAGE, AMAP_SERVICE)
            putExtra(EXTRA_API_KEY, "")
            putExtra(EXTRA_CLIENT_VERSION, "1.0.0")
            putExtra(EXTRA_AUTH_TS, System.currentTimeMillis().toString())
            putExtra(EXTRA_AUTH_SCODE, "")
            putExtra(EXTRA_AUTH_DOMAIN, "")
        }
        val ok = try {
            context.bindService(intent, this, BIND_FLAGS_HIGH_PRIORITY)
        } catch (_: Exception) {
            try {
                context.bindService(intent, this, Context.BIND_AUTO_CREATE)
            } catch (e: Exception) {
                Log.w(TAG, "bind AmapLinkService failed: ${e.message}")
                recordDiag("绑定高德服务失败: ${e.message}")
                false
            }
        }
        binding = ok
        if (ok) {
            recordDiag("发起绑定 AmapLinkService")
            mainHandler.removeCallbacks(bindTimeoutTask)
            mainHandler.postDelayed(bindTimeoutTask, 4000L)
        }
    }

    override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
        mainHandler.removeCallbacks(bindTimeoutTask)
        binding = false
        bound = true
        listenerRegistered = false
        consecutiveExecErrors = 0
        consecutive1202Count = 0
        control = ILinkSdkControl.Stub.asInterface(service)
        Log.i(TAG, "AmapLinkService connected")
        recordDiag("AmapLinkService 已连接")
        authenticateAndRegister(forceReRegister = true)
    }

    override fun onServiceDisconnected(name: ComponentName?) {
        Log.w(TAG, "AmapLinkService disconnected")
        recordDiag("AmapLinkService 断开")
        handleRemoteDeath("onServiceDisconnected", unbind = false)
    }

    override fun onBindingDied(name: ComponentName?) {
        // Android 8+: once onBindingDied fires (e.g. AMap crashed or was frozen), the client MUST
        // unbindService() and bindService() again or onServiceConnected will NEVER fire again.
        Log.w(TAG, "AmapLinkService binding died -> unbind & rebind")
        recordDiag("AmapLinkService 绑定失效 -> 重绑")
        handleRemoteDeath("onBindingDied", unbind = true)
    }

    override fun onNullBinding(name: ComponentName?) {
        Log.w(TAG, "AmapLinkService null binding -> unbind & retry")
        recordDiag("AmapLinkService 空绑定 -> 重试")
        handleRemoteDeath("onNullBinding", unbind = true)
    }

    private fun handleRemoteDeath(reason: String, unbind: Boolean) {
        val oldCtrl = control
        val wasReg = listenerRegistered
        if (unbind && wasReg && oldCtrl != null) {
            ioExec.execute {
                try { oldCtrl.unregisterListener(callback) } catch (_: Exception) {}
            }
        }
        mainHandler.post {
            mainHandler.removeCallbacks(bindTimeoutTask)
            pollFuture?.cancel(false)
            pollFuture = null
            if (unbind && (bound || binding)) {
                try { context.unbindService(this) } catch (_: Exception) {}
            }
            binding = false
            bound = false
            listenerRegistered = false
            control = null
            authToken = null
            authObtainedElap = 0L
            initialStatusPending = false
            navSessionCmd5Pending = false
            consecutiveExecErrors = 0
            consecutive1202Count = 0
            snapshot = snapshot.copy(
                amapConnected = false,
                amapStatus = if (snapshot.navActive) "高德重连中 ($reason)..." else "高德服务已断开"
            )
            onUpdate(snapshot)
            if (started) {
                mainHandler.postDelayed({ if (started && !bound && !binding) bindInternal() }, REBIND_BACKOFF_MS)
            }
        }
    }

    private fun rebindFromScratch(reason: String, minIntervalMs: Long = 10_000L) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastRebindElap < minIntervalMs) return
        lastRebindElap = now
        Log.w(TAG, "Rebinding AmapLinkService from scratch: $reason")
        recordDiag("彻底解绑重连: $reason")
        handleRemoteDeath(reason, unbind = true)
    }

    /**
     * Renews only the 60-minute auth token without calling registerListener() again,
     * preventing AMap's AmapLinkService.c() from leaking a new IBinder.DeathRecipient on every 45-min renewal.
     */
    private fun renewTokenOnly() {
        ioExec.execute {
            try {
                val ctrl = control ?: return@execute
                val pingOk = try { ctrl.ping() } catch (e: DeadObjectException) {
                    Log.w(TAG, "renewToken ping DeadObjectException -> rebind")
                    handleRemoteDeath("renew_dead", unbind = true)
                    return@execute
                } catch (_: Exception) {
                    false
                }
                if (!pingOk || !listenerRegistered) {
                    authenticateAndRegister(forceReRegister = true)
                    return@execute
                }
                val resp = try { ctrl.authenticate() } catch (e: DeadObjectException) {
                    Log.w(TAG, "renewToken DeadObjectException -> rebind")
                    handleRemoteDeath("auth_dead", unbind = true)
                    return@execute
                } catch (e: Exception) {
                    Log.w(TAG, "renewToken error: ${e.message}")
                    recordDiag("Token续期异常: ${e.message}")
                    null
                }
                val tok = parseToken(resp)
                if (tok != null) {
                    authToken = tok
                    authObtainedElap = SystemClock.elapsedRealtime()
                    Log.i(TAG, "AMap token renewed (no re-register)")
                    recordDiag("Token 续期成功（免重复注册）")
                } else {
                    Log.w(TAG, "renewToken failed resp=$resp -> full re-register")
                    recordDiag("Token 续期失败，转完整重注册")
                    authenticateAndRegister(forceReRegister = true)
                }
            } catch (e: Exception) {
                Log.w(TAG, "renewTokenOnly failed: ${e.message}")
            }
        }
    }

    private fun authenticateAndRegister(forceReRegister: Boolean = true) {
        ioExec.execute {
            try {
                val ctrl = control ?: return@execute
                val resp = try { ctrl.authenticate() } catch (e: DeadObjectException) {
                    Log.w(TAG, "authenticate DeadObjectException -> rebind")
                    handleRemoteDeath("auth_dead", unbind = true)
                    return@execute
                } catch (e: Exception) {
                    Log.w(TAG, "authenticate error: ${e.message}")
                    recordDiag("鉴权异常: ${e.message}")
                    null
                }
                Log.i(TAG, "authenticate => $resp")
                val tok = parseToken(resp)
                authToken = tok
                if (tok != null) {
                    authObtainedElap = SystemClock.elapsedRealtime()
                }
                val ok = if (!listenerRegistered || forceReRegister) {
                    // Always unregister before re-registering to keep RemoteCallbackList clean
                    if (listenerRegistered) {
                        try { ctrl.unregisterListener(callback) } catch (_: Exception) {}
                        listenerRegistered = false
                    }
                    try { ctrl.registerListener(callback) } catch (e: DeadObjectException) {
                        Log.w(TAG, "registerListener DeadObjectException -> rebind")
                        handleRemoteDeath("reg_dead", unbind = true)
                        return@execute
                    } catch (e: Exception) {
                        Log.w(TAG, "registerListener error: ${e.message}")
                        recordDiag("监听注册异常: ${e.message}")
                        false
                    }
                } else {
                    true
                }
                listenerRegistered = ok
                initialStatusPending = ok
                recordDiag(if (ok) "鉴权+监听就绪" else "监听注册失败")
                snapshot = snapshot.copy(
                    amapConnected = ok,
                    amapStatus = when {
                        !ok -> "高德监听失败"
                        snapshot.navActive -> "高德导航中"
                        else -> "已连高德 · 等待开始导航"
                    }
                )
                mainHandler.post { onUpdate(snapshot) }
                if (ok) startPollLoop()
            } catch (e: Exception) {
                Log.w(TAG, "auth/register failed: ${e.message}")
            }
        }
    }

    private fun startPollLoop() {
        pollFuture?.cancel(false)
        pollFuture = ioExec.scheduleWithFixedDelay({
            if (!started || !bound) return@scheduleWithFixedDelay
            val ctrl = control ?: return@scheduleWithFixedDelay
            val now = SystemClock.elapsedRealtime()
            try {
                // Verify callback registration in AMap's RemoteCallbackList
                if (!ctrl.ping()) {
                    if (now - lastReauthElap >= 5_000L) {
                        lastReauthElap = now
                        listenerRegistered = false
                        Log.w(TAG, "AmapLinkService ping()=false -> re-registering listener")
                        recordDiag("ping=false -> 重新注册监听")
                        authenticateAndRegister(forceReRegister = true)
                    }
                    return@scheduleWithFixedDelay
                }
                val cur = snapshot
                val nowWall = System.currentTimeMillis()
                // Clear roadLimitRefreshPending only after AMap had time (12s) to answer cmd=5 with type=27
                if (cur.roadLimitRefreshPending && roadLimitCmd5SentElap > 0L &&
                    (now - roadLimitCmd5SentElap) >= ROAD_LIMIT_REFRESH_TIMEOUT_MS
                ) {
                    snapshot = cur.copy(roadLimitRefreshPending = false)
                    roadLimitCmd5SentElap = 0L
                }
                // Mid-nav silence escalation: if active nav goes silent for 25s -> soft re-register; 55s -> hard rebind
                if (cur.navActive && lastFrameElap > 0L) {
                    val silenceMs = now - lastFrameElap
                    if (silenceMs >= NAV_SILENCE_HARD_REBIND_MS && !navSilenceRebindTried) {
                        navSilenceRebindTried = true
                        Log.w(TAG, "Active nav silent for ${silenceMs}ms -> hard rebind from scratch")
                        recordDiag("导航静默${silenceMs / 1000}s -> 彻底重绑")
                        rebindFromScratch("nav_silence_55s")
                        return@scheduleWithFixedDelay
                    } else if (silenceMs >= NAV_SILENCE_SOFT_REREG_MS && !navSilenceReRegTried) {
                        navSilenceReRegTried = true
                        Log.w(TAG, "Active nav silent for ${silenceMs}ms -> soft unregister+register")
                        recordDiag("导航静默${silenceMs / 1000}s -> 注销重注册")
                        authenticateAndRegister(forceReRegister = true)
                        return@scheduleWithFixedDelay
                    }
                }

                val snap = snapshot
                val effLimNow = snap.effectiveSpeedLimitDetail(now).first
                val action = AmapPollPolicy.decide(
                    nowElapMs = now,
                    authObtainedElapMs = authObtainedElap,
                    lastCallbackElapMs = lastFrameElap,
                    lastCmd5ElapMs = lastCmd5Elap,
                    lastCmd7ElapMs = lastCmd7Elap,
                    navActive = snap.navActive,
                    hasRouteSegments = snap.routeSegmentsWgs84.isNotEmpty(),
                    initialStatusPending = initialStatusPending,
                    navSessionCmd5Pending = navSessionCmd5Pending,
                    hasActiveTrafficLight = snap.isTrafficLightFresh(nowWall, now),
                    lastTrafficLightElapMs = snap.trafficLightUpdatedElapMs,
                    roadLimitCmd5Pending = snap.roadLimitRefreshPending && roadLimitCmd5SentElap == 0L,
                    cmd7RetryCount = cmd7RetryCount,
                    hasSpeedLimit = effLimNow in 1..200,
                    hasRoadSpeedLimit = snap.roadSpeedLimitKph in 1..200
                )
                when (action) {
                    AmapPollAction.NONE -> return@scheduleWithFixedDelay
                    AmapPollAction.REAUTH -> {
                        if (now - lastReauthElap >= 5_000L) {
                            lastReauthElap = now
                            Log.i(TAG, "Proactively renewing AMap link token")
                            renewTokenOnly()
                        }
                        return@scheduleWithFixedDelay
                    }
                    AmapPollAction.CMD_STATUS_5 -> {
                        val wasRoadRefresh = snap.roadLimitRefreshPending && roadLimitCmd5SentElap == 0L
                        initialStatusPending = false
                        navSessionCmd5Pending = false
                        lastCmd5Elap = now
                        if (wasRoadRefresh) roadLimitCmd5SentElap = now
                        sendExecuteCmd(ctrl, 5, now)
                    }
                    AmapPollAction.CMD_ROUTE_7 -> {
                        lastCmd7Elap = now
                        cmd7RetryCount = (cmd7RetryCount + 1).coerceAtMost(4)
                        sendExecuteCmd(ctrl, 7, now)
                    }
                }
            } catch (e: DeadObjectException) {
                Log.w(TAG, "AmapLinkService DeadObjectException in watchdog -> rebinding")
                recordDiag("看门狗 DeadObject -> 重绑")
                handleRemoteDeath("poll_dead", unbind = true)
            } catch (e: RemoteException) {
                Log.w(TAG, "AmapLinkService RemoteException in watchdog: ${e.message}")
                recordDiag("看门狗 RemoteException -> 重绑")
                handleRemoteDeath("poll_remote_err", unbind = true)
            } catch (e: Exception) {
                Log.w(TAG, "AmapLinkService watchdog error: ${e.message}")
            }
        }, 250L, WATCHDOG_INTERVAL_MS, TimeUnit.MILLISECONDS)
    }

    private fun sendExecuteCmd(ctrl: ILinkSdkControl, cmd: Int, nowElap: Long) {
        val req = JSONObject()
            .put("cmd", cmd)
            .put("requestId", (System.currentTimeMillis() % 100000L).toInt())
            .put("data", JSONObject())
        authToken?.let { req.put("token", it) }
        val res = ctrl.execute(req.toString())
        if (res.isNullOrBlank()) {
            consecutiveExecErrors++
            Log.w(TAG, "AMap execute cmd=$cmd returned empty/null (#$consecutiveExecErrors)")
            recordDiag("execute cmd=$cmd 返回空 (#$consecutiveExecErrors)")
            if (consecutiveExecErrors >= 3) {
                consecutiveExecErrors = 0
                rebindFromScratch("exec_empty")
            }
            return
        }
        val errCode = parseErrorCode(res)
        if (errCode == 0 && res.contains("\"success\"")) {
            consecutiveExecErrors = 0
            consecutive1202Count = 0
            return
        }
        when (errCode) {
            1200 -> {
                consecutive1202Count = 0
                if (nowElap - lastReauthElap >= 5_000L) {
                    lastReauthElap = nowElap
                    authToken = null
                    Log.w(TAG, "AMap execute cmd=$cmd errorCode=1200 -> renewing token")
                    recordDiag("cmd=$cmd errorCode=1200 -> 续期Token")
                    renewTokenOnly()
                }
            }
            1202 -> {
                consecutive1202Count++
                Log.w(TAG, "AMap execute cmd=$cmd errorCode=1202 (API Key verifying #$consecutive1202Count)")
                recordDiag("cmd=$cmd errorCode=1202 校验中(#$consecutive1202Count)")
                if (consecutive1202Count >= 3) {
                    consecutive1202Count = 0
                    rebindFromScratch("stuck_1202")
                }
            }
            1203 -> {
                consecutive1202Count = 0
                Log.w(TAG, "AMap execute cmd=$cmd errorCode=1203 (API Key auth expired) -> rebinding")
                recordDiag("cmd=$cmd errorCode=1203 -> 彻底重绑")
                rebindFromScratch("error_1203")
            }
            1206 -> {
                consecutive1202Count = 0
                Log.w(TAG, "AMap execute cmd=$cmd errorCode=1206 (auth queue full) -> rebinding")
                recordDiag("cmd=$cmd errorCode=1206 -> 彻底重绑")
                rebindFromScratch("error_1206")
            }
            else -> {
                consecutiveExecErrors++
                Log.w(TAG, "AMap execute cmd=$cmd unexpected err=$errCode resp=${res.take(120)}")
                recordDiag("cmd=$cmd 异常 err=$errCode (#$consecutiveExecErrors)")
                if (consecutiveExecErrors >= 3) {
                    consecutiveExecErrors = 0
                    rebindFromScratch("exec_err_$errCode")
                }
            }
        }
    }

    private fun logPayloadTelemetry(plain: String) {
        try {
            val root = JSONObject(plain)
            val items = JSONArray(root.optString("datas", "[]"))
            for (i in 0 until items.length()) {
                val item = items.optJSONObject(i) ?: continue
                val typeId = item.optInt("type", -1)
                val data = item.opt("data")
                val isNewType = synchronized(diagLock) { seenTypes.add(typeId) }
                if (isNewType) {
                    val sample = data?.toString()?.take(240) ?: "null"
                    Log.i(TAG, "AMap observed type=$typeId sample=$sample")
                }
                if (typeId == 27) {
                    val s27 = data?.toString()?.take(200) ?: ""
                    val changed = synchronized(diagLock) {
                        if (s27 != lastRawType27Str) { lastRawType27Str = s27; true } else false
                    }
                    if (changed) {
                        Log.i(TAG, "AMap raw type=27: $s27")
                    }
                } else if (typeId == 8) {
                    val txt = toJsonStatic(data).optString("text", "")
                    val lim = extractSpeedLimitFromTtsText(txt)
                    if (lim in 10..150) {
                        Log.i(TAG, "AMap type=8 TTS speedLimit=$lim text=${txt.take(80)}")
                    }
                } else if (typeId == 21) {
                    val rep = toJsonStatic(data).optJSONObject("reportNaviData")
                    val infoStr = rep?.optString("navi_structured_info", "") ?: ""
                    if (infoStr.isNotEmpty()) {
                        val arr = JSONArray(infoStr)
                        for (j in 0 until arr.length()) {
                            val entry = arr.optJSONObject(j) ?: continue
                            val k = entry.optString("actionKey").ifBlank { entry.optString("key") }.trim()
                            val vStr = (if (entry.has("actionValue")) entry.opt("actionValue") else entry.opt("value"))?.toString() ?: ""
                            val isNewKey = synchronized(diagLock) { seenType21Keys.add(k) }
                            if (isNewKey || k == "speed_limit" || k == "camera") {
                                Log.i(TAG, "AMap raw type=21 key=$k val=${vStr.take(220)}")
                            }
                        }
                    }
                } else if (typeId == 4 && isNewType) {
                    Log.i(TAG, "AMap raw type=4 keys=${toJsonStatic(data).names()}")
                }
            }
        } catch (_: Exception) {}
    }

    private fun handleRawData(raw: String) {
        try {
            var plain = raw
            val root = JSONObject(raw)
            if (root.optBoolean("encrypted", false)) {
                plain = decryptContent(root.optString("content", ""))
            }
            val nowWall = System.currentTimeMillis()
            val nowElap = SystemClock.elapsedRealtime()
            lastFrameElap = nowElap
            navSilenceReRegTried = false
            navSilenceRebindTried = false
            logPayloadTelemetry(plain)
            val prev = snapshot
            val updated = parsePayloadInternal(prev, plain, nowWall, nowElap)
            if (updated.routeSegmentsWgs84.isNotEmpty()) {
                cmd7RetryCount = 0
            }
            if (!updated.roadLimitRefreshPending) {
                roadLimitCmd5SentElap = 0L
            }
            if (updated.routePathId != prev.routePathId && updated.routeSegmentsWgs84.isNotEmpty()) {
                Log.i(TAG, "Route track loaded pathId=${updated.routePathId} segs=${updated.routeSegmentsWgs84.size} total=${updated.routeTotalMeters}m")
                recordDiag("路线轨迹已加载 ${updated.routeSegmentsWgs84.size}段 (${updated.routeTotalMeters}m)")
            }
            if (updated.navActive && !prev.navActive) {
                // Trigger one structuredNavigation (cmd=5) on each new nav session to arm lanes/cameras/lights
                navSessionCmd5Pending = true
                cmd7RetryCount = 0
            } else if (!updated.navActive) {
                navSessionCmd5Pending = false
                cmd7RetryCount = 0
                if (prev.navActive) {
                    recordDiag(if (updated.arrived) "高德导航到达目的地" else "高德导航已结束")
                }
            }
            if (updated.navActive && updated.speedLimitKph != prev.speedLimitKph) {
                Log.i(TAG, "AMap speedLimit -> ${updated.speedLimitKph} km/h (src=${updated.speedLimitSource} road=${updated.roadSpeedLimitKph} fac=${updated.facilitySpeedLimitKph} cam=${updated.cameraSpeedLimitKph} on ${updated.road})")
                recordDiag("限速=${if (updated.speedLimitKph > 0) "${updated.speedLimitKph}km/h(${updated.speedLimitSource})" else "无"} @${updated.road.ifBlank { "-" }}")
            }
            if (updated.navActive && !firstNavLogged) {
                firstNavLogged = true
                Log.i(TAG, "AMap nav active: act=${updated.maneuverId} next=${updated.nextMeters}m dist=${updated.remainMeters}m road=${updated.road} nextRoad=${updated.nextRoad} spd=${updated.speedKph} lim=${updated.speedLimitKph} routeSegs=${updated.routeSegmentsWgs84.size}")
                recordDiag("导航启动: ${updated.road.ifBlank { "-" }} -> ${updated.nextRoad.ifBlank { "-" }}")
            } else if (!updated.navActive) {
                firstNavLogged = false
            }
            snapshot = updated
            mainHandler.post { onUpdate(updated) }
        } catch (e: Exception) {
            Log.w(TAG, "handleRawData error: ${e.message}")
            recordDiag("数据解析异常: ${e.message}")
        }
    }

    private fun decryptContent(base64: String): String {
        val raw = Base64.decode(base64, Base64.DEFAULT)
        val buffer = ByteBuffer.wrap(raw).order(ByteOrder.BIG_ENDIAN)
        val idBytes = ByteArray(buffer.int); buffer.get(idBytes)
        val aad = String(idBytes, StandardCharsets.UTF_8)
        val keyBytes = ByteArray(buffer.int); buffer.get(keyBytes)
        val payload = ByteArray(buffer.remaining()); buffer.get(payload)
        val iv = Arrays.copyOfRange(payload, 0, 12)
        val cipherTextWithTag = Arrays.copyOfRange(payload, 12, payload.size)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(keyBytes, "AES"), GCMParameterSpec(128, iv))
        cipher.updateAAD(aad.toByteArray(StandardCharsets.UTF_8))
        return String(cipher.doFinal(cipherTextWithTag), StandardCharsets.UTF_8)
    }

    private fun parseToken(response: String?): String? {
        if (response.isNullOrEmpty()) return null
        return try {
            val root = JSONObject(response)
            if (root.optString("status") != "success") null
            else root.optJSONObject("data")?.optString("token")?.takeIf { it.isNotEmpty() }
        } catch (_: Exception) { null }
    }

    private fun parseErrorCode(response: String?): Int {
        if (response.isNullOrBlank()) return 0
        return try {
            JSONObject(response).optInt("errorCode", 0)
        } catch (_: Exception) {
            when {
                response.contains("1200") -> 1200
                response.contains("1203") -> 1203
                response.contains("1202") -> 1202
                else -> 0
            }
        }
    }
}
