package dev.zipshare

import dev.zipshare.data.mergeLoaded
import dev.zipshare.data.model.Profile
import dev.zipshare.data.prefs.isPermanentLoss
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** A server added while the saved list was unreadable must neither vanish nor replace that list. */
class ProfileLoadTest {

    private fun profile(id: String, label: String = id) =
        Profile(id = id, label = label, baseUrl = "https://$id", token = "t")

    @Test
    fun `servers added before the list could be read join the saved ones`() {
        assertEquals(
            listOf(profile("a"), profile("b"), profile("new")),
            mergeLoaded(listOf(profile("a"), profile("b")), listOf(profile("new"))),
        )
        assertEquals(
            listOf(profile("a", "edited")),
            mergeLoaded(listOf(profile("a")), listOf(profile("a", "edited"))),
        )
    }

    @Test
    fun `a list that cannot be decoded is permanent, so it is not retried for ever`() {
        val e = runCatching { Json.decodeFromString<List<Profile>>("[{broken") }.exceptionOrNull()!!
        assertTrue(isPermanentLoss(e))
    }
}
