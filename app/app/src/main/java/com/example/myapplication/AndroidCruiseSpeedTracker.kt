package com.example.myapplication

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.core.content.ContextCompat

/**
 * Own GPS subscription for cruising, independent of AMap navigation/simulation.
 * The service owner must enter an authorized location foreground-service state
 * before start(), and call stop() when that foreground lifecycle ends.
 */
class AndroidCruiseSpeedTracker(
    context: Context,
    private val onStatus: (String) -> Unit,
    private val onChange: () -> Unit
) {
    private val appContext = context.applicationContext
    private val manager = appContext.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
    private val handler = Handler(Looper.getMainLooper())
    private val policy = CruiseSpeedPolicy()
    private var wanted = false
    private var lastStatus = "巡航车速未启用"
    @Volatile var isRunning: Boolean = false
        private set

    private val listener = object : LocationListener {
        override fun onLocationChanged(location: Location) {
            if (!wanted || !isRunning || location.provider != LocationManager.GPS_PROVIDER) return
            val now = SystemClock.elapsedRealtime()
            val sampleNanos = location.elapsedRealtimeNanos
            val sampleMs = if (sampleNanos > 0L) sampleNanos / 1_000_000L else 0L
            val mock = if (Build.VERSION.SDK_INT >= 31) location.isMock else {
                @Suppress("DEPRECATION")
                location.isFromMockProvider
            }
            val accuracy = if (location.hasAccuracy()) location.accuracy.toDouble() else null
            val speed = if (location.hasSpeed()) location.speed.toDouble() else null
            val speedAccuracy = if (Build.VERSION.SDK_INT >= 26 && location.hasSpeedAccuracy()) {
                location.speedAccuracyMetersPerSecond.toDouble()
            } else null
            if (!mock) LockDiagnostics.onGpsCallback()
            if (policy.accept(sampleMs, speed, accuracy, speedAccuracy, mock, now)) {
                publish(if (policy.current(now) != null) "实时GPS车速" else "GPS车速数据无效")
                onChange()
            }
        }

        override fun onProviderDisabled(provider: String) {
            if (provider != LocationManager.GPS_PROVIDER || !wanted) return
            policy.clear()
            publish("系统GPS已关闭")
            onChange()
        }

        override fun onProviderEnabled(provider: String) {
            if (provider != LocationManager.GPS_PROVIDER || !wanted) return
            publish("等待GPS车速")
            onChange()
        }

        @Deprecated("Legacy Android callback")
        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) = Unit
    }

    fun start() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            handler.post { start() }
            return
        }
        wanted = true
        if (!hasPermission()) {
            clearSubscription()
            publish("巡航需要精确定位权限")
            onChange()
            return
        }
        if (manager == null || !manager.allProviders.contains(LocationManager.GPS_PROVIDER)) {
            clearSubscription()
            publish("设备不支持GPS定位")
            onChange()
            return
        }
        if (isRunning) {
            current()
            return
        }
        try {
            subscribe()
            isRunning = true
            publish(if (manager.isProviderEnabled(LocationManager.GPS_PROVIDER)) "等待GPS车速" else "系统GPS已关闭")
            onChange()
        } catch (_: SecurityException) {
            clearSubscription()
            publish("巡航定位权限不可用")
            onChange()
        } catch (_: IllegalArgumentException) {
            clearSubscription()
            publish("设备GPS服务不可用")
            onChange()
        }
    }

    @SuppressLint("MissingPermission")
    private fun subscribe() {
        // Never use a last-known location: it may predate this trip by hours.
        manager?.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, listener, Looper.getMainLooper())
    }

    fun current(): CruiseSpeedReading? {
        if (!wanted || !isRunning) return null
        if (!hasPermission()) {
            policy.clear()
            publish("巡航需要精确定位权限")
            return null
        }
        try {
            if (manager?.isProviderEnabled(LocationManager.GPS_PROVIDER) != true) {
                policy.clear()
                publish("系统GPS已关闭")
                return null
            }
        } catch (_: SecurityException) {
            policy.clear()
            publish("巡航定位权限不可用")
            return null
        }
        val reading = policy.current(SystemClock.elapsedRealtime())
        if (reading == null && lastStatus == "实时GPS车速") publish("GPS车速数据已过期")
        return reading
    }

    fun stop() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            handler.post { stop() }
            return
        }
        wanted = false
        clearSubscription()
        publish("巡航车速未启用")
        onChange()
    }

    private fun clearSubscription() {
        if (isRunning) {
            try { manager?.removeUpdates(listener) } catch (_: Exception) { }
        }
        isRunning = false
        policy.clear()
    }

    private fun hasPermission(): Boolean = ContextCompat.checkSelfPermission(
        appContext, Manifest.permission.ACCESS_FINE_LOCATION
    ) == PackageManager.PERMISSION_GRANTED

    private fun publish(status: String) {
        if (status == lastStatus) return
        lastStatus = status
        onStatus(status)
    }
}
