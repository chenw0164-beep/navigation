package com.example.myapplication

import org.junit.Assert.*
import org.junit.Test

class TrafficPilotPolicyTest {
    private val epoch = 1_790_000_000_000L
    private val start = 100_000L

    private fun phase(
        dir: Int = 2, state: Int = 1, endInMs: Long = 30_000L,
        next: Int = 0, nextEndInMs: Long = 0L
    ) = TrafficPilotPhase(
        dir, state, next, epoch + endInMs,
        if (nextEndInMs == 0L) 0L else epoch + nextEndInMs
    )

    private fun packet(
        sent: Long = start, token: Long = 10L, status: Int = 0,
        phases: List<TrafficPilotPhase> = listOf(phase())
    ) = TrafficPilotSnapshot(
        1, sent, epoch + sent - start, status, token,
        TrafficPilotCross(1_130_000_000, 230_000_000, 120, 90, phases)
    )

    @Test fun redGreenAndYellowMapToReceiverEnum() {
        for ((source, wire) in listOf(1 to 2, 2 to 4, 3 to 8, 4 to 8)) {
            val policy = TrafficPilotPolicy()
            assertTrue(policy.accept(packet(phases = listOf(phase(state = source))), start))
            assertEquals(wire, policy.current(2, start)!!.wireStatus)
        }
    }

    @Test fun countdownUsesCeilingAndNeverShowsZero() {
        val policy = TrafficPilotPolicy()
        policy.accept(packet(phases = listOf(phase(endInMs = 1_001))), start)
        assertEquals(2L, policy.current(2, start)!!.seconds)
        assertEquals(1L, policy.current(2, start + 1)!!.seconds)
        assertEquals(1L, policy.current(2, start + 1_000)!!.seconds)
        assertNull(policy.current(2, start + 1_001))
    }

    @Test fun noPhaseInformationNeverInventsGreenAtZero() {
        val policy = TrafficPilotPolicy()
        policy.accept(packet(phases = listOf(phase(endInMs = 1_000))), start)
        assertEquals(2, policy.current(2, start + 999)!!.wireStatus)
        assertNull(policy.current(2, start + 1_000))
        assertNull(policy.current(2, start + 1_500))
    }

    @Test fun explicitNextPhaseMayTransitionWithinFreshLease() {
        val policy = TrafficPilotPolicy()
        policy.accept(packet(phases = listOf(phase(endInMs = 1_000, next = 2, nextEndInMs = 20_000))), start)
        assertEquals(2, policy.current(2, start + 999)!!.wireStatus)
        assertEquals(4, policy.current(2, start + 1_000)!!.wireStatus)
        assertEquals(19L, policy.current(2, start + 1_000)!!.seconds)
        assertNull(policy.current(2, start + 5_000))
    }

    @Test fun repeatingNativeCacheDoesNotRenewSourceLease() {
        val policy = TrafficPilotPolicy()
        policy.accept(packet(), start)
        for (offset in 1_000L..6_000L step 1_000L) {
            assertTrue(policy.accept(packet(sent = start + offset), start + offset))
        }
        assertNull(policy.current(2, start + 6_000))
    }

    @Test fun newSourceGenerationRenewsLeaseButReceiptDoesNotAddTransitTime() {
        val policy = TrafficPilotPolicy()
        policy.accept(packet(), start)
        assertTrue(policy.accept(packet(sent = start + 4_000, token = 11), start + 5_000))
        assertEquals(4_000L, policy.current(2, start + 5_000)!!.remainingTtlMs)
        assertNull(policy.current(2, start + 9_000))
    }

    @Test fun senderClockIsRebasedToSharedElapsedClock() {
        val policy = TrafficPilotPolicy()
        policy.accept(packet(), start + 1_000)
        assertEquals(29L, policy.current(2, start + 1_000)!!.seconds)
        // No wall clock is consulted after accepting the snapshot. Advancing the
        // elapsed clock always consumes time even if the device wall clock jumps.
        assertEquals(27L, policy.current(2, start + 3_000)!!.seconds)
    }

    @Test fun aNewPacketAfterWallClockAdjustmentUsesItsOwnReference() {
        val policy = TrafficPilotPolicy()
        policy.accept(packet(), start)
        val adjusted = packet(sent = start + 1_000, token = 11).copy(
            sentWallMs = epoch + 3_601_000,
            cross = packet().cross!!.copy(phases = listOf(
                TrafficPilotPhase(2, 1, 0, epoch + 3_630_000, 0)
            ))
        )
        assertTrue(policy.accept(adjusted, start + 1_000))
        assertEquals(29L, policy.current(2, start + 1_000)!!.seconds)
    }

    @Test fun repeatingGenerationAfterWallClockJumpKeepsItsOriginalPhaseEnd() {
        val policy = TrafficPilotPolicy()
        policy.accept(packet(), start)
        val sameSourceAfterClockJump = packet(sent = start + 1_000).copy(
            sentWallMs = epoch + 3_601_000
        )
        assertTrue(policy.accept(sameSourceAfterClockJump, start + 1_000))
        assertEquals(29L, policy.current(2, start + 1_000)!!.seconds)
        assertEquals(4_000L, policy.current(2, start + 1_000)!!.remainingTtlMs)
    }

