package dev.zipshare

import dev.zipshare.data.model.Profile
import dev.zipshare.data.net.profileProblem
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/** OkHttp throws on these from places no caller can catch; saving one crashed the app on every start. */
class ProfileProblemTest {

    private fun profile(token: String = "abc.DEF-123_=", pin: String? = null) =
        Profile(label = "l", baseUrl = "https://zip.example.com", token = token, pinnedSpkiSha256 = pin)

    private val pin = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA="

    @Test
    fun `usable profiles pass`() {
        assertNull(profileProblem(profile()))
        assertNull(profileProblem(profile(pin = pin)))
        assertNull(profileProblem(profile(pin = "sha256/$pin, sha256/$pin")))
    }

    @Test
    fun `a malformed pin is reported instead of thrown`() {
        assertNotNull(profileProblem(profile(pin = "AA:BB:CC:DD")))
        assertNotNull(profileProblem(profile(pin = "sha256/$pin, nope!")))
    }

    @Test
    fun `a token that cannot go into a header is reported`() {
        listOf("tok\u00e4", "tok\u200b", "Bearer tok", "tok\n").forEach {
            assertNotNull(it, profileProblem(profile(token = it)))
        }
    }
}
