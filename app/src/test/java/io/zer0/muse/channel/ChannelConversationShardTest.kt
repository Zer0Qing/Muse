package io.zer0.muse.channel

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.zer0.common.AppJson
import io.zer0.common.ProcessWriteGate
import io.zer0.muse.channel.ChannelConversationStore.Conversation
import io.zer0.muse.channel.ChannelConversationStore.Turn
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * 会话分片存储：写入量、淘汰、清空、文件名与编解码。
 *
 * 这一组锁的是 2026-11-01 性能整改的核心行为 —— **append 只写这一条会话的文件**。
 * 旧实现每追加一条轮次都重写整张表（最多 50 个会话 × 200 轮），渠道每来一条消息至少
 * 追加两次（用户轮 + 助手轮），全部持同一把对象锁。若有人把写入改回整表，
 * 「追加后分片目录里的文件字节数不增长」这条会立刻红。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class ChannelConversationShardTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val shardDir: File get() = File(context.filesDir, "channel_conversations")

    private val channelA = "test-shard-a"
    private val channelB = "test-shard-b"

    @Before
    fun setUp() {
        ChannelConversationStore.attach(context)
        ChannelConversationStore.clear(channelA, "peer-1")
        ChannelConversationStore.clear(channelB, "peer-2")
    }

    @After
    fun tearDown() {
        ChannelConversationStore.clear(channelA, "peer-1")
        ChannelConversationStore.clear(channelB, "peer-2")
    }

    private fun shardFiles(): List<File> = shardDir.listFiles().orEmpty().filter { it.isFile && it.name.endsWith(".json") }

    private fun bytesOf(key: String): Long =
        File(shardDir, ChannelConversationFiles.shardName(key)).let { if (it.exists()) it.length() else 0L }

    @Test
    fun `append writes only the touched conversation`() {
        ChannelConversationStore.append(channelA, "peer-1", "user", "你好")
        val afterFirst = shardFiles().size
        val bytesA = bytesOf(ChannelConversationStore.key(channelA, "peer-1"))

        ChannelConversationStore.append(channelB, "peer-2", "user", "另一条会话")
        val afterSecond = shardFiles().size
        // B 的追加不应改动 A 的文件（长度与内容都不变）。
        assertEquals("A 的分片不应因 B 的追加而变化", bytesA, bytesOf(ChannelConversationStore.key(channelA, "peer-1")))
        assertTrue("应当为两条会话各写一个分片", afterSecond == afterFirst + 1)
        assertTrue("分片文件数不应超过会话数", shardFiles().size <= ChannelConversationStore.conversations.value.size)
    }

    @Test
    fun `one_append_payload_is_a_single_conversation_not_the_whole_table`() {
        // 造 20 条会话，每条 30 轮；对比「整表编码」与「单条会话编码」的字节量。
        repeat(20) { index ->
            val channelId = "bulk-$index"
            ChannelConversationStore.clear(channelId, "peer")
            repeat(30) { turnIndex ->
                ChannelConversationStore.append(channelId, "peer", "user", "消息内容 $index-$turnIndex")
            }
        }
        val all = ChannelConversationStore.conversations.value
        val fullTableBytes = AppJson.encodeToString(
            MapSerializer(String.serializer(), Conversation.serializer()),
            all,
        ).toByteArray(Charsets.UTF_8).size
        val oneKey = ChannelConversationStore.key("bulk-0", "peer")
        val oneConversation = all.getValue(oneKey)
        val singleBytes = ChannelConversationFiles
            .encode(oneKey, oneConversation)
            .toByteArray(Charsets.UTF_8).size

        // 追加一条轮次真正需要的落盘量 = 单条会话；旧实现是整表。
        println(
            "[shard] full_table=$fullTableBytes B, single_conversation=$singleBytes B, " +
                "ratio=${fullTableBytes.toLong() / singleBytes}",
        )
        assertTrue(
            "单条会话编码($singleBytes B) 应远小于整表编码($fullTableBytes B)",
            singleBytes * 5 < fullTableBytes,
        )
        repeat(20) { index -> ChannelConversationStore.clear("bulk-$index", "peer") }
    }

    @Test
    fun `clear removes the shard file`() {
        ChannelConversationStore.append(channelA, "peer-1", "user", "要清掉的")
        val key = ChannelConversationStore.key(channelA, "peer-1")
        val file = File(shardDir, ChannelConversationFiles.shardName(key))
        assertTrue("追加后应存在分片", file.exists())

        ChannelConversationStore.clear(channelA, "peer-1")
        assertTrue("clear 后分片应被删除", !file.exists())
        assertNull(ChannelConversationStore.conversation(channelA, "peer-1"))
    }

    @Test
    fun `conversation_survives_as_single_shard_across_restore_format`() {
        ChannelConversationStore.append(channelA, "peer-1", "user", "重启后要还在")
        val key = ChannelConversationStore.key(channelA, "peer-1")
        val text = File(shardDir, ChannelConversationFiles.shardName(key)).readText()

        val decoded = ChannelConversationFiles.decode(text)
        assertNotNull("分片必须能解码", decoded)
        assertEquals(key, decoded!!.first)
        assertEquals("重启后要还在", decoded.second.turns.first().text)
    }

    @Test
    fun `compression persists the attachment with its own conversation and clear revokes it`() {
        val first = Turn(
            role = "user",
            text = "document",
            at = 100L,
            mediaKind = "file",
            mediaPath = File(context.filesDir, "channel_media/received.pdf").absolutePath,
            dispatchId = "archive-test-file",
        )
        val second = Turn("assistant", "reply", at = 101L)
        val key = ChannelConversationStore.key(channelA, "peer-1")
        val shard = File(shardDir, ChannelConversationFiles.shardName(key))
        ChannelConversationStore.appendTurn(channelA, "peer-1", first)
        ChannelConversationStore.appendTurn(channelA, "peer-1", second)
        ChannelConversationStore.append(channelB, "peer-2", "user", "another contact")

        val before = shard.readText()
        assertTrue(ProcessWriteGate.begin())
        try {
            assertFalse(ChannelConversationStore.applyCompression(channelA, "peer-1", "", listOf(first), "summary"))
            assertEquals(before, shard.readText())
            assertTrue(ChannelConversationStore.conversation(channelA, "peer-1")?.archivedAttachments.orEmpty().isEmpty())
        } finally {
            ProcessWriteGate.end()
        }

        assertTrue(ChannelConversationStore.applyCompression(channelA, "peer-1", "", listOf(first), "summary"))
        ChannelConversationStore.appendTurn(channelA, "peer-1", first)
        val restored = requireNotNull(ChannelConversationFiles.decode(shard.readText())).second
        val ref = ChannelConversationStore.AttachmentRef(first.mediaPath, first.at)
        assertEquals(listOf(second), restored.turns)
        assertEquals(listOf(ref), restored.archivedAttachments)
        assertEquals(listOf(ref), restored.attachmentReferences())
        assertTrue(ChannelConversationStore.conversation(channelB, "peer-2")?.attachmentReferences().orEmpty().isEmpty())

        val generation = ProcessWriteGate.generation
        val selection = ChannelAttachmentSelection(channelA, channelA, "peer-1", ref.path, generation)
        assertTrue(selection.hasSource(restored, generation))
        assertFalse(selection.hasSource(restored, generation + 1))
        assertFalse(selection.hasSource(ChannelConversationStore.conversation(channelB, "peer-2"), generation))
        ChannelConversationStore.clear(channelA, "peer-1")
        assertFalse(selection.hasSource(ChannelConversationStore.conversation(channelA, "peer-1"), generation))
        assertFalse(shard.exists())
    }

    @Test
    fun `older shards without attachment index still list attachments in active turns`() {
        val old = """{
            "key":"account|peer",
            "conversation":{
                "turns":[{"role":"user","text":"file","at":4,"mediaPath":"/local/channel_media/old.pdf"}]
            }
        }"""
        val restored = requireNotNull(ChannelConversationFiles.decode(old)).second
        assertTrue(restored.archivedAttachments.isEmpty())
        assertEquals(
            listOf(ChannelConversationStore.AttachmentRef("/local/channel_media/old.pdf", 4L)),
            restored.attachmentReferences(),
        )
    }

    @Test
    fun `recovery requires a real local file and a previous user turn recorded for this account and contact`() {
        val directory = File(context.filesDir, CHANNEL_MEDIA_DIRECTORY).apply { mkdirs() }
        val stored = File.createTempFile("attachment-recovery-", ".pdf", directory)
        try {
            val oldTurn = Turn("user", "legacy file placeholder", at = 10L, dispatchId = "previous-user-turn")
            ChannelConversationStore.appendTurn(channelA, "peer-1", oldTurn)
            assertTrue(ChannelConversationStore.applyCompression(channelA, "peer-1", "", listOf(oldTurn), "old summary"))
            val entry = ChannelInbox.Inbound(
                platform = ChannelPlatform.FEISHU.name,
                sourceChannelId = channelA,
                from = "peer-1",
                mediaPath = stored.absolutePath,
                dispatchId = oldTurn.dispatchId,
                timestamp = oldTurn.at,
            )
            ChannelConversationStore.recoverAttachmentReferences(
                listOf(
                    entry.copy(replyRouteId = "other-account"),
                    entry.copy(from = "peer-2"),
                    entry.copy(dispatchId = "never-written"),
                    entry.copy(mediaPath = File(directory, "missing.pdf").absolutePath),
                ),
            )
            assertTrue(ChannelConversationStore.conversation(channelA, "peer-1")?.attachmentReferences().orEmpty().isEmpty())

            repeat(2) { ChannelConversationStore.recoverAttachmentReferences(listOf(entry)) }
            val ref = ChannelConversationStore.AttachmentRef(stored.canonicalPath, oldTurn.at)
            assertEquals(listOf(ref), ChannelConversationStore.conversation(channelA, "peer-1")?.archivedAttachments)

            ChannelConversationStore.clear(channelA, "peer-1")
            ChannelConversationStore.append(channelA, "peer-1", "user", "new after reset")
            ChannelConversationStore.recoverAttachmentReferences(listOf(entry))
            assertTrue(ChannelConversationStore.conversation(channelA, "peer-1")?.attachmentReferences().orEmpty().isEmpty())
        } finally {
            stored.delete()
        }
    }

    @Test
    fun `shard name is stable and path safe`() {
        val key = ChannelConversationStore.key("telegram|weird/../id", "peer\u0000x")
        val name = ChannelConversationFiles.shardName(key)
        assertEquals(name, ChannelConversationFiles.shardName(key))
        assertTrue("文件名不得含路径分隔符", !name.contains("/") && !name.contains("\\"))
        assertTrue("文件名后缀固定", name.endsWith(".json"))
        assertEquals("sha256 十六进制 64 位 + 后缀", 64 + 5, name.length)
    }

    @Test
    fun `corrupt shard payload is skipped instead of becoming empty conversation`() {
        assertNull(ChannelConversationFiles.decode("{not json"))
        assertNull(ChannelConversationFiles.decode(""))
    }

    @Test
    fun `turn round trip keeps media fields`() {
        val conversation = Conversation(
            summary = "摘要",
            turns = listOf(
                Turn(
                    role = "user",
                    text = "",
                    mediaKind = "image",
                    mediaBase64 = "AAAA",
                    mediaPath = "/tmp/x.jpg",
                    mediaDescription = "描述",
                    dispatchId = "d-1",
                ),
            ),
            updatedAt = 123L,
            recentDispatchTurnIds = listOf("d-1\u0000user"),
        )
        val key = "k|v"
        val decoded = ChannelConversationFiles.decode(ChannelConversationFiles.encode(key, conversation))
        assertEquals(conversation, decoded!!.second)
    }
}
