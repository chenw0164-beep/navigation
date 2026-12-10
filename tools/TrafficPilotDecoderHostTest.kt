package com.example.myapplication

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** Executed against the real org.json implementation, never Android's throwing stubs. */
class TrafficPilotDecoderHostTest {
    private fun valid(): JSONObject = JSONObject(TrafficPilotPayloadFixture.normal())
    private fun decode(value: JSONObject) = TrafficPilotDecoder.decode(value.toString())

    @Test fun actualProductionBridgeEncoderDecodesIntoDirectionalPolicyReadings() {
        val input = TrafficPilotDecoder.decode(TrafficPilotPayloadFixture.normal())!!
        assertEquals(1, input.version)
        assertEquals(100_000L, input.sentElapsedMs)
        assertEquals(1_790_000_000_000L, input.sentWallMs)
        assertEquals(20_261_124L, input.sourceLastReqMs)
        assertEquals(1_130_000_000, input.cross!!.lonE7)
        assertEquals(2, input.cross!!.phases.size)
        val policy = TrafficPilotPolicy()
        assertTrue(policy.accept(input, 100_000L))
        assertEquals(2, policy.current(1, 100_000L)!!.wireStatus)
        assertEquals(20L, policy.current(1, 100_000L)!!.seconds)
        assertEquals(4, policy.current(2, 100_000L)!!.wireStatus)
        assertEquals(30L, policy.current(2, 100_000L)!!.seconds)
        assertNull(policy.current(3, 100_000L))
    }

    @Test fun actualBridgeErrorPayloadClearsPreviouslyValidPolicyState() {
        val policy = TrafficPilotPolicy()
        policy.accept(TrafficPilotDecoder.decode(TrafficPilotPayloadFixture.normal())!!, 100_000L)
        val error = TrafficPilotDecoder.decode(TrafficPilotPayloadFixture.invalid())!!
        assertEquals(6, error.sdkStatus)
        assertEquals(0L, error.sourceLastReqMs)
        assertNull(error.cross)
        assertTrue(policy.accept(error, 101_000L))
        assertNull(policy.current(2, 101_000L))
    }

    @Test fun numericStringsAreNotCoercedForAnyHeaderField() {
        for (field in listOf("v", "sent_elapsed_ms", "sent_wall_ms", "sdk_status", "source_last_req_ms")) {
            val value = valid()
            value.put(field, value.get(field).toString())
            assertNull(field, decode(value))
        }
    }

    @Test fun booleansAreNotCoercedIntoHeaderNumbers() {
        for (field in listOf("v", "sent_elapsed_ms", "sent_wall_ms", "sdk_status", "source_last_req_ms")) {
            assertNull(field, decode(valid().put(field, true)))
        }
    }

    @Test fun floatingPointAndExponentNumbersAreNotAcceptedAsIntegers() {
        val original = TrafficPilotPayloadFixture.normal()
        assertNull(TrafficPilotDecoder.decode(original.replace("\"v\":1,", "\"v\":1.0,")))
        assertNull(TrafficPilotDecoder.decode(original.replace("\"v\":1,", "\"v\":1e0,")))
        assertNull(TrafficPilotDecoder.decode(original.replace("\"sent_elapsed_ms\":100000", "\"sent_elapsed_ms\":100000.5")))
    }

    @Test fun missingHeaderFieldsAreRejected() {
        for (field in listOf("v", "sent_elapsed_ms", "sent_wall_ms", "sdk_status", "source_last_req_ms", "cross")) {
            val value = valid()
            value.remove(field)
            assertNull(field, decode(value))
        }
    }

    @Test fun nullHeaderNumbersAreRejected() {
        for (field in listOf("v", "sent_elapsed_ms", "sent_wall_ms", "sdk_status", "source_last_req_ms")) {
            assertNull(field, decode(valid().put(field, JSONObject.NULL)))
        }
    }

    @Test fun explicitNullCrossIsAValidClearMessage() {
        val output = decode(valid().put("cross", JSONObject.NULL))!!
        assertNull(output.cross)
    }

    @Test fun wrongRootTypesAndMalformedJsonAreRejected() {
        for (input in listOf("", " ", "null", "[]", "[{}]", "true", "1", "\"value\"", "{", "{\"v\":", "not json")) {
            assertNull(input, TrafficPilotDecoder.decode(input))
        }
    }

    @Test fun trailingNonWhitespaceInputIsRejected() {
        val original = TrafficPilotPayloadFixture.normal()
        assertNull(TrafficPilotDecoder.decode(original + "garbage"))
        assertNull(TrafficPilotDecoder.decode(original + " {}"))
        assertNotNull(TrafficPilotDecoder.decode(" \n" + original + " \r\n"))
    }

