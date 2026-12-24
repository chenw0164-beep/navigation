package com.roundmap.link175

import kotlin.math.abs

enum class PoseSource {
    AMAP_NAV,
    GPS_LIVE,
    GPS_HOLD,
    FALLBACK_NET,
    NONE
}

data class StabilizedPose(
    val lat: Double,
    val lon: Double,
    val accuracyM: Double,
    val speedKph: Double,
    val headingDeg: Double,
    val source: PoseSource
)

/**
 * Stabilizes position and heading for the 1.75" heading-up vector map so that:
 * 1. Indoor GPS pauses never teleport to a coarse cell/Wi-Fi NETWORK_PROVIDER fix (often 100-300m away).
 * 2. Stationary indoor GPS drift (<10-22m) keeps the map center anchored instead of creeping/re-ranking roads.
 * 3. Stopping at a red light holds the vehicle's driving heading instead of snapping to phone compass.
 * 4. Stationary magnetic compass jitter (<15 deg) never spins the map.
 * 5. Active AMap navigation holds AMap road-snapped coordinates & heading cleanly across brief callback gaps.
 */
class MapMotionStabilizer {

    companion object {
        const val GPS_LIVE_TTL_MS = 8_000L
        const val GPS_HOLD_TTL_MS = 90_000L
        const val GPS_LONG_HOLD_TTL_MS = 300_000L
        const val FALLBACK_TTL_MS = 600_000L
        const val AMAP_NAV_LOC_TTL_MS = 15_000L
        const val AMAP_NAV_HOLD_TTL_MS = 25_000L
        const val AMAP_SPEED_FRESH_TTL_MS = 8_000L
        const val AMAP_TAKEOFF_STALE_MS = 3_500L
        const val AMAP_STANDBY_LOC_TTL_MS = 6_000L
        const val DRIVING_HEADING_HOLD_MS = 300_000L
        const val DRIVING_SPEED_MPS = 2.2
        const val GPS_TAKEOFF_SPEED_MPS = 2.2
        const val MOVING_POS_SPEED_KPH = 3.5
        const val COMPASS_DEADBAND_DEG = 15.0
        const val COARSE_FALLBACK_ACC_M = 55.0

        fun normalizeDeg(deg: Double): Double = ((deg % 360.0) + 360.0) % 360.0

        fun shortestAngleDeltaDeg(fromDeg: Double, toDeg: Double): Double {
            var d = (toDeg - fromDeg) % 360.0
            if (d > 180.0) d -= 360.0
            if (d < -180.0) d += 360.0
            return d
        }

        fun blendAngleDeg(fromDeg: Double, toDeg: Double, alpha: Double): Double {
            val d = shortestAngleDeltaDeg(fromDeg, toDeg)
            return normalizeDeg(fromDeg + d * alpha.coerceIn(0.0, 1.0))
        }
    }

    private var hasStablePos = false
    private var stableLat = Double.NaN
    private var stableLon = Double.NaN
    private var lastSource = PoseSource.NONE

    private var hasStableHeading = false
    private var stableHeading = 0.0
    private var lastDrivingHeadingMs = -1L
    private var gpsFallbackActive = false
    private var gpsFallbackStartMs = -1L
    private var fallbackAmapLat = Double.NaN
    private var fallbackAmapLon = Double.NaN

