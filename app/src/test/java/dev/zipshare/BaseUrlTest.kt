package dev.zipshare

import dev.zipshare.data.model.BaseUrl
import dev.zipshare.data.model.Profile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BaseUrlTest {

    @Test
    fun `the scheme may be typed in any case`() {
        listOf("zip.example.com", "https://zip.example.com/", "Https://zip.example.com", "HTTPS://ZIP.example.com").forEach {
            assertEquals(it, "https://zip.example.com/", BaseUrl.parse(it, allowCleartext = false).getOrThrow().toString())
        }
    }

    @Test
    fun `cleartext stays refused in any case`() {
        assertTrue(BaseUrl.parse("HTTP://zip.example.com", allowCleartext = false).isFailure)
    }

    @Test
    fun `only another address makes it another server`() {
        val p = Profile(id = "1", label = "a", baseUrl = "https://x", token = "t")
        assertEquals(p.serverKey, p.copy(label = "b", token = "u", authenticated = false).serverKey)
        assertNotEquals(p.serverKey, p.copy(baseUrl = "https://y").serverKey)
    }
}
