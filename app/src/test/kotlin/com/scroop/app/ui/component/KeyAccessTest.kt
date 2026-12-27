package com.scroop.app.ui.component

import androidx.biometric.BiometricManager
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class KeyAccessTest {
    @Test
    fun `only a device without a lock skips authentication`() {
        assertTrue(hasNoDeviceLock(BiometricManager.BIOMETRIC_ERROR_NONE_ENROLLED))
        assertTrue(hasNoDeviceLock(BiometricManager.BIOMETRIC_ERROR_NO_HARDWARE))
        for (result in listOf(
            BiometricManager.BIOMETRIC_SUCCESS,
            BiometricManager.BIOMETRIC_ERROR_UNSUPPORTED,
            BiometricManager.BIOMETRIC_ERROR_HW_UNAVAILABLE,
            BiometricManager.BIOMETRIC_ERROR_SECURITY_UPDATE_REQUIRED,
            BiometricManager.BIOMETRIC_STATUS_UNKNOWN
        )) assertFalse("$result", hasNoDeviceLock(result))
    }
}
