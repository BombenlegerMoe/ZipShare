package dev.zipshare

import dev.zipshare.data.net.NO_VIEW_LIMIT
import dev.zipshare.data.net.ZFile
import dev.zipshare.data.net.viewLimit
import dev.zipshare.data.net.viewLimitPatch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** 0 must never be sent: before Zipline 4.8 the server's cleanup deleted a file with that limit. */
class ViewLimitTest {

    private fun file(maxViews: Int?) = ZFile(id = "f", name = "n", maxViews = maxViews)

    @Test
    fun `clearing the field removes the limit without sending 0`() {
        assertEquals(NO_VIEW_LIMIT, file(5).viewLimitPatch(""))
        assertEquals(NO_VIEW_LIMIT, file(5).viewLimitPatch("0"))
    }

    @Test
    fun `a removed limit reads as none`() {
        assertNull(file(NO_VIEW_LIMIT).viewLimit())
        assertNull(file(0).viewLimit())
        assertEquals(5, file(5).viewLimit())
    }

    @Test
    fun `an unchanged limit is not sent`() {
        assertNull(file(5).viewLimitPatch("5"))
        assertNull(file(null).viewLimitPatch(""))
        assertEquals(7, file(5).viewLimitPatch("7"))
    }
}
