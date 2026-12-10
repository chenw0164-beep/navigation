package com.example.myapplication

import org.json.JSONObject

/** Keeps FFE1 within the actual BLE client's byte budget, including UTF-8 text. */
object TrafficPilotWireBudget {
    const val MAX_FRAME_BYTES = 500

    /**
     * Rebase a queued/retried Pilot projection immediately before the BLE write.
     * The caller keeps its original queued JSON for retries. Its original ts is
     * deliberately retained, so repeated send attempts can never renew a lease.
     */
    fun forSend(json: String, nowWallMs: Long): String {
        val obj = try {
            val input = org.json.JSONTokener(json)
            val value = input.nextValue() as? JSONObject
            if (value == null || input.nextClean() != '\u0000') null else value
        } catch (_: Exception) {
            null
        }
        if (obj == null) return finish(clearPilot(JSONObject().put("status", "traffic_only")))

        val source = obj.integralLong("tl_src")
        val hasCruise = hasCruiseFields(obj)
        if (hasCruise) ageCruise(obj, nowWallMs)
        if (source != 2L) {
            // Do not touch the baseline protocol or even its original whitespace.
            return if (!hasCruise && bytes(json) <= MAX_FRAME_BYTES) json else finish(obj)
        }
        val ts = obj.integralLong("ts")
        val direction = obj.integralLong("tl_dir")
        val seconds = obj.integralLong("tl_s")
        val status = obj.integralLong("tl_status")
        val ttl = obj.integralLong("tl_ttl_ms")
        if (ts == null || ts <= 0L || nowWallMs < ts ||
            direction == null || direction !in 1L..4L ||
            seconds == null || seconds !in 1L..900L ||
            (status != 2L && status != 4L && status != 8L) ||
            ttl == null || ttl !in 1L..5_000L
        ) return finish(clearPilot(obj))

        // The positive original timestamp and now >= ts make this subtraction
        // safe without allowing a wrapped/future timestamp to refresh the lamp.
        val queueAge = nowWallMs - ts
        val remainingTtl = ttl - queueAge
        val remainingSeconds = seconds - queueAge / 1_000L
        if (queueAge >= 5_000L || remainingTtl <= 0L || remainingSeconds <= 0L) {
            return finish(clearPilot(obj))
        }
        obj.put("tl_ttl_ms", remainingTtl)
        obj.put("tl_s", remainingSeconds)
        return finish(obj)
    }

    fun finish(obj: JSONObject): String {
        val original = obj.toString()
        if (bytes(original) <= MAX_FRAME_BYTES) return original

        // These three strings are duplicated by the existing FFE2 bitmap path.
        // Never mutate the caller's snapshot while reducing its wire projection.
        val compact = JSONObject(original)
        compact.remove("road")
        compact.remove("next_road")
        compact.remove("msg")
        val compactText = compact.toString()
        if (bytes(compactText) <= MAX_FRAME_BYTES) return compactText

        // A navigation snapshot with unbounded numbers/arrays cannot be sent.
        // Send only the independent lamp channel. Absence of nav_active and road
        // is deliberate: the receiver treats this as a heartbeat and preserves
        // its actual navigation state instead of inventing a navigation session.
        val sourceIsPilot = obj.integralLong("tl_src") == 2L
        val direction = obj.integralLong("tl_dir")?.takeIf { it in 1L..4L }
        val seconds = obj.integralLong("tl_s")?.takeIf { it in 1L..900L }
        val status = obj.integralLong("tl_status")?.takeIf { it == 2L || it == 4L || it == 8L }
        val ttl = obj.integralLong("tl_ttl_ms")?.takeIf { it in 1L..5_000L }
        val validPilot = sourceIsPilot && direction != null && seconds != null && status != null && ttl != null
        val bounded = JSONObject()
            .put("status", "traffic_only")
            .put("ts", obj.integralLong("ts") ?: 0L)
            .put("clock", boundedClock(obj.opt("clock") as? String ?: ""))
            .put("tl_src", 2)
            .put("tl_dir", if (sourceIsPilot) direction ?: 0L else 0L)
            .put("tl_s", if (validPilot) seconds else -1L)
            .put("tl_status", if (validPilot) status else -1L)
            .put("tl_ttl_ms", if (validPilot) ttl else 0L)
        copyCruiseChannel(obj, bounded, "cr_spd", "cr_ttl_ms", 0L..2000L, 3000L)
        copyCruiseChannel(obj, bounded, "cr_lim", "cr_lim_ttl_ms", 1L..200L, 5000L)
        if (hasCruiseFields(obj)) bounded.put("status", "cruise_only")
        return bounded.toString()
    }

    private fun hasCruiseFields(obj: JSONObject): Boolean =
        listOf("cr_spd", "cr_ttl_ms", "cr_lim", "cr_lim_ttl_ms").any { obj.has(it) }

    private fun copyCruiseChannel(source: JSONObject, target: JSONObject, valueKey: String,
                                 ttlKey: String, range: LongRange, maxTtl: Long) {
        if (!source.has(valueKey) && !source.has(ttlKey)) return
        val value = source.integralLong(valueKey)
        val ttl = source.integralLong(ttlKey)
        val valid = value != null && value in range && ttl != null && ttl in 1L..maxTtl
        target.put(valueKey, if (valid) value else -1L)
        target.put(ttlKey, if (valid) ttl else 0L)
    }

    private fun ageCruise(obj: JSONObject, nowWallMs: Long) {
        val ts = obj.integralLong("ts")
        val age = if (ts != null && ts > 0L && nowWallMs >= ts) nowWallMs - ts else -1L
        fun ageChannel(valueKey: String, ttlKey: String, range: LongRange, maxTtl: Long) {
            if (!obj.has(valueKey) && !obj.has(ttlKey)) return
            val value = obj.integralLong(valueKey)
            val ttl = obj.integralLong(ttlKey)
            if (age < 0L || age >= maxTtl || value == null || value !in range ||
                ttl == null || ttl !in 1L..maxTtl || age >= ttl) {
                obj.put(valueKey, -1).put(ttlKey, 0)
            } else {
                obj.put(ttlKey, ttl - age)
            }
        }
        ageChannel("cr_spd", "cr_ttl_ms", 0L..2000L, 3000L)
        ageChannel("cr_lim", "cr_lim_ttl_ms", 1L..200L, 5000L)
    }

    private fun boundedClock(value: String): String {
        val codePoints = value.codePointCount(0, value.length)
        return if (codePoints <= 16) value else value.substring(0, value.offsetByCodePoints(0, 16))
    }

    private fun clearPilot(obj: JSONObject): JSONObject {
        val direction = obj.integralLong("tl_dir")?.takeIf { it in 1L..4L } ?: 0L
        obj.put("tl_src", 2)
        obj.put("tl_dir", direction)
        obj.put("tl_s", -1)
        obj.put("tl_status", -1)
        obj.put("tl_ttl_ms", 0)
        if (!obj.has("nav_active") && !obj.has("road")) obj.put("status", "traffic_only")
        return obj
    }

    private fun JSONObject.integralLong(key: String): Long? = when (val value = opt(key)) {
        is Int -> value.toLong()
        is Long -> value
        else -> null
    }

    private fun bytes(value: String): Int = value.toByteArray(Charsets.UTF_8).size
}
