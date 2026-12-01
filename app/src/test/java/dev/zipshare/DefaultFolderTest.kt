package dev.zipshare

import dev.zipshare.data.model.UploadOptions
import dev.zipshare.data.prefs.AppSettings
import dev.zipshare.data.prefs.mergeImported
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** A folder id means something on one server only; on any other the upload fails with E4001. */
class DefaultFolderTest {

    private val onA = AppSettings().withDefaults(UploadOptions(folderId = "f"), "A")

    @Test
    fun `the default folder is used on its own server only`() {
        assertEquals("f", onA.defaultsFor("A").folderId)
        assertNull(onA.defaultsFor("B").folderId)
    }

    @Test
    fun `a folder saved before servers were recorded still applies everywhere`() {
        assertEquals("f", AppSettings(defaultOptions = UploadOptions(folderId = "f")).defaultsFor("B").folderId)
    }

    @Test
    fun `changing another default keeps the folder's server`() {
        val changed = onA.withDefaults(onA.defaultOptions.copy(maxViews = 3), "B")
        assertEquals("f", changed.defaultsFor("A").folderId)
        assertNull(changed.defaultsFor("B").folderId)
    }

    @Test
    fun `a missing folder clears the default only where it is the default`() {
        assertNull(onA.withoutFolder("A", "f").defaultOptions.folderId)
        assertEquals("another server", onA, onA.withoutFolder("B", "f"))
        assertEquals("another folder", onA, onA.withoutFolder("A", "picked"))
        assertEquals("no folder", onA, onA.withoutFolder("A", null))
    }

    @Test
    fun `an import forgets a server this device does not know`() {
        assertEquals("A", mergeImported(AppSettings(), onA, setOf("A")).defaultFolderServer)
        assertNull(mergeImported(AppSettings(), onA, setOf("B")).defaultFolderServer)
    }
}
