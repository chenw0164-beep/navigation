package com.example.myapplication

import android.app.KeyguardManager
import android.content.Context
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import java.io.File
import java.io.FileOutputStream
import org.json.JSONObject

/** User-started private counters only. The existing service loop samples these.
 * There is no timer, location request, permission request, network, or wake lock.
 */
object LockDiagnostics {
    private const val WINDOW_MS = 100_000L
    private const val SAMPLE_MS = 1_000L
    private const val MAX_BYTES = 131_072L
    private const val FILE_NAME = "lock-diagnostics.jsonl"
    private var app: Context? = null
    private var recording = false
    private var began = 0L
    private var sampled = -1L
    private var loops = 0L
    private var workerTicks = 0L
    private var gpsCallbacks = 0L
    private var gpsFresh = false
    private var pilotBroadcasts = 0L
    private var gattCalls = 0L
    private var gattAccepted = 0L
    private var gattRejected = 0L
    private var gattCallbackOk = 0L
    private var gattCallbackError = 0L

    @Synchronized fun start(context: Context): Boolean {
        app = context.applicationContext
        recording = false
        began = SystemClock.elapsedRealtime()
        sampled = -1L
        loops = 0; workerTicks = 0; gpsCallbacks = 0; gpsFresh = false
        pilotBroadcasts = 0; gattCalls = 0; gattAccepted = 0; gattRejected = 0
        gattCallbackOk = 0; gattCallbackError = 0
        return try {
            val header = base("start", began)
                .put("version", "1.2.3-diagnostic")
                .put("window_ms", WINDOW_MS)
                .put("sample_interval_ms", SAMPLE_MS)
                .put("gatt_accepted_meaning", "Android API accepted; not receiver delivery ACK")
            FileOutputStream(file(context), false).use { stream ->
                stream.write((header.toString() + "\n").toByteArray(Charsets.UTF_8))
                stream.fd.sync()
            }
            recording = true
            true
        } catch (_: Exception) { false }
    }

    private fun file(context: Context): File = File(context.filesDir, FILE_NAME)

    private fun inWindow(): Boolean = recording && SystemClock.elapsedRealtime() - began < WINDOW_MS

    private fun base(event: String, now: Long): JSONObject = JSONObject()
        .put("event", event)
        .put("elapsed_ms", now)
        .put("since_start_ms", now - began)
        .put("pid", Process.myPid())

    private fun counters(event: String, now: Long): JSONObject = base(event, now)
        .put("service_loop_ticks", loops)
        .put("ble_worker_ticks", workerTicks)
        .put("gps_nonmock_callbacks", gpsCallbacks)
        .put("pilot_signature_broadcasts", pilotBroadcasts)
        .put("gatt_calls", gattCalls)
        .put("gatt_api_accepted", gattAccepted)
        .put("gatt_api_rejected", gattRejected)
        .put("gatt_callback_success", gattCallbackOk)
        .put("gatt_callback_error", gattCallbackError)

    private fun append(record: JSONObject) {
        val context = app ?: return
        try {
            val destination = file(context)
            val bytes = (record.toString() + "\n").toByteArray(Charsets.UTF_8)
            if (destination.length() + bytes.size > MAX_BYTES) {
                recording = false
                return
            }
            FileOutputStream(destination, true).use { stream ->
                stream.write(bytes)
                stream.fd.sync()
            }
        } catch (_: Exception) { recording = false }
    }

    @Synchronized fun onGpsCallback() {
        if (inWindow()) gpsCallbacks++
    }

    @Synchronized fun onGpsFreshness(fresh: Boolean) {
        if (recording) gpsFresh = fresh
    }

    @Synchronized fun onPilotBroadcast() {
        if (inWindow()) pilotBroadcasts++
    }

    @Synchronized fun onBleWorkerTick() {
        if (inWindow()) workerTicks++
    }

    @Synchronized fun onGattResult(accepted: Boolean) {
        if (!inWindow()) return
        gattCalls++
        if (accepted) gattAccepted++ else gattRejected++
    }

    @Synchronized fun onGattCallback(success: Boolean) {
        if (!inWindow()) return
        if (success) gattCallbackOk++ else gattCallbackError++
    }

    @Synchronized fun onServiceTick(context: Context, bleConnected: Boolean,
                                   wakeLockHeld: Boolean, locationForeground: Boolean) {
        if (!recording) return
        val now = SystemClock.elapsedRealtime()
        if (now - began >= WINDOW_MS) {
            append(counters("end", now).put("reason", "window_elapsed"))
            recording = false
            return
        }
        loops++
        if (sampled >= 0 && now - sampled < SAMPLE_MS) return
        sampled = now
        val record = counters("sample", now)
            .put("ble_connected", bleConnected)
            .put("gps_fresh", gpsFresh)
            .put("location_foreground", locationForeground)
            .put("wake_lock_held", wakeLockHeld)
        try {
            val power = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
            val keyguard = context.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
            record.put("interactive", power?.isInteractive ?: JSONObject.NULL)
                .put("keyguard_locked", keyguard?.isKeyguardLocked ?: JSONObject.NULL)
                .put("device_idle", power?.isDeviceIdleMode ?: JSONObject.NULL)
                .put("battery_exempt", power?.isIgnoringBatteryOptimizations(context.packageName) ?: JSONObject.NULL)
        } catch (_: Exception) { record.put("power_state_unavailable", true) }
        append(record)
    }

    @Synchronized fun onServiceDestroyed() {
        if (!recording) return
        append(counters("end", SystemClock.elapsedRealtime()).put("reason", "service_destroyed"))
        recording = false
    }

    /** Export occurs only after the user taps Copy; never uploads anything. */
    @Synchronized fun copyText(context: Context): String? {
        return try {
            val stored = file(context)
            if (!stored.isFile || stored.length() > MAX_BYTES) return null
            val now = SystemClock.elapsedRealtime()
            if (recording && now - began >= WINDOW_MS) {
                append(counters("end", now).put("reason", "copied_after_window"))
                recording = false
            }
            stored.readText(Charsets.UTF_8) + base("copy_status", now)
                .put("recording_in_this_process", recording)
                .put("note", "A missing end plus a changed pid can indicate process recreation; a time gap alone does not prove host suspension.")
                .toString() + "\n"
        } catch (_: Exception) { null }
    }
}
