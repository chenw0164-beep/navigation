package com.example.myapplication

import kotlin.math.roundToInt

data class CruiseSpeedReading(val tenthsKph: Int, val remainingTtlMs: Long)

/** A real speed-bearing GPS sample with a bounded lease on the monotonic clock. */
class CruiseSpeedPolicy {
    companion object {
        const val MAX_AGE_MS = 3_000L
        const val MAX_ACCURACY_METERS = 50.0
        const val MAX_SPEED_ACCURACY_MPS = 3.0
        const val MAX_SPEED_MPS = 200.0 / 3.6
    }

    private var newestSampleElapsedMs = -1L
    private var acceptedAtElapsedMs = -1L
    private var speedTenthsKph = -1

    /**
     * Consumes newer samples only. A newer but unusable measurement immediately
     * clears the reading; rejected old/future packets cannot replace a newer fix.
     * Retrying the same Location never extends its original three-second lease.
     */
    @Synchronized
    fun accept(
        sampleTimeElapsedMs: Long,
        speedMps: Double?,
        accuracyMeters: Double?,
        speedAccuracyMps: Double?,
        isMock: Boolean,
        nowElapsedMs: Long
    ): Boolean {
        if (sampleTimeElapsedMs <= 0L || nowElapsedMs < 0L ||
            sampleTimeElapsedMs > nowElapsedMs || sampleTimeElapsedMs <= newestSampleElapsedMs
        ) return false
        newestSampleElapsedMs = sampleTimeElapsedMs
        speedTenthsKph = -1
        acceptedAtElapsedMs = -1L
        if (isMock || nowElapsedMs - sampleTimeElapsedMs >= MAX_AGE_MS ||
            speedMps == null || !speedMps.isFinite() || speedMps !in 0.0..MAX_SPEED_MPS ||
            accuracyMeters == null || !accuracyMeters.isFinite() ||
            accuracyMeters !in 0.0..MAX_ACCURACY_METERS ||
            (speedAccuracyMps != null && (!speedAccuracyMps.isFinite() ||
                speedAccuracyMps !in 0.0..MAX_SPEED_ACCURACY_MPS))
        ) return true
        speedTenthsKph = (speedMps * 36.0).roundToInt().coerceIn(0, 2000)
        acceptedAtElapsedMs = sampleTimeElapsedMs
        return true
    }

    @Synchronized
    fun current(nowElapsedMs: Long): CruiseSpeedReading? {
        if (acceptedAtElapsedMs < 0L || speedTenthsKph < 0 || nowElapsedMs < acceptedAtElapsedMs) return null
        val age = nowElapsedMs - acceptedAtElapsedMs
        if (age >= MAX_AGE_MS) return null
        return CruiseSpeedReading(speedTenthsKph, MAX_AGE_MS - age)
    }

    /** Explicit lifecycle/provider reset. No persisted or last-known fallback. */
    @Synchronized
    fun clear() {
        newestSampleElapsedMs = -1L
        acceptedAtElapsedMs = -1L
        speedTenthsKph = -1
    }
}
