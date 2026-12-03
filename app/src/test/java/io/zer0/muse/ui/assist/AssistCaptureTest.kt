package io.zer0.muse.ui.assist

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AssistCaptureTest {
    private val screen = AssistSnapshot(visibleText = "屏幕文字")

    @Test
    fun `image before text waits for the focused window`() {
        val capture = AssistCapture<String>(expectText = true, expectImage = true)
        capture.acceptImage("screen image")
        assertNull(capture.takeResult())

        capture.acceptText(screen, allowImage = true)
        assertEquals(AssistCapture.Result(screen, "screen image"), capture.takeResult())
        assertNull(capture.takeResult())
    }

    @Test
    fun `text before image falls back on timeout`() {
        val capture = AssistCapture<String>(expectText = true, expectImage = true)
        capture.acceptText(screen, allowImage = true)
        assertNull(capture.takeResult())

        assertEquals(AssistCapture.Result<String>(screen, null), capture.takeResult(timedOut = true))
        capture.acceptImage("late image")
        assertNull(capture.takeResult())
    }

    @Test
    fun `a protected window discards a buffered screenshot`() {
        val capture = AssistCapture<String>(expectText = true, expectImage = true)
        capture.acceptImage("screen image")
        capture.acceptText(screen, allowImage = false)

        assertEquals(AssistCapture.Result<String>(screen, null), capture.takeResult())
    }

    @Test
    fun `no readable structure never yields an image`() {
        val capture = AssistCapture<String>(expectText = true, expectImage = true)
        capture.acceptImage("screen image")

        assertEquals(AssistCapture.Result<String>(AssistSnapshot(), null), capture.takeResult(timedOut = true))
    }

    @Test
    fun `system denial of screenshot completes with text`() {
        val capture = AssistCapture<String>(expectText = true, expectImage = true)
        capture.acceptText(screen, allowImage = true)
        capture.acceptImage(null)

        assertEquals(AssistCapture.Result<String>(screen, null), capture.takeResult())
    }
}
