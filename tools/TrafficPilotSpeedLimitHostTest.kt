package com.example.myapplication

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class TrafficPilotSpeedLimitHostTest {
    private val wall = 1_790_000_000_000L
    private val elapsed = 100_000L
    private fun limitOnly() = TrafficPilotDecoder.decode(TrafficPilotPayloadFixture.speedLimitOnly(60))!!

    @Test fun actualBridgeLimitWithoutSignalPhaseIsAvailable() {
        val input = limitOnly()
        assertEquals(60, input.cross!!.speedLimitKph)
        assertTrue(input.cross!!.phases.isEmpty())
        val policy = TrafficPilotPolicy()
        assertTrue(policy.accept(input, elapsed))
        assertEquals(60, policy.currentSpeedLimit(elapsed)!!.limitKph)
        assertEquals(5000L, policy.currentSpeedLimit(elapsed)!!.remainingTtlMs)
        assertNull(policy.current(2, elapsed))
    }

    @Test fun invalidNativeLimitWithoutPhasesBecomesClear() {
        for (limit in listOf(-1, 0, 201, Int.MAX_VALUE)) {
            val input = TrafficPilotDecoder.decode(TrafficPilotPayloadFixture.speedLimitOnly(limit))!!
            assertNull(input.cross)
        }
    }

    @Test fun oldBridgeWithoutOptionalLimitStillDecodes() {
        val old = JSONObject(TrafficPilotPayloadFixture.normal())
        old.getJSONObject("cross").remove("spd_limit_kph")
        assertEquals(-1, TrafficPilotDecoder.decode(old.toString())!!.cross!!.speedLimitKph)
    }

    @Test fun optionalLimitRejectsStringFloatBooleanAndNull() {
        for (bad in listOf<Any>("60", true, 60.5, JSONObject.NULL)) {
            val input = JSONObject(TrafficPilotPayloadFixture.normal())
            input.getJSONObject("cross").put("spd_limit_kph", bad)
            assertNull(TrafficPilotDecoder.decode(input.toString()))
        }
    }

    @Test fun unsupportedLimitDoesNotEraseOtherwiseValidLamp() {
        val input = JSONObject(TrafficPilotPayloadFixture.normal())
        input.getJSONObject("cross").put("spd_limit_kph", 999)
        val decoded = TrafficPilotDecoder.decode(input.toString())!!
        val policy = TrafficPilotPolicy()
        assertTrue(policy.accept(decoded, elapsed))
        assertNotNull(policy.current(2, elapsed))
        assertNull(policy.currentSpeedLimit(elapsed))
    }

    @Test fun cachedSourceCannotRenewLimitLease() {
        val policy = TrafficPilotPolicy()
        val initial = limitOnly()
        policy.accept(initial, elapsed)
        policy.accept(initial.copy(sentElapsedMs=elapsed+4000, sentWallMs=wall+4000), elapsed+4000)
        assertEquals(1000L, policy.currentSpeedLimit(elapsed+4000)!!.remainingTtlMs)
        assertNull(policy.currentSpeedLimit(elapsed+5000))
    }

    @Test fun sourceErrorImmediatelyClearsLimitAndFreshSourceCanReturn() {
        val policy = TrafficPilotPolicy()
        val initial = limitOnly()
        policy.accept(initial, elapsed)
        policy.accept(initial.copy(sentElapsedMs=elapsed+1000, sdkStatus=6, cross=null), elapsed+1000)
        assertNull(policy.currentSpeedLimit(elapsed+1000))
        policy.accept(initial.copy(sentElapsedMs=elapsed+2000, sentWallMs=wall+2000, sourceLastReqMs=20261130), elapsed+2000)
        assertEquals(60, policy.currentSpeedLimit(elapsed+2000)!!.limitKph)
    }

    private fun cruise() = JSONObject().put("v",2).put("ts",wall)
        .put("nav_active",0).put("cr_spd",0).put("cr_ttl_ms",3000)
        .put("cr_lim",60).put("cr_lim_ttl_ms",5000)

    @Test fun noLampCruiseFrameIsAgedEvenBelowByteBudget() {
        val output=JSONObject(TrafficPilotWireBudget.forSend(cruise().toString(),wall+1500))
        assertEquals(0,output.getInt("cr_spd"))
        assertEquals(1500,output.getInt("cr_ttl_ms"))
        assertEquals(60,output.getInt("cr_lim"))
        assertEquals(3500,output.getInt("cr_lim_ttl_ms"))
        assertEquals(0,output.getInt("nav_active"))
    }

    @Test fun speedAndLimitHaveIndependentExpiry() {
        val output=JSONObject(TrafficPilotWireBudget.forSend(cruise().toString(),wall+3000))
        assertEquals(-1,output.getInt("cr_spd"))
        assertEquals(0,output.getInt("cr_ttl_ms"))
        assertEquals(60,output.getInt("cr_lim"))
        assertEquals(2000,output.getInt("cr_lim_ttl_ms"))
        val expired=JSONObject(TrafficPilotWireBudget.forSend(cruise().toString(),wall+5000))
        assertEquals(-1,expired.getInt("cr_lim"))
    }

    @Test fun invalidOrBackwardsClockClearsCruiseWithoutAffectingNavigation() {
        val malformed=cruise().put("cr_spd","450").put("cr_lim",201)
        val output=JSONObject(TrafficPilotWireBudget.forSend(malformed.toString(),wall))
        assertEquals(-1,output.getInt("cr_spd"))
        assertEquals(-1,output.getInt("cr_lim"))
        val backwards=JSONObject(TrafficPilotWireBudget.forSend(cruise().toString(),wall-1))
        assertEquals(-1,backwards.getInt("cr_spd"))
        assertEquals(-1,backwards.getInt("cr_lim"))
        assertEquals(0,backwards.getInt("nav_active"))
    }

    @Test fun oversizedNavigationPreservesBothBoundedCruiseChannels() {
        val input=cruise().put("nav_active",1).put("road","路".repeat(200))
            .put("lane_arrow",JSONArray().apply{repeat(60){put(Long.MAX_VALUE)}})
        val text=TrafficPilotWireBudget.forSend(input.toString(),wall+500)
        assertTrue(text.toByteArray(Charsets.UTF_8).size<=500)
        val output=JSONObject(text)
        assertEquals("cruise_only",output.getString("status"))
        assertFalse(output.has("nav_active"))
        assertEquals(0,output.getInt("cr_spd"))
        assertEquals(2500,output.getInt("cr_ttl_ms"))
        assertEquals(60,output.getInt("cr_lim"))
        assertEquals(4500,output.getInt("cr_lim_ttl_ms"))
    }

    @Test fun invalidLampDoesNotDiscardFreshCruiseChannels() {
        val input=cruise().put("tl_src",2).put("tl_s",-1).put("tl_ttl_ms",0)
        val output=JSONObject(TrafficPilotWireBudget.forSend(input.toString(),wall+1000))
        assertEquals(-1,output.getInt("tl_s"))
        assertEquals(0,output.getInt("cr_spd"))
        assertEquals(2000,output.getInt("cr_ttl_ms"))
    }
}
