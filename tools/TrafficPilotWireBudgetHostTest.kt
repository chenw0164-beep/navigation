package com.example.myapplication

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class TrafficPilotWireBudgetHostTest {
    private fun normal() = JSONObject()
        .put("v", 2).put("ts", 1_790_000_000_000L).put("clock", "16:35:00")
        .put("nav_active", 1).put("road", "测试路").put("next_road", "下一条路")
        .put("msg", "请直行").put("dist_m", 1000).put("time_s", 100)
        .put("tl_src", 2).put("tl_dir", 2).put("tl_s", 20)
        .put("tl_status", 2).put("tl_ttl_ms", 4000)

    private fun pathological(): JSONObject = normal().apply {
        put("road", "道路".repeat(100))
        put("next_road", "下条路".repeat(100))
        put("msg", "提示".repeat(100))
        for (field in listOf("lane_arrow", "lane_opt", "lane_rec_dir")) {
            put(field, JSONArray().apply { repeat(6) { put(Long.MAX_VALUE) } })
        }
        put("next_m", Long.MAX_VALUE)
        put("spd_limit_d", Long.MAX_VALUE)
    }

    private fun length(value: String) = value.toByteArray(Charsets.UTF_8).size

    @Test fun normalFrameIsReturnedByteForByteWithoutMutatingAnyField() {
        val input = normal()
        val original = input.toString()
        assertTrue(length(original) <= 500)
        assertEquals(original, TrafficPilotWireBudget.finish(input))
        assertEquals(original, input.toString())
    }

    @Test fun chineseSixLaneOverflowDropsOnlyDuplicatedBitmapText() {
        val input = normal().apply {
            put("road", "中文道路名称".repeat(12))
            put("next_road", "下一条道路名称".repeat(12))
            put("msg", "路口提示文字".repeat(12))
            for (field in listOf("lane_arrow", "lane_opt", "lane_rec_dir")) {
                put(field, JSONArray().apply { repeat(6) { put(12) } })
            }
        }
        val original = input.toString()
        assertTrue(length(original) > 500)
        val outputText = TrafficPilotWireBudget.finish(input)
        assertTrue(length(outputText) <= 500)
        val output = JSONObject(outputText)
        assertEquals(1, output.getInt("nav_active"))
        assertEquals(6, output.getJSONArray("lane_arrow").length())
        assertFalse(output.has("road"))
        assertFalse(output.has("next_road"))
        assertFalse(output.has("msg"))
        assertEquals(original, input.toString())
    }

    @Test fun pathologicalNumericNavigationFrameStillDeliversValidPilotMetadata() {
        val input = pathological()
        val compact = JSONObject(input.toString()).apply {
            remove("road"); remove("next_road"); remove("msg")
        }
        assertTrue(length(compact.toString()) > 500)
        val text = TrafficPilotWireBudget.finish(input)
        assertTrue(length(text) <= 500)
        val output = JSONObject(text)
        assertEquals("traffic_only", output.getString("status"))
        for (key in listOf("tl_src", "tl_dir", "tl_s", "tl_status", "tl_ttl_ms")) {
            assertEquals(key, input.getLong(key), output.getLong(key))
        }
        assertEquals(input.getLong("ts"), output.getLong("ts"))
        assertEquals(input.getString("clock"), output.getString("clock"))
    }

    @Test fun fallbackContainsNoPseudoNavigationKeysAndBoundsUnicodeClock() {
        val outputText = TrafficPilotWireBudget.finish(pathological().put("clock", "🟢".repeat(1000)))
        assertTrue(length(outputText) <= 500)
        val output = JSONObject(outputText)
        assertFalse(output.has("nav_active"))
        assertFalse(output.has("road"))
        assertFalse(output.has("next_road"))
        assertFalse(output.has("arrived"))
        assertFalse(output.has("lane_arrow"))
        val clock = output.getString("clock")
        assertEquals(16, clock.codePointCount(0, clock.length))
        assertEquals("🟢".repeat(16), clock)
    }

    @Test fun oversizeNonPilotFrameExplicitlyClearsIndependentPilotChannel() {
        val output = JSONObject(TrafficPilotWireBudget.finish(pathological().put("tl_src", 1)))
        assertEquals("traffic_only", output.getString("status"))
        assertEquals(2, output.getInt("tl_src"))
        assertEquals(0, output.getInt("tl_dir"))
        assertEquals(-1, output.getInt("tl_s"))
        assertEquals(-1, output.getInt("tl_status"))
        assertEquals(0, output.getInt("tl_ttl_ms"))
    }

    @Test fun malformedOrOutOfRangePilotMetadataFailsClosedWithinByteBudget() {
        val invalidFields = listOf(
            "tl_src" to "2", "tl_dir" to 5, "tl_dir" to "2",
            "tl_s" to -1, "tl_s" to 0, "tl_s" to 901, "tl_s" to true,
            "tl_status" to 99, "tl_status" to "2",
            "tl_ttl_ms" to 0, "tl_ttl_ms" to 5001, "tl_ttl_ms" to 12.5
        )
        for ((field, value) in invalidFields) {
            val text = TrafficPilotWireBudget.finish(pathological().put(field, value))
            assertTrue("bounded $field=$value", length(text) <= 500)
            val output = JSONObject(text)
            assertEquals("$field=$value", -1, output.getInt("tl_s"))
            assertEquals("$field=$value", -1, output.getInt("tl_status"))
            assertEquals("$field=$value", 0, output.getInt("tl_ttl_ms"))
        }
    }

    @Test fun queueDelayConsumesOriginalLeaseAndCountWithoutChangingNavFields() {
        val input = normal()
        val original = input.toString()
        val sent = JSONObject(TrafficPilotWireBudget.forSend(original, input.getLong("ts") + 1_200L))
        assertEquals(19L, sent.getLong("tl_s"))
        assertEquals(2_800L, sent.getLong("tl_ttl_ms"))
        assertEquals(input.getLong("ts"), sent.getLong("ts"))
        assertEquals(input.getInt("nav_active"), sent.getInt("nav_active"))
        assertEquals(input.getString("road"), sent.getString("road"))
        assertEquals(original, input.toString())
    }

    @Test fun queuedFrameExpiresAtLeaseBoundaryOrWhenCountReachesZero() {
        val ts = normal().getLong("ts")
        for (age in listOf(4_000L, 4_001L, 5_000L, 30_000L)) {
            val sent = JSONObject(TrafficPilotWireBudget.forSend(normal().toString(), ts + age))
            assertEquals("age=$age", -1, sent.getInt("tl_s"))
            assertEquals("age=$age", -1, sent.getInt("tl_status"))
            assertEquals("age=$age", 0, sent.getInt("tl_ttl_ms"))
            assertEquals(1, sent.getInt("nav_active"))
        }
        val shortCount = normal().put("tl_s", 1)
        val elapsedCount = JSONObject(TrafficPilotWireBudget.forSend(shortCount.toString(), ts + 1_000))
        assertEquals(-1, elapsedCount.getInt("tl_s"))
        assertEquals(0, elapsedCount.getInt("tl_ttl_ms"))
    }

    @Test fun missingMalformedOrBackwardWallClockFailsClosed() {
        val valid = normal()
        val now = valid.getLong("ts")
        val missing = JSONObject(valid.toString()).apply { remove("ts") }
        val malformed = JSONObject(valid.toString()).put("ts", now.toString())
        for (frame in listOf(missing, malformed, valid)) {
            val sendNow = if (frame === valid) now - 1L else now
            val output = JSONObject(TrafficPilotWireBudget.forSend(frame.toString(), sendNow))
            assertEquals(-1, output.getInt("tl_s"))
            assertEquals(-1, output.getInt("tl_status"))
            assertEquals(0, output.getInt("tl_ttl_ms"))
            assertEquals(valid.getString("road"), output.getString("road"))
        }
    }

    @Test fun retryAgeIsAlwaysMeasuredAgainstUnmodifiedOriginalTimestamp() {
        val input = normal()
        val original = input.toString()
        val ts = input.getLong("ts")
        val first = JSONObject(TrafficPilotWireBudget.forSend(original, ts + 500))
        val retry = JSONObject(TrafficPilotWireBudget.forSend(original, ts + 2_500))
        assertEquals(ts, first.getLong("ts"))
        assertEquals(ts, retry.getLong("ts"))
        assertEquals(3_500L, first.getLong("tl_ttl_ms"))
        assertEquals(1_500L, retry.getLong("tl_ttl_ms"))
        assertEquals(18L, retry.getLong("tl_s"))
        assertEquals(original, input.toString())
    }

    @Test fun legacySendDoesNotApplyPilotAgingOrChangeBytes() {
        val legacy = normal().apply { remove("tl_src"); remove("tl_dir"); remove("tl_ttl_ms") }
        val original = " \n" + legacy.toString() + " \r\n"
        assertTrue(length(original) <= 500)
        assertEquals(original, TrafficPilotWireBudget.forSend(original, Long.MAX_VALUE))
    }

    @Test fun sendTimeProjectionStillMeetsBudgetAndRejectsMalformedPilotFields() {
        val ts = normal().getLong("ts")
        val validOutput = TrafficPilotWireBudget.forSend(pathological().toString(), ts + 1_200)
        assertTrue(length(validOutput) <= 500)
        val lamp = JSONObject(validOutput)
        assertEquals("traffic_only", lamp.getString("status"))
        assertEquals(19L, lamp.getLong("tl_s"))
        assertEquals(2_800L, lamp.getLong("tl_ttl_ms"))
        assertFalse(lamp.has("nav_active"))
        assertFalse(lamp.has("road"))
        val badOutput = JSONObject(TrafficPilotWireBudget.forSend(normal().put("tl_s", "20").toString(), ts))
        assertEquals(-1, badOutput.getInt("tl_s"))
        assertEquals(0, badOutput.getInt("tl_ttl_ms"))
        val broken = JSONObject(TrafficPilotWireBudget.forSend("not json", ts))
        assertEquals("traffic_only", broken.getString("status"))
        assertEquals(0, broken.getInt("tl_ttl_ms"))
        assertTrue(length(broken.toString()) <= 500)
    }
}
