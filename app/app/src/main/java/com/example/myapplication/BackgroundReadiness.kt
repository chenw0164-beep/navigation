package com.example.myapplication

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import android.os.Build
import android.os.PowerManager
import androidx.core.content.ContextCompat

data class BackgroundReadiness(
    val batteryExempt: Boolean = false,
    val pilotInstalled: Boolean = false,
    val pilotBatteryExempt: Boolean = false,
    val preciseLocation: Boolean = false,
    val backgroundLocation: Boolean = false,
    val gpsEnabled: Boolean = false,
    val separateBackgroundPermission: Boolean = Build.VERSION.SDK_INT >= 29
) {
    companion object {
        fun read(context: Context): BackgroundReadiness {
            val power = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
            val location = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
            fun granted(permission: String) = ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED
            fun exempt(packageName: String) = try { power?.isIgnoringBatteryOptimizations(packageName) == true } catch (_: Exception) { false }
            val pilot = try {
                @Suppress("DEPRECATION")
                context.packageManager.getApplicationInfo(NaviRelayService.TRAFFIC_PILOT_PACKAGE, 0)
                true
            } catch (_: PackageManager.NameNotFoundException) { false }
            return BackgroundReadiness(
                batteryExempt = exempt(context.packageName),
                pilotInstalled = pilot,
                pilotBatteryExempt = pilot && exempt(NaviRelayService.TRAFFIC_PILOT_PACKAGE),
                preciseLocation = granted(Manifest.permission.ACCESS_FINE_LOCATION),
                backgroundLocation = Build.VERSION.SDK_INT < 29 || granted(Manifest.permission.ACCESS_BACKGROUND_LOCATION),
                gpsEnabled = try { location?.isProviderEnabled(LocationManager.GPS_PROVIDER) == true } catch (_: Exception) { false }
            )
        }
    }
}
