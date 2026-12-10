package com.example.myapplication

import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener

/** Strict boundary decoder. Validation of time, position and phases belongs to the policy. */
object TrafficPilotDecoder {
    const val MAX_PAYLOAD_BYTES = 8_192

    fun decode(payload: String): TrafficPilotSnapshot? {
        if (payload.isEmpty() || payload.length > MAX_PAYLOAD_BYTES ||
            payload.toByteArray(Charsets.UTF_8).size > MAX_PAYLOAD_BYTES
        ) return null
        return try {
            val input = JSONTokener(payload)
            val root = input.nextValue() as? JSONObject ?: return null
            if (input.nextClean() != '\u0000') return null
            val version = root.intField("v") ?: return null
            val sentElapsed = root.longField("sent_elapsed_ms") ?: return null
            val sentWall = root.longField("sent_wall_ms") ?: return null
            val status = root.intField("sdk_status") ?: return null
            val sourceLastReq = root.longField("source_last_req_ms") ?: return null
            if (!root.has("cross")) return null
            val cross = if (root.isNull("cross")) null else {
                val value = root.get("cross") as? JSONObject ?: return null
                val phasesJson = value.get("phases") as? JSONArray ?: return null
                val speedLimit = if (!value.has("spd_limit_kph")) -1 else
                    (value.intField("spd_limit_kph") ?: return null).takeIf { it in 1..200 } ?: -1
                if (phasesJson.length() !in 0..4 || (phasesJson.length() == 0 && speedLimit < 0)) return null
                val phases = ArrayList<TrafficPilotPhase>(phasesJson.length())
                for (index in 0 until phasesJson.length()) {
                    val item = phasesJson.get(index) as? JSONObject ?: return null
                    phases += TrafficPilotPhase(
                        item.intField("dir") ?: return null,
                        item.intField("cur") ?: return null,
                        item.intField("next") ?: return null,
                        item.longField("cur_end_ms") ?: return null,
                        item.longField("next_end_ms") ?: return null
                    )
                }
                TrafficPilotCross(
                    value.intField("lon_e7") ?: return null,
                    value.intField("lat_e7") ?: return null,
                    value.intField("dist_m") ?: return null,
                    value.intField("in_angle") ?: return null,
                    phases, speedLimit
                )
            }
            TrafficPilotSnapshot(version, sentElapsed, sentWall, status, sourceLastReq, cross)
        } catch (_: Exception) {
            null
        }
    }

    // JSONObject.getLong/getInt coerce strings, doubles and booleans. This IPC
    // boundary accepts only actual integral JSON numbers with exact range checks.
    private fun JSONObject.longField(name: String): Long? {
        if (!has(name) || isNull(name)) return null
        return when (val value = get(name)) {
            is Int -> value.toLong()
            is Long -> value
            else -> null
        }
    }

    private fun JSONObject.intField(name: String): Int? {
        val value = longField(name) ?: return null
        if (value !in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong()) return null
        return value.toInt()
    }
}
