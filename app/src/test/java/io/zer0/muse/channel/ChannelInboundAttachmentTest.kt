package io.zer0.muse.channel

import io.zer0.common.AppJson
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ChannelInboundAttachmentTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun feishuUsesTheOriginalMessageResourceAndSanitizesTheFileName() {
        val message = AppJson.parseToJsonElement(
            """{"message_type":"file","message_id":"om_original","content":"{\"file_key\":\"file_v2_abc\",\"file_name\":\"../notes.txt\"}"}""",
        ).jsonObject
        val attachment = requireNotNull(FeishuInboundAttachment.fromMessage(message))
        val url = feishuMessageResourceUrl("intl", attachment)
        assertEquals("notes.txt", attachment.fileName)
        assertEquals("open.larksuite.com", url.host)
        assertEquals("/open-apis/im/v1/messages/om_original/resources/file_v2_abc", url.encodedPath)
        assertEquals("file", url.queryParameter("type"))
        assertEquals("image", feishuMessageResourceUrl("cn", attachment.copy(kind = "image")).queryParameter("type"))
        val invalid = AppJson.parseToJsonElement(
            """{"message_type":"file","message_id":"../other","content":"{\"file_key\":\"file_v2_abc\"}"}""",
        ).jsonObject
        assertNull(FeishuInboundAttachment.fromMessage(invalid))
    }

    @Test
    fun feishuFetchUsesOnlyTheConfiguredTokenAndClassifiesRetryAndSuccess() = runBlocking {
        val attachment = FeishuInboundAttachment("om_original", "file_v2_abc", "file", "notes.txt")
        var status = 503
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            assertEquals("Bearer test-token", request.header("Authorization"))
            assertEquals("open.feishu.cn", request.url.host)
            assertEquals("om_original", request.url.pathSegments[4])
            Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(status)
                .message("test response")
                .body("Attachment body".toResponseBody("text/plain".toMediaType()))
                .build()
        }.build()
        val fetcher = FeishuAttachmentFetcher(http) { "test-token" }
        val target = File(temporary.root, "notes.txt")
        val config = ChannelConfig("configured-feishu", ChannelPlatform.FEISHU)
        assertEquals(FeishuAttachmentFetch.Retry, fetcher.fetch(config, attachment, target))
        assertFalse(target.exists())
        status = 200
        assertEquals(FeishuAttachmentFetch.Ready(fileName = "notes.txt"), fetcher.fetch(config, attachment, target))
        assertEquals("Attachment body", target.readText())
    }

    @Test
    fun excerptsReadOnlyBoundedTextInsideThePrivateAttachmentDirectory() = runBlocking {
        val directory = temporary.newFolder(CHANNEL_MEDIA_DIRECTORY)
        val text = File(directory, "notes.txt").apply { writeText("x".repeat(4_700)) }
        val binary = File(directory, "notes.mp4").apply { writeText("not an approved text format") }
        val outside = temporary.newFile("outside.txt").apply { writeText("private") }
        val result = readChannelAttachmentExcerpt(temporary.root, text.absolutePath)
        assertEquals(ChannelAttachmentExcerpt.Text("x".repeat(4_096), truncated = true), result)
        assertFalse(result.modelText().contains(text.absolutePath))
        assertTrue(result.modelText().contains("\"truncated\":true"))
        assertEquals(ChannelAttachmentExcerpt.Unsupported, readChannelAttachmentExcerpt(temporary.root, binary.absolutePath))
        assertEquals(ChannelAttachmentExcerpt.Unavailable, readChannelAttachmentExcerpt(temporary.root, outside.absolutePath))
        assertEquals(ChannelAttachmentExcerpt.Unavailable, readChannelAttachmentExcerpt(temporary.root, File(directory, "missing.txt").path))
    }

    @Test
    fun storedFilesKeepTheirNamesAndResolveOnlyAsDirectChildren() {
        val root = temporary.newFolder(CHANNEL_MEDIA_DIRECTORY)
        val feishu = File(root, "11111111-2222-3333-4444-555555555555_会议纪要.docx").apply { writeText("document") }
        val wechat = File(root, "1800000000000_demo.mp4").apply { writeText("video") }
        val legacy = File(root, "readme.txt").apply { writeText("legacy") }
        val nestedDirectory = File(root, "nested")
        assertTrue(nestedDirectory.mkdir())
        val nested = File(nestedDirectory, "child.txt").apply { writeText("nested") }
        val outside = temporary.newFile("private.txt")

        assertEquals("会议纪要.docx", channelAttachmentDisplayName(feishu.path))
        assertEquals("demo.mp4", channelAttachmentDisplayName(wechat.path))
        assertEquals("readme.txt", channelAttachmentDisplayName(legacy.path))
        assertEquals(feishu.canonicalFile, resolveChannelAttachment(temporary.root, feishu.absolutePath))
        assertEquals(wechat.canonicalFile, resolveChannelAttachment(temporary.root, wechat.absolutePath))
        assertEquals(legacy.canonicalFile, resolveChannelAttachment(temporary.root, legacy.absolutePath))
        assertNull(resolveChannelAttachment(temporary.root, nested.absolutePath))
        assertNull(resolveChannelAttachment(temporary.root, File(root, "../${outside.name}").absolutePath))
        assertNull(resolveChannelAttachment(temporary.root, "channel_media/readme.txt"))
        assertNull(resolveChannelAttachment(temporary.root, root.absolutePath))
    }

    @Test
    fun attachmentSelectionRequiresTheOriginalRouteContactInboundTurnAndRecoveryGeneration() {
        val selected = ChannelAttachmentSelection("feishu", "feishu:accountA", "group:first", "/private/receipt.pdf", 4L)
        val inbound = ChannelConversationStore.Turn("user", "", mediaPath = selected.path)
        val conversation = ChannelConversationStore.Conversation(turns = listOf(inbound))

        assertTrue(selected.matchesConversation("feishu", "feishu:accountA", "group:first"))
        assertFalse(selected.matchesConversation("feishu", "feishu:accountB", "group:first"))
        assertFalse(selected.matchesConversation("feishu", "feishu:accountA", "group:second"))
        assertTrue(selected.hasSource(conversation, 4L))
        assertFalse(selected.hasSource(conversation, 5L))
        assertFalse(selected.hasSource(null, 4L))
        assertFalse(selected.hasSource(conversation.copy(turns = listOf(inbound.copy(role = "assistant"))), 4L))
        assertFalse(selected.hasSource(conversation.copy(turns = listOf(inbound.copy(mediaPath = "/private/other.pdf"))), 4L))
    }

    @Test
    fun documentExcerptPreservesTheCutoffAndOnlyIncludesBoundedText() {
        val text = "a".repeat(4_095) + "📎" + "tail"
        val excerpt = boundedChannelExcerpt(text)
        assertEquals(ChannelAttachmentExcerpt.Text("a".repeat(4_095), truncated = true), excerpt)
        assertEquals(ChannelAttachmentExcerpt.Text("beforeafter", truncated = true), boundedChannelExcerpt("before\u0000after", true))
        assertFalse(excerpt.modelText().contains("tail"))
        assertTrue(excerpt.modelText().contains("\"truncated\":true"))
        assertTrue(boundedChannelExcerpt("", true).modelText().contains("读取的范围内"))
    }
}
