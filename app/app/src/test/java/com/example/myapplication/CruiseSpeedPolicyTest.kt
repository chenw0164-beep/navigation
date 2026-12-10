package com.example.myapplication

import org.junit.Assert.*
import org.junit.Test

class CruiseSpeedPolicyTest {
    private fun offer(policy: CruiseSpeedPolicy, at: Long = 10_000, speed: Double? = 12.5,
                      accuracy: Double? = 5.0, speedAccuracy: Double? = 0.5,
                      mock: Boolean = false, now: Long = at): Boolean =
        policy.accept(at, speed, accuracy, speedAccuracy, mock, now)

    @Test fun realGpsSpeedConvertsToDeciKph() {
        val policy = CruiseSpeedPolicy()
        assertTrue(offer(policy))
        assertEquals(CruiseSpeedReading(450, 3000), policy.current(10_000))
    }

    @Test fun measuredStationaryZeroIsValid() {
        val policy = CruiseSpeedPolicy()
        offer(policy, speed = 0.0)
        assertEquals(0, policy.current(10_000)!!.tenthsKph)
    }

    @Test fun missingSpeedDoesNotInventStationaryReading() {
        val policy = CruiseSpeedPolicy()
        offer(policy)
        assertTrue(offer(policy, at = 10_001, speed = null))
        assertNull(policy.current(10_001))
    }

    @Test fun finitePhysicalBoundsRequired() {
        for (speed in listOf(-0.1, Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY, 60.0)) {
            val policy = CruiseSpeedPolicy()
            offer(policy, speed = speed)
            assertNull("speed $speed", policy.current(10_000))
        }
        val policy = CruiseSpeedPolicy()
        offer(policy, speed = CruiseSpeedPolicy.MAX_SPEED_MPS)
        assertEquals(2000, policy.current(10_000)!!.tenthsKph)
    }

    @Test fun positionAccuracyMissingOrPoorClears() {
        for (accuracy in listOf(null, -1.0, 50.1, Double.NaN, Double.POSITIVE_INFINITY)) {
            val policy = CruiseSpeedPolicy()
            offer(policy)
            offer(policy, at = 10_001, accuracy = accuracy)
            assertNull("accuracy $accuracy", policy.current(10_001))
        }
    }

    @Test fun accuracyThresholdBoundaryAccepted() {
        val policy = CruiseSpeedPolicy()
        offer(policy, accuracy = 50.0, speedAccuracy = 3.0)
        assertNotNull(policy.current(10_000))
    }

    @Test fun optionalSpeedAccuracyMayBeAbsentOnOlderDevices() {
        val policy = CruiseSpeedPolicy()
        offer(policy, speedAccuracy = null)
        assertEquals(450, policy.current(10_000)!!.tenthsKph)
    }

    @Test fun providedBadSpeedAccuracyRejected() {
        for (accuracy in listOf(-0.1, 3.01, Double.NaN, Double.POSITIVE_INFINITY)) {
            val policy = CruiseSpeedPolicy()
            offer(policy, speedAccuracy = accuracy)
            assertNull("speed accuracy $accuracy", policy.current(10_000))
        }
    }

    @Test fun mockSampleCannotDriveCruiseSpeed() {
        val policy = CruiseSpeedPolicy()
        offer(policy)
        offer(policy, at = 10_001, mock = true)
        assertNull(policy.current(10_001))
    }

    @Test fun leaseUsesGpsMeasurementTimeNotReceiptTime() {
        val policy = CruiseSpeedPolicy()
        offer(policy, now = 11_200)
        assertEquals(1800L, policy.current(11_200)!!.remainingTtlMs)
        assertEquals(1L, policy.current(12_999)!!.remainingTtlMs)
        assertNull(policy.current(13_000))
    }

    @Test fun staleNewSampleClearsWithoutRenewing() {
        val policy = CruiseSpeedPolicy()
        offer(policy)
        assertTrue(offer(policy, at = 10_100, now = 13_100))
        assertNull(policy.current(13_100))
    }

    @Test fun duplicateSampleDoesNotExtendLeaseOrOverwriteSpeed() {
        val policy = CruiseSpeedPolicy()
        offer(policy)
        assertFalse(offer(policy, speed = 20.0, now = 12_000))
        assertEquals(CruiseSpeedReading(450, 1000), policy.current(12_000))
        assertNull(policy.current(13_000))
    }

    @Test fun olderInvalidSampleDoesNotDiscardNewerFix() {
        val policy = CruiseSpeedPolicy()
        offer(policy, at = 20_000)
        assertFalse(offer(policy, at = 19_999, speed = null, now = 20_001))
        assertEquals(450, policy.current(20_001)!!.tenthsKph)
    }

    @Test fun futureTimestampCannotAcquireLongLease() {
        val policy = CruiseSpeedPolicy()
        assertFalse(offer(policy, at = 20_000, now = 10_000))
        assertNull(policy.current(10_000))
        assertFalse(offer(policy, at = Long.MAX_VALUE, now = 10_000))
    }

    @Test fun missingMonotonicTimestampCannotBeUsed() {
        val policy = CruiseSpeedPolicy()
        assertFalse(offer(policy, at = 0, now = 10_000))
        assertFalse(offer(policy, at = -1, now = 10_000))
        assertNull(policy.current(10_000))
    }

    @Test fun backwardDecisionClockCannotShowFix() {
        val policy = CruiseSpeedPolicy()
        offer(policy)
        assertNull(policy.current(9_999))
    }

    @Test fun freshMeasurementsRenewWithTheirOwnTimes() {
        val policy = CruiseSpeedPolicy()
        offer(policy)
        offer(policy, at = 12_500, speed = 0.0, now = 12_600)
        assertEquals(CruiseSpeedReading(0, 2900), policy.current(12_600))
        assertNull(policy.current(15_500))
    }

    @Test fun clearRemovesSpeedAndPermitsNextSession() {
        val policy = CruiseSpeedPolicy()
        offer(policy)
        policy.clear()
        assertNull(policy.current(10_001))
        assertTrue(offer(policy, at = 1_000, now = 1_000))
        assertNotNull(policy.current(1_000))
    }
}
