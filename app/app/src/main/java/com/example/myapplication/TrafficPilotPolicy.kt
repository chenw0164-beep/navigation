package com.example.myapplication

/** Native SDK values, before conversion to the existing Navigation wire enum. */
data class TrafficPilotPhase(
    val direction: Int,
    val currentState: Int,
    val nextState: Int,
    val currentEndWallMs: Long,
    val nextEndWallMs: Long
)

data class TrafficPilotCross(
    val lonE7: Int,
    val latE7: Int,
    val distanceM: Int,
    val inAngle: Int,
    val phases: List<TrafficPilotPhase>,
    val speedLimitKph: Int = -1
)

data class TrafficPilotSnapshot(
    val version: Int,
    val sentElapsedMs: Long,
    val sentWallMs: Long,
    val sdkStatus: Int,
    val sourceLastReqMs: Long,
    val cross: TrafficPilotCross?
)

data class TrafficPilotReading(
    val seconds: Long,
    val wireStatus: Int,
    val direction: Int,
    val remainingTtlMs: Long,
    val distanceM: Int,
    val phaseState: Int,
    val label: String
)

data class TrafficPilotSpeedLimitReading(val limitKph: Int, val remainingTtlMs: Long)

/**
 * A bounded, monotonic-clock view of the vendor SDK result.
 *
 * Calling nativeGetLightInfo again does not mean the server returned new data.
 * lastReqTime is treated as an opaque positive source generation, not as an
 * assumed epoch/elapsed timestamp. Repeating that generation cannot extend its
 * five-second lease. Wall-clock phase ends are rebased once against the sender's
 * same-device elapsed clock; later device clock changes cannot extend a light.
 */
class TrafficPilotPolicy {
    companion object {
        const val SCHEMA_VERSION = 1
        const val MAX_AGE_MS = 5_000L
        const val MAX_TRANSIT_MS = 2_000L
        const val MAX_SECONDS = 900L
        private const val MAX_PHASE_DELTA_MS = MAX_SECONDS * 1_000L
        private const val MAX_NEXT_DELTA_MS = MAX_PHASE_DELTA_MS * 2L
        private const val MAX_EPOCH_MS = 253_402_300_799_999L

        fun directionLabel(direction: Int): String = when (direction) {
            1 -> "左转"
            2 -> "直行"
            3 -> "右转"
            4 -> "掉头"
            else -> "未知方向"
        }

        fun phaseLabel(state: Int): String = when (state) {
            1 -> "红灯"
            2 -> "绿灯"
            3 -> "黄灯"
            4 -> "黄闪"
            else -> "无灯态"
        }
    }

    private data class MonotonicPhase(
        val direction: Int,
        val currentState: Int,
        val nextState: Int,
        val currentEndElapsedMs: Long?,
        val nextEndElapsedMs: Long?
    )

    private var lastSentElapsedMs = -1L
    private var lastSourceToken: Long? = null
    private var sourceAdvancedAtElapsedMs = -1L
    private var sourceAnchorWallMs = 0L
    private var sourceAnchorElapsedMs = -1L
    private var distanceM = -1
    private var speedLimitKph = -1
    private var phases = emptyList<MonotonicPhase>()

    /**
     * True means a well-formed, newer delivery was consumed. SDK errors, a null
     * crossing, and a missing source generation are consumed as immediate clears.
     * False means malformed, delayed, future, or duplicate/out-of-order delivery.
     */
    @Synchronized
    fun accept(snapshot: TrafficPilotSnapshot, nowElapsedMs: Long): Boolean {
        if (snapshot.version != SCHEMA_VERSION || nowElapsedMs < 0L ||
            snapshot.sentElapsedMs < 0L || snapshot.sentElapsedMs > nowElapsedMs ||
            nowElapsedMs - snapshot.sentElapsedMs > MAX_TRANSIT_MS ||
            snapshot.sentElapsedMs <= lastSentElapsedMs ||
            snapshot.sentWallMs !in 1L..MAX_EPOCH_MS || snapshot.sdkStatus !in 0..100
        ) return false

        if (snapshot.sdkStatus != 0 || snapshot.cross == null || snapshot.sourceLastReqMs <= 0L) {
            lastSentElapsedMs = snapshot.sentElapsedMs
            clearReading()
            return true
        }

        val cross = snapshot.cross
        if (cross.lonE7 !in -1_800_000_000..1_800_000_000 ||
            cross.latE7 !in -900_000_000..900_000_000 ||
            (cross.lonE7 == 0 && cross.latE7 == 0) ||
            cross.distanceM !in 0..10_000 || cross.inAngle !in -1..360 ||
            (cross.phases.isEmpty() && cross.speedLimitKph !in 1..200) || cross.phases.size > 4 ||
            cross.phases.map { it.direction }.toSet().size != cross.phases.size
        ) return false

        val isNewSourceGeneration = lastSourceToken != snapshot.sourceLastReqMs
        val anchorWallMs = if (isNewSourceGeneration) snapshot.sentWallMs else sourceAnchorWallMs
        val anchorElapsedMs = if (isNewSourceGeneration) snapshot.sentElapsedMs else sourceAnchorElapsedMs
        val nextPhases = ArrayList<MonotonicPhase>(cross.phases.size)
        for (phase in cross.phases) {
            if (phase.direction !in 1..4 || phase.currentState !in 0..4 ||
                phase.nextState !in 0..4 ||
                phase.currentEndWallMs !in 0L..MAX_EPOCH_MS ||
                phase.nextEndWallMs !in 0L..MAX_EPOCH_MS
            ) return false
            // A repeated cached SDK generation retains its original reference,
            // even when a later bridge poll observes an adjusted device clock.
            val currentDelta = phase.currentEndWallMs - anchorWallMs
            val nextDelta = phase.nextEndWallMs - anchorWallMs
            if (phase.currentEndWallMs > 0L && currentDelta > MAX_PHASE_DELTA_MS) return false
            if (phase.nextEndWallMs > 0L && nextDelta > MAX_NEXT_DELTA_MS) return false
            if (phase.currentEndWallMs > 0L && phase.nextEndWallMs > 0L &&
                phase.nextEndWallMs <= phase.currentEndWallMs
            ) return false

            // An expired end does not need an absolute monotonic value. Keeping
            // it at the packet time makes the transition test safe after rebasing.
            fun endElapsed(endWallMs: Long, delta: Long): Long? {
                if (endWallMs == 0L) return null
                if (delta <= 0L) return anchorElapsedMs + delta.coerceAtLeast(-MAX_NEXT_DELTA_MS)
                if (anchorElapsedMs > Long.MAX_VALUE - delta) return null
                return anchorElapsedMs + delta
            }
            nextPhases += MonotonicPhase(
                phase.direction, phase.currentState, phase.nextState,
                endElapsed(phase.currentEndWallMs, currentDelta),
                endElapsed(phase.nextEndWallMs, nextDelta)
            )
        }

        if (isNewSourceGeneration) {
            lastSourceToken = snapshot.sourceLastReqMs
            sourceAdvancedAtElapsedMs = snapshot.sentElapsedMs
            sourceAnchorWallMs = snapshot.sentWallMs
            sourceAnchorElapsedMs = snapshot.sentElapsedMs
        }
        lastSentElapsedMs = snapshot.sentElapsedMs
        distanceM = cross.distanceM
        speedLimitKph = cross.speedLimitKph.takeIf { it in 1..200 } ?: -1
        phases = nextPhases
        return true
    }

