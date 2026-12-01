package dev.zipshare

import dev.zipshare.data.net.ZFile
import dev.zipshare.data.net.ZThumbnail
import dev.zipshare.data.net.hasVisualPreview
import dev.zipshare.data.net.viewerUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** A preview of media without a thumbnail would download the whole file, only to show nothing. */
class PreviewTest {

    private fun file(type: String, thumb: String? = null) =
        ZFile(id = "f", name = "n", type = type, thumbnail = thumb?.let { ZThumbnail(path = it) })

    @Test
    fun `media without a thumbnail has no preview`() {
        listOf("video/mp4", "audio/mpeg", "application/zip").forEach {
            assertFalse(it, file(it).hasVisualPreview())
            assertEquals(it, "", file(it).viewerUrl("https://x"))
        }
    }

    @Test
    fun `images and thumbnails do`() {
        assertTrue(file("image/png").hasVisualPreview())
        assertEquals("https://x/api/user/files/f/raw", file("image/png", "t").viewerUrl("https://x"))
        assertTrue(file("video/mp4", "t").hasVisualPreview())
        assertEquals("https://x/api/user/files/t/raw", file("video/mp4", "t").viewerUrl("https://x"))
    }
}
