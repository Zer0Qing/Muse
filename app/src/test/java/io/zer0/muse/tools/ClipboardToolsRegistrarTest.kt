package io.zer0.muse.tools

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class ClipboardToolsRegistrarTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val clipboard: ClipboardManager get() = checkNotNull(context.getSystemService(ClipboardManager::class.java))
    private val execution = ToolExecutionContext(
        scope = "main",
        spaceId = "default",
        sessionId = "chat",
        allowsForegroundClipboard = true,
    )

    @Test
    fun register_registersClipboardTools() {
        val registry = ToolRegistry(context)
        ClipboardToolsRegistrar(context, registry)
        val names = registry.listTools().map { it.name }
        assertTrue("clipboard_read" in names)
        assertTrue("clipboard_write" in names)
    }

    @Test
    fun execute_clipboardWriteReadRoundTrip() = runBlocking {
        val registry = ToolRegistry(context)
        ClipboardToolsRegistrar(context, registry, ForegroundClipboard(context) { true })
        val write = registry.execute("clipboard_write", mapOf("text" to "muse-test-clipboard"), execution)
        assertFalse(write.isError)

        val read = registry.execute("clipboard_read", emptyMap(), execution)
        assertFalse(read.isError)
        assertTrue(read.content.contains("muse-test-clipboard"))
        assertTrue(read.details["hasText"] == true)
        assertTrue(read.details["length"] == 19)
    }

    @Test
    fun `background calls do not read or overwrite a focused app clipboard`() = runBlocking {
        val registry = ToolRegistry(context)
        ClipboardToolsRegistrar(context, registry, ForegroundClipboard(context) { true })
        clipboard.setPrimaryClip(ClipData.newPlainText("previous", "keep"))
        val background = execution.copy(isSubagentContext = true)
        val write = registry.execute("clipboard_write", mapOf("text" to "replace"), background)
        val read = registry.execute("clipboard_read", emptyMap())

        assertEquals("clipboard_not_foreground", write.details["errorType"])
        assertEquals("clipboard_not_foreground", read.details["errorType"])
        assertEquals("keep", clipboard.primaryClip?.getItemAt(0)?.text?.toString())
    }

    @Test
    fun `empty focused clipboard and losing focus return different results`() = runBlocking {
        val registry = ToolRegistry(context)
        var focused = true
        ClipboardToolsRegistrar(context, registry, ForegroundClipboard(context) { focused })
        clipboard.clearPrimaryClip()
        val empty = registry.execute("clipboard_read", emptyMap(), execution)
        assertFalse(empty.isError)
        assertEquals(false, empty.details["hasText"])

        focused = false
        val unavailable = registry.execute("clipboard_read", emptyMap(), execution)
        assertTrue(unavailable.isError)
        assertEquals("clipboard_not_foreground", unavailable.details["errorType"])
    }

    @Test
    fun `URI clips are not dereferenced and sensitive text is not read`() = runBlocking {
        val registry = ToolRegistry(context)
        ClipboardToolsRegistrar(context, registry, ForegroundClipboard(context) { true })
        clipboard.setPrimaryClip(ClipData.newRawUri("document", Uri.parse("content://example.invalid/secret")))
        val uriClip = registry.execute("clipboard_read", emptyMap(), execution)
        assertEquals("clipboard_non_text", uriClip.details["errorType"])
        assertFalse(uriClip.content.contains("content://"))

        val write = registry.execute(
            "clipboard_write",
            mapOf("text" to "private sample", "sensitive" to "true"),
            execution,
        )
        assertFalse(write.isError)
        assertEquals(true, clipboard.primaryClipDescription?.extras?.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE))
        val sensitive = registry.execute("clipboard_read", emptyMap(), execution)
        assertEquals("clipboard_sensitive", sensitive.details["errorType"])
        assertFalse(sensitive.content.contains("private sample"))
    }

    @Test
    fun `oversized writes leave the previous clipboard in place`() = runBlocking {
        val registry = ToolRegistry(context)
        ClipboardToolsRegistrar(context, registry, ForegroundClipboard(context) { true })
        clipboard.setPrimaryClip(ClipData.newPlainText("previous", "keep"))
        val write = registry.execute(
            "clipboard_write",
            mapOf("text" to "x".repeat(ForegroundClipboard.MAX_TEXT_LENGTH + 1)),
            execution,
        )
        assertEquals("clipboard_too_long", write.details["errorType"])
        assertEquals("keep", clipboard.primaryClip?.getItemAt(0)?.text?.toString())
    }
}