    @Synchronized
    fun current(direction: Int, nowElapsedMs: Long): TrafficPilotReading? {
        if (direction !in 1..4 || sourceAdvancedAtElapsedMs < 0L ||
            lastSentElapsedMs < 0L || nowElapsedMs < lastSentElapsedMs ||
            nowElapsedMs < sourceAdvancedAtElapsedMs
        ) return null
        val sourceAge = nowElapsedMs - sourceAdvancedAtElapsedMs
        val deliveryAge = nowElapsedMs - lastSentElapsedMs
        val ttl = minOf(MAX_AGE_MS - sourceAge, MAX_AGE_MS - deliveryAge)
        if (ttl <= 0L) return null
        val phase = phases.firstOrNull { it.direction == direction } ?: return null
        val currentEnd = phase.currentEndElapsedMs ?: return null
        val state: Int
        val end: Long
        if (phase.currentState in 1..4 && currentEnd > nowElapsedMs) {
            state = phase.currentState
            end = currentEnd
        } else if (phase.currentState in 1..4 && currentEnd <= nowElapsedMs &&
            phase.nextState in 1..4 && phase.nextEndElapsedMs != null &&
            phase.nextEndElapsedMs > currentEnd && phase.nextEndElapsedMs > nowElapsedMs
        ) {
            // Transition only to a phase explicitly supplied by the SDK. Never
            // extrapolate a green light from a countdown reaching zero.
            state = phase.nextState
            end = phase.nextEndElapsedMs
        } else return null
        val remainingMs = end - nowElapsedMs
        val seconds = ((remainingMs + 999L) / 1_000L)
        if (seconds !in 1L..MAX_SECONDS) return null
        val wireStatus = when (state) {
            1 -> 2
            2 -> 4
            3, 4 -> 8
            else -> return null
        }
        return TrafficPilotReading(
            seconds, wireStatus, direction, minOf(ttl, remainingMs), distanceM, state,
            "${directionLabel(direction)} ${phaseLabel(state)} ${seconds}秒"
        )
    }

    /** Road limit freshness is independent of whether a signal phase exists. */
    @Synchronized
    fun currentSpeedLimit(nowElapsedMs: Long): TrafficPilotSpeedLimitReading? {
        if (speedLimitKph !in 1..200 || sourceAdvancedAtElapsedMs < 0L ||
            lastSentElapsedMs < 0L || nowElapsedMs < lastSentElapsedMs ||
            nowElapsedMs < sourceAdvancedAtElapsedMs) return null
        val ttl = minOf(MAX_AGE_MS - (nowElapsedMs - sourceAdvancedAtElapsedMs),
            MAX_AGE_MS - (nowElapsedMs - lastSentElapsedMs))
        return if (ttl > 0L) TrafficPilotSpeedLimitReading(speedLimitKph, ttl) else null
    }

    /** User disable/service reset only. SDK clears intentionally retain its generation lease. */
    @Synchronized
    fun clear() {
        lastSentElapsedMs = -1L
        lastSourceToken = null
        sourceAdvancedAtElapsedMs = -1L
        sourceAnchorWallMs = 0L
        sourceAnchorElapsedMs = -1L
        clearReading()
    }

    private fun clearReading() {
        phases = emptyList()
        distanceM = -1
        speedLimitKph = -1
    }
}
