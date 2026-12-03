package io.zer0.muse.ui.chat

import android.net.Uri
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class VisualAttachmentPickerTest {
    @Test
    fun `document fallback results keep order and detect overflow without accepting other schemes`() {
        val first = Uri.parse("content://test.picker/first")
        val second = Uri.parse("content://test.picker/second")
        val third = Uri.parse("content://test.picker/third")
        val fourth = Uri.parse("content://test.picker/fourth")
        val wrongScheme = Uri.parse("file:///not-granted.jpg")

        val selected = visualAttachmentUris(listOf(first, wrongScheme, second, first, third, fourth), maxItems = 2)

        assertEquals(listOf(first, second, third), selected)
        assertTrue(selected.size > 2)
        assertEquals(listOf(first, second), selected.take(2))
    }

    @Test
    fun `returning to the same chat does not revive a request from an earlier selection`() {
        val guard = SessionSwitchGuard()
        fun recipient() = "owner/${guard.currentToken()}/chat-a"
        val request = VisualAttachmentRequest(recipient(), asOcr = true)
        assertTrue(request.belongsTo(recipient()))
        assertTrue(request.asOcr)
        assertFalse(request.belongsTo(null))

        guard.begin()
        guard.begin()
        assertFalse(request.belongsTo(recipient()))
    }
}
