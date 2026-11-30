package dev.zipshare

import androidx.biometric.BiometricManager.Authenticators.BIOMETRIC_STRONG
import androidx.biometric.BiometricManager.Authenticators.BIOMETRIC_WEAK
import androidx.biometric.BiometricManager.Authenticators.DEVICE_CREDENTIAL
import dev.zipshare.security.Biometrics
import org.junit.Assert.assertEquals
import org.junit.Test

/** androidx.biometric rejects STRONG + DEVICE_CREDENTIAL on API 28 and 29, so the lock never engaged. */
class LockAuthenticatorsTest {

    @Test
    fun `android 9 and 10 use the combination they support`() {
        listOf(28, 29).forEach {
            assertEquals(BIOMETRIC_WEAK or DEVICE_CREDENTIAL, Biometrics.lockAuthenticators(it))
        }
    }

    @Test
    fun `every other version keeps strong biometrics`() {
        listOf(26, 27, 30, 35, 36).forEach {
            assertEquals(BIOMETRIC_STRONG or DEVICE_CREDENTIAL, Biometrics.lockAuthenticators(it))
        }
    }
}