    @Test fun receiverLeaseCannotExtendPastExactPhaseEnd() {
        val policy = TrafficPilotPolicy()
        policy.accept(packet(phases = listOf(phase(endInMs = 1_001))), start)
        val reading = policy.current(2, start + 1_000)!!
        assertEquals(1L, reading.seconds)
        assertEquals(1L, reading.remainingTtlMs)
    }

    @Test fun wrongDirectionDoesNotFallBackToAnotherLane() {
        val policy = TrafficPilotPolicy()
        policy.accept(packet(phases = listOf(phase(dir = 1, state = 1), phase(dir = 2, state = 2))), start)
        assertEquals(2, policy.current(1, start)!!.wireStatus)
        assertEquals(4, policy.current(2, start)!!.wireStatus)
        assertNull(policy.current(3, start))
        assertNull(policy.current(0, start))
    }

    @Test fun sdkErrorAndMissingCrossClearImmediately() {
        val policy = TrafficPilotPolicy()
        policy.accept(packet(), start)
        assertTrue(policy.accept(packet(sent = start + 1_000, status = 6), start + 1_000))
        assertNull(policy.current(2, start + 1_000))
        policy.accept(packet(sent = start + 2_000, token = 11), start + 2_000)
        assertNotNull(policy.current(2, start + 2_000))
        assertTrue(policy.accept(packet(sent = start + 3_000).copy(cross = null), start + 3_000))
        assertNull(policy.current(2, start + 3_000))
    }

    @Test fun errorsCannotRenewAnOldSourceGeneration() {
        val policy = TrafficPilotPolicy()
        policy.accept(packet(), start)
        policy.accept(packet(sent = start + 3_000, status = 6), start + 3_000)
        policy.accept(packet(sent = start + 4_000), start + 4_000)
        assertEquals(1_000L, policy.current(2, start + 4_000)!!.remainingTtlMs)
        policy.accept(packet(sent = start + 5_000), start + 5_000)
        assertNull(policy.current(2, start + 5_000))
    }

    @Test fun sourceRestartMayChangeOpaqueTokenWithoutAllowingPacketReplay() {
        val policy = TrafficPilotPolicy()
        policy.accept(packet(token = 100), start)
        assertTrue(policy.accept(packet(sent = start + 3_000, token = 1), start + 3_000))
        assertEquals(5_000L, policy.current(2, start + 3_000)!!.remainingTtlMs)
        assertFalse(policy.accept(packet(sent = start + 2_000, token = 100), start + 3_000))
        assertEquals(5_000L, policy.current(2, start + 3_000)!!.remainingTtlMs)
    }

    @Test fun duplicateOutOfOrderDelayedAndFuturePacketsAreRejected() {
        val policy = TrafficPilotPolicy()
        assertTrue(policy.accept(packet(), start))
        assertFalse(policy.accept(packet(), start))
        assertFalse(policy.accept(packet(sent = start - 1), start))
        assertFalse(policy.accept(packet(sent = start + 1), start))
        assertFalse(policy.accept(packet(sent = start + 1_000), start + 3_001))
        assertTrue(policy.accept(packet(sent = start + 1_000), start + 3_000))
    }

    @Test fun malformedPositionsDirectionsStatesAndTimeOrderAreRejected() {
        val baseline = packet()
        val invalid = listOf(
            baseline.copy(version = 2),
            baseline.copy(sentWallMs = Long.MAX_VALUE),
            baseline.copy(cross = baseline.cross!!.copy(latE7 = 1_000_000_000)),
            baseline.copy(cross = baseline.cross!!.copy(lonE7 = 0, latE7 = 0)),
            baseline.copy(cross = baseline.cross!!.copy(distanceM = -1)),
            packet(phases = listOf(phase(dir = 5))),
            packet(phases = listOf(phase(state = 9))),
            packet(phases = listOf(phase(), phase())),
            packet(phases = listOf(phase(endInMs = 20_000, next = 2, nextEndInMs = 10_000))),
            packet(phases = listOf(phase(endInMs = 900_001))),
            packet(phases = listOf(phase().copy(currentEndWallMs = Long.MAX_VALUE)))
        )
        for ((index, snapshot) in invalid.withIndex()) {
            assertFalse("invalid sample $index", TrafficPilotPolicy().accept(snapshot, start))
        }
    }

    @Test fun missingEndOrSourceGenerationDoesNotProduceUnboundedLight() {
        val policy = TrafficPilotPolicy()
        assertTrue(policy.accept(packet(phases = listOf(phase().copy(currentEndWallMs = 0))), start))
        assertNull(policy.current(2, start))
        assertTrue(policy.accept(packet(sent = start + 1_000, token = 0), start + 1_000))
        assertNull(policy.current(2, start + 1_000))
    }

    @Test fun clearAllowsNewSessionWithoutRetainingPreviousLight() {
        val policy = TrafficPilotPolicy()
        policy.accept(packet(), start)
        policy.clear()
        assertNull(policy.current(2, start))
        assertTrue(policy.accept(packet(token = 1), start))
        assertNotNull(policy.current(2, start))
    }
}
