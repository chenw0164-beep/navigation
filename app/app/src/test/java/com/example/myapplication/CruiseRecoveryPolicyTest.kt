package com.example.myapplication

import org.junit.Assert.*
import org.junit.Test

class CruiseRecoveryPolicyTest {
    @Test fun foregroundOnlyGrantCannotRestoreOnModernAndroid() {
        assertFalse(CruiseRecoveryPolicy.canRestoreAfterSystemRestart(true, true, true, false, 29))
        assertFalse(CruiseRecoveryPolicy.canRestoreAfterSystemRestart(true, true, true, false, 34))
        assertFalse(CruiseRecoveryPolicy.canRestoreAfterSystemRestart(true, true, true, false, 37))
    }

    @Test fun preciseAndBackgroundGrantPermitSystemRestore() {
        assertTrue(CruiseRecoveryPolicy.canRestoreAfterSystemRestart(true, true, true, true, 29))
        assertTrue(CruiseRecoveryPolicy.canRestoreAfterSystemRestart(true, true, true, true, 37))
    }

    @Test fun backgroundGrantDoesNotSubstitutePreciseLocation() {
        assertFalse(CruiseRecoveryPolicy.canRestoreAfterSystemRestart(true, true, false, true, 37))
    }

    @Test fun userDisabledCruiseMustStayDisabled() {
        assertFalse(CruiseRecoveryPolicy.canRestoreAfterSystemRestart(true, false, true, true, 37))
    }

    @Test fun ordinaryBackgroundIntentCannotUseStickyException() {
        assertFalse(CruiseRecoveryPolicy.canRestoreAfterSystemRestart(false, true, true, true, 37))
    }

    @Test fun preAndroid10FineGrantIncludesBackgroundAccess() {
        assertTrue(CruiseRecoveryPolicy.canRestoreAfterSystemRestart(true, true, true, false, 28))
        assertFalse(CruiseRecoveryPolicy.canRestoreAfterSystemRestart(true, true, false, false, 28))
    }
}
