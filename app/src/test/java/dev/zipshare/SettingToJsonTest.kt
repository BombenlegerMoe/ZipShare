package dev.zipshare

import dev.zipshare.ui.admin.SettingEntry
import dev.zipshare.ui.admin.SettingKind
import dev.zipshare.ui.admin.toJson
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Test

/** Zipline answers an empty webhook address with an error; unset is null. */
class SettingToJsonTest {

    private fun entry(key: String, current: String, kind: SettingKind = SettingKind.TEXT) =
        SettingEntry(key, "g", "l", kind, original = "x", current = current, tampered = false)

    @Test
    fun `clearing a setting that may be unset sends null`() {
        assertEquals(JsonNull, entry("discordWebhookUrl", " ").toJson())
        assertEquals(JsonNull, entry("ratelimitWindow", "", SettingKind.NUMBER).toJson())
    }

    @Test
    fun `any other text stays a text`() {
        assertEquals(JsonPrimitive(""), entry("filesRandomWordsSeparator", "").toJson())
        assertEquals(JsonPrimitive("https://x"), entry("discordWebhookUrl", "https://x").toJson())
    }
}