    fun update(
        nowElapMs: Long,
        navActive: Boolean,
        amapLat: Double,
        amapLon: Double,
        amapHeadingDeg: Double,
        amapSpeedKph: Double,
        amapLocAgeMs: Long,
        gpsLat: Double,
        gpsLon: Double,
        gpsAccM: Double,
        gpsSpeedMps: Double,
        gpsBearingDeg: Double,
        gpsAgeMs: Long,
        fallbackLat: Double,
        fallbackLon: Double,
        fallbackAccM: Double,
        fallbackAgeMs: Long,
        hasCompass: Boolean,
        compassDeg: Double
    ): StabilizedPose {
        val amapValid = amapLat.isFinite() && amapLon.isFinite()
        val gpsValid = gpsLat.isFinite() && gpsLon.isFinite()
        val fallbackValid = fallbackLat.isFinite() && fallbackLon.isFinite()

        val amapNavLocOk = navActive && amapValid && amapLocAgeMs in 0L..AMAP_NAV_LOC_TTL_MS
        val gpsLiveOk = gpsValid && gpsAgeMs in 0L..GPS_LIVE_TTL_MS
        val gpsHoldOk = gpsValid && gpsAgeMs in 0L..GPS_HOLD_TTL_MS
        val gpsLongHoldOk = gpsValid && gpsAgeMs in 0L..GPS_LONG_HOLD_TTL_MS
        val amapStandbyLocOk = !navActive && amapValid && amapLocAgeMs in 0L..AMAP_STANDBY_LOC_TTL_MS
        val fallbackOk = fallbackValid && fallbackAgeMs in 0L..FALLBACK_TTL_MS
        val gpsTakeoffOk = gpsLiveOk &&
            gpsSpeedMps >= GPS_TAKEOFF_SPEED_MPS &&
            (!gpsAccM.isFinite() || gpsAccM <= 45.0)
        // After a long stop, if live phone GPS clearly accelerated while AMap is still stuck at 0 km/h
        // with a stale callback, promote live GPS with hysteresis so AMAP_NAV <-> GPS_LIVE never flip-flops!
        val amapStuckNow = gpsTakeoffOk &&
            amapLocAgeMs > AMAP_TAKEOFF_STALE_MS &&
            (amapSpeedKph < 1.5 || amapLocAgeMs > AMAP_SPEED_FRESH_TTL_MS)
        if (!navActive) {
            gpsFallbackActive = false
        } else if (amapStuckNow) {
            if (!gpsFallbackActive) {
                gpsFallbackActive = true
                gpsFallbackStartMs = nowElapMs
                fallbackAmapLat = amapLat
                fallbackAmapLon = amapLon
            }
        } else if (gpsFallbackActive) {
            val amapMoved = amapValid && fallbackAmapLat.isFinite() && fallbackAmapLon.isFinite() &&
                GeoMath.haversineMeters(fallbackAmapLat, fallbackAmapLon, amapLat, amapLon) >= 3.0
            val amapRecovered = amapValid && amapLocAgeMs in 0L..1_500L &&
                (amapSpeedKph >= 2.0 || amapMoved || !fallbackAmapLat.isFinite())
            val fallbackHeldEnough = gpsFallbackStartMs >= 0L && (nowElapMs - gpsFallbackStartMs) >= 3_500L
            if (amapRecovered && (fallbackHeldEnough || amapMoved)) {
                gpsFallbackActive = false
            }
        }
        val amapStuckAtStop = navActive && gpsLiveOk && (amapStuckNow || gpsFallbackActive)

        var rawLat = Double.NaN
        var rawLon = Double.NaN
        var rawAcc = Double.NaN
        val source: PoseSource

        when {
            amapNavLocOk && !amapStuckAtStop -> {
                rawLat = amapLat; rawLon = amapLon; rawAcc = 8.0
                source = PoseSource.AMAP_NAV
            }
            navActive && !gpsTakeoffOk && hasStablePos && lastSource == PoseSource.AMAP_NAV &&
                amapLocAgeMs in 0L..AMAP_NAV_HOLD_TTL_MS -> {
                rawLat = stableLat; rawLon = stableLon; rawAcc = 10.0
                source = PoseSource.AMAP_NAV
            }
            gpsLiveOk -> {
                rawLat = gpsLat; rawLon = gpsLon; rawAcc = gpsAccM
                source = PoseSource.GPS_LIVE
            }
            gpsHoldOk -> {
                rawLat = gpsLat; rawLon = gpsLon; rawAcc = gpsAccM
                source = PoseSource.GPS_HOLD
            }
            amapStandbyLocOk -> {
                rawLat = amapLat; rawLon = amapLon; rawAcc = 12.0
                source = PoseSource.AMAP_NAV
            }
            fallbackOk -> {
                // Never teleport back to coarse cell/Wi-Fi network location when we have a recent GPS lock
                if (gpsLongHoldOk && (!fallbackAccM.isFinite() || fallbackAccM > COARSE_FALLBACK_ACC_M)) {
                    rawLat = gpsLat; rawLon = gpsLon; rawAcc = gpsAccM
                    source = PoseSource.GPS_HOLD
                } else {
                    rawLat = fallbackLat; rawLon = fallbackLon; rawAcc = fallbackAccM
                    source = PoseSource.FALLBACK_NET
                }
            }
            gpsLongHoldOk -> {
                rawLat = gpsLat; rawLon = gpsLon; rawAcc = gpsAccM
                source = PoseSource.GPS_HOLD
            }
            else -> {
                source = PoseSource.NONE
            }
        }

        val amapSpeedFresh = navActive && amapSpeedKph >= 0.0 && amapLocAgeMs in 0L..AMAP_SPEED_FRESH_TTL_MS
        val speedKph = when {
            amapStuckAtStop -> gpsSpeedMps * 3.6
            amapSpeedFresh -> amapSpeedKph
            gpsLiveOk && gpsSpeedMps >= 0.0 -> gpsSpeedMps * 3.6
            navActive && amapSpeedKph >= 0.0 -> amapSpeedKph
            amapSpeedKph >= 0.0 -> amapSpeedKph
            else -> -1.0
        }

        // Stabilize map center against stationary indoor GPS drift
        if (source != PoseSource.NONE && rawLat.isFinite() && rawLon.isFinite()) {
            val directTrack = !hasStablePos ||
                source == PoseSource.AMAP_NAV ||
                gpsTakeoffOk ||
                (source == PoseSource.GPS_LIVE && speedKph >= MOVING_POS_SPEED_KPH) ||
                (lastSource == PoseSource.FALLBACK_NET && source == PoseSource.GPS_LIVE)
            if (directTrack) {
                stableLat = rawLat
                stableLon = rawLon
                hasStablePos = true
            } else {
                val moveM = GeoMath.haversineMeters(stableLat, stableLon, rawLat, rawLon)
                val effAcc = if (rawAcc.isFinite() && rawAcc > 0.0) rawAcc else 15.0
                val deadbandM = (effAcc * 0.80).coerceIn(10.0, 22.0)
                when {
                    moveM < deadbandM -> Unit // Anchor frozen while stationary
                    moveM < 35.0 -> {
                        stableLat += (rawLat - stableLat) * 0.55
                        stableLon += (rawLon - stableLon) * 0.55
                    }
                    else -> {
                        stableLat = rawLat
                        stableLon = rawLon
                    }
                }
            }
            lastSource = source
        }

        // Stabilize heading: AMap nav > moving GPS course > traffic-light driving hold > deadbanded compass
        val gpsMovingHeadingOk = gpsLiveOk &&
            gpsSpeedMps >= DRIVING_SPEED_MPS &&
            (!gpsAccM.isFinite() || gpsAccM <= 35.0) &&
            gpsBearingDeg.isFinite()
        val drivingHoldActive = hasStableHeading &&
            lastDrivingHeadingMs >= 0L &&
            (nowElapMs - lastDrivingHeadingMs) in 0L..DRIVING_HEADING_HOLD_MS

        val amapHeadingFresh = navActive &&
            amapHeadingDeg.isFinite() &&
            !amapStuckAtStop &&
            (amapLocAgeMs in 0L..AMAP_NAV_LOC_TTL_MS || !gpsMovingHeadingOk)

        when {
            amapHeadingFresh -> {
                stableHeading = normalizeDeg(amapHeadingDeg)
                hasStableHeading = true
                lastDrivingHeadingMs = nowElapMs
            }
            navActive && !gpsMovingHeadingOk && hasStableHeading -> {
                // Hold last AMap heading during stationary or brief nav update gap
            }
            gpsMovingHeadingOk -> {
                val target = normalizeDeg(gpsBearingDeg)
                if (!hasStableHeading) {
                    stableHeading = target
                    hasStableHeading = true
                } else {
                    val delta = abs(shortestAngleDeltaDeg(stableHeading, target))
                    val alpha = if (delta >= 25.0) 0.75 else 0.45
                    stableHeading = blendAngleDeg(stableHeading, target, alpha)
                }
                lastDrivingHeadingMs = nowElapMs
            }
            drivingHoldActive -> {
                // Keep driving road orientation when stopped at a traffic light
            }
            hasCompass && compassDeg.isFinite() -> {
                val target = normalizeDeg(compassDeg)
                if (!hasStableHeading) {
                    stableHeading = target
                    hasStableHeading = true
                } else {
                    val delta = abs(shortestAngleDeltaDeg(stableHeading, target))
                    if (delta >= COMPASS_DEADBAND_DEG) {
                        stableHeading = blendAngleDeg(stableHeading, target, 0.35)
                    }
                }
            }
            amapHeadingDeg.isFinite() -> {
                stableHeading = normalizeDeg(amapHeadingDeg)
                hasStableHeading = true
            }
        }

        return StabilizedPose(
            lat = if (hasStablePos && source != PoseSource.NONE) stableLat else Double.NaN,
            lon = if (hasStablePos && source != PoseSource.NONE) stableLon else Double.NaN,
            accuracyM = rawAcc,
            speedKph = speedKph,
            headingDeg = if (hasStableHeading) stableHeading else 0.0,
            source = source
        )
    }

    fun reset() {
        hasStablePos = false
        stableLat = Double.NaN
        stableLon = Double.NaN
        lastSource = PoseSource.NONE
        hasStableHeading = false
        stableHeading = 0.0
        lastDrivingHeadingMs = -1L
        gpsFallbackActive = false
        gpsFallbackStartMs = -1L
        fallbackAmapLat = Double.NaN
        fallbackAmapLon = Double.NaN
    }
}
