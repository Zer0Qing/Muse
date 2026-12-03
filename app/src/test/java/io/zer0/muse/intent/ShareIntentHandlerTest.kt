package io.zer0.muse.intent

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import io.mockk.every
import io.mockk.mockk
import io.zer0.muse.data.assistant.AssistantCardExporter
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * v2.x: ShareIntentHandler 角色包接收分支测试。
 *
 * 覆盖: VIEW + application/x-muse-assistant → ImportAssistantCard;
 * 其他 mime 不误触发; 既有 ACTION_SEND 文本路径回归不受影响。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class ShareIntentHandlerTest {

    private val context = mockk<Context>(relaxed = true)

    @Test
    fun `view intent with pack mime returns ImportAssistantCard`() = runBlocking {
        val intent = mockk<Intent>(relaxed = true)
        val uri = mockk<Uri>(relaxed = true)
        every { intent.action } returns Intent.ACTION_VIEW
        every { intent.data } returns uri
        every { intent.type } returns AssistantCardExporter.MIME_TYPE

        val result = ShareIntentHandler(context).handle(intent)

        assertTrue("应返回 ImportAssistantCard,实际: $result", result is ShareIntentHandler.ShareResult.ImportAssistantCard)
        assertEquals(
            uri,
            (result as ShareIntentHandler.ShareResult.ImportAssistantCard).uri,
        )
    }

    @Test
    fun `view intent with unrelated mime is not treated as card import`() = runBlocking {
        val intent = mockk<Intent>(relaxed = true)
        val uri = mockk<Uri>(relaxed = true)
        every { intent.action } returns Intent.ACTION_VIEW
        every { intent.data } returns uri
        every { intent.type } returns "application/pdf"

        val result = ShareIntentHandler(context).handle(intent)

        assertTrue("非角色包 mime 不应触发导入,实际: $result", result !is ShareIntentHandler.ShareResult.ImportAssistantCard)
    }

    @Test
    fun `send text path still prefills (regression)`() = runBlocking {
        val intent = Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_TEXT, "分享的文本")

        val result = ShareIntentHandler(context).handle(intent)

        assertTrue("应走预填路径,实际: $result", result is ShareIntentHandler.ShareResult.PrefillText)
        assertEquals("分享的文本", (result as ShareIntentHandler.ShareResult.PrefillText).text)
    }

    @Test
    fun sharedFilesRetainTheCaptionAndDeduplicateUriSources() = runBlocking {
        val first = Uri.parse("content://muse-fixture/share/one")
        val second = Uri.parse("content://muse-fixture/share/two")
        val clipOnly = Uri.parse("content://muse-fixture/share/three")
        val intent = Intent(Intent.ACTION_SEND_MULTIPLE)
            .putParcelableArrayListExtra(Intent.EXTRA_STREAM, arrayListOf(first, second))
            .putExtra(Intent.EXTRA_TEXT, "Read together")
            .apply {
                clipData = ClipData.newRawUri("Shared files", first).apply {
                    addItem(ClipData.Item(clipOnly))
                }
            }

        assertEquals(
            ShareIntentHandler.ShareResult.PrefillFiles("Read together", listOf(first, second, clipOnly)),
            ShareIntentHandler(context).handle(intent),
        )
    }
}
