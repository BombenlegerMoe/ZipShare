package dev.zipshare

import dev.zipshare.data.model.LinkFormat
import dev.zipshare.data.prefs.AppSettings
import dev.zipshare.data.prefs.decodeSettings
import dev.zipshare.data.prefs.mergeImported
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Nothing but the user's own switch may turn the app lock off. */
class SettingsLockTest {

    @Test
    fun `unreadable settings come up locked`() {
        listOf("", "{broken", "[1]").forEach { assertTrue(it, decodeSettings(it).appLockEnabled) }
    }

    @Test
    fun `a value from a newer version costs only that value`() {
        val s = decodeSettings("""{"appLockEnabled":true,"linkFormat":"HOLOGRAM","recentCount":7}""")
        assertTrue(s.appLockEnabled)
        assertEquals(LinkFormat.PLAIN, s.linkFormat)
        assertEquals(7, s.recentCount)
        assertFalse(decodeSettings("""{"linkFormat":"HOLOGRAM"}""").appLockEnabled)
    }

    @Test
    fun `an import cannot switch off or loosen a lock that is on`() {
        val on = AppSettings(appLockEnabled = true, lockTimeoutSeconds = 30)
        val merged = mergeImported(on, AppSettings(appLockEnabled = false, lockTimeoutSeconds = 3600))
        assertTrue(merged.appLockEnabled)
        assertEquals(30, merged.lockTimeoutSeconds)
    }

    @Test
    fun `an import can switch the lock on`() {
        val merged = mergeImported(AppSettings(), AppSettings(appLockEnabled = true, lockTimeoutSeconds = 5))
        assertTrue(merged.appLockEnabled)
        assertEquals(5, merged.lockTimeoutSeconds)
    }
}