    @Test fun oversizedCharacterOrUtf8PayloadIsRejected() {
        assertNull(TrafficPilotDecoder.decode("x".repeat(TrafficPilotDecoder.MAX_PAYLOAD_BYTES + 1)))
        val nonAscii = valid().put("ignored", "灯".repeat(2_800)).toString()
        assertTrue(nonAscii.length < TrafficPilotDecoder.MAX_PAYLOAD_BYTES)
        assertTrue(nonAscii.toByteArray(Charsets.UTF_8).size > TrafficPilotDecoder.MAX_PAYLOAD_BYTES)
        assertNull(TrafficPilotDecoder.decode(nonAscii))
    }

    @Test fun crossMustBeAnObjectOrExplicitNull() {
        for (cross in listOf<Any>(true, 1, "cross", JSONArray())) {
            assertNull(decode(valid().put("cross", cross)))
        }
    }

    @Test fun missingOrNullCrossFieldsAreRejected() {
        for (field in listOf("lon_e7", "lat_e7", "dist_m", "in_angle", "phases")) {
            val missing = valid()
            missing.getJSONObject("cross").remove(field)
            assertNull(field, decode(missing))
            val nulled = valid()
            nulled.getJSONObject("cross").put(field, JSONObject.NULL)
            assertNull(field, decode(nulled))
        }
    }

    @Test fun nestedCrossNumericStringsAndBooleansAreRejected() {
        for (field in listOf("lon_e7", "lat_e7", "dist_m", "in_angle")) {
            for (replacement in listOf<Any>("1", true, 1.25)) {
                val value = valid()
                value.getJSONObject("cross").put(field, replacement)
                assertNull(field, decode(value))
            }
        }
    }

    @Test fun integerOverflowDoesNotWrapCrossOrSchemaFields() {
        assertNull(decode(valid().put("v", Int.MAX_VALUE.toLong() + 1L)))
        val value = valid()
        value.getJSONObject("cross").put("lon_e7", 4_294_967_297L)
        assertNull(decode(value))
    }

    @Test fun phasesMustBeAnArrayWithOneToFourObjects() {
        for (phases in listOf<Any>(JSONObject(), "[]", true, 1, JSONArray())) {
            val value = valid()
            value.getJSONObject("cross").put("phases", phases)
            assertNull(decode(value))
        }
        val tooMany = valid()
        val phases = tooMany.getJSONObject("cross").getJSONArray("phases")
        val template = phases.getJSONObject(0)
        while (phases.length() < 5) phases.put(template)
        assertNull(decode(tooMany))
    }

    @Test fun everyPhaseItemMustBeANonNullObject() {
        for (item in listOf<Any>(JSONObject.NULL, true, 1, "phase", JSONArray())) {
            val value = valid()
            value.getJSONObject("cross").put("phases", JSONArray().put(item))
            assertNull(decode(value))
        }
    }

    @Test fun missingOrNullPhaseFieldsAreRejected() {
        for (field in listOf("dir", "cur", "next", "cur_end_ms", "next_end_ms")) {
            val missing = valid()
            missing.getJSONObject("cross").getJSONArray("phases").getJSONObject(0).remove(field)
            assertNull(field, decode(missing))
            val nulled = valid()
            nulled.getJSONObject("cross").getJSONArray("phases").getJSONObject(0).put(field, JSONObject.NULL)
            assertNull(field, decode(nulled))
        }
    }

    @Test fun nestedPhaseNumbersAreNeverCoercedFromStringsOrBooleans() {
        for (field in listOf("dir", "cur", "next", "cur_end_ms", "next_end_ms")) {
            for (replacement in listOf<Any>("1", true, 1.5)) {
                val value = valid()
                value.getJSONObject("cross").getJSONArray("phases").getJSONObject(0).put(field, replacement)
                assertNull(field, decode(value))
            }
        }
    }

    @Test fun unknownSchemaDecodesButFailsClosedAtPolicyBoundary() {
        val input = decode(valid().put("v", 2))!!
        assertFalse(TrafficPilotPolicy().accept(input, 100_000L))
    }

    @Test fun unknownColorDoesNotBecomeAReceiverColor() {
        val value = valid()
        value.getJSONObject("cross").getJSONArray("phases").getJSONObject(0).put("cur", 99)
        val input = decode(value)!!
        val policy = TrafficPilotPolicy()
        assertFalse(policy.accept(input, 100_000L))
        assertNull(policy.current(1, 100_000L))
    }
}
