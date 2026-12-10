package com.example.myapplication

/** Battery exemption never substitutes for Android location permission. */
object CruiseRecoveryPolicy {
    fun canRestoreAfterSystemRestart(
        systemRestart: Boolean,
        enabled: Boolean,
        hasFineLocation: Boolean,
        hasBackgroundLocation: Boolean,
        apiLevel: Int
    ): Boolean = systemRestart && enabled && hasFineLocation &&
        (apiLevel < 29 || hasBackgroundLocation)
}
