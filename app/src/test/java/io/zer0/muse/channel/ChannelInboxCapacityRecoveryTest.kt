package io.zer0.muse.channel

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicLong

class ChannelInboxCapacityRecoveryTest {
    private lateinit var directory: File
    private lateinit var journal: ChannelInboxJournal
    private val nowMillis = AtomicLong(1_800_000_000_000L)

    @Before
    fun setUp() {
        directory = Files.createTempDirectory("channel-capacity-recovery").toFile()
        journal = ChannelInboxJournal(nowMillis = { nowMillis.get() })
        journal.attach(File(directory, "inbox.json"), File(directory, "events.json"))
    }

    @After
    fun tearDown() {
        directory.deleteRecursively()
    }

    @Test
    fun `capacity rejection stays visible until a local receipt frees the queue`() {
        val platform = "QQ"
        repeat(ChannelInbox.MAX_PENDING_ITEMS) { index ->
            assertTrue(recordLocal(platform, "event-$index", "dispatch-$index"))
        }
        assertNull(journal.capacityRejection.value)

        val overflow = localInbound(platform, "overflow", "dispatch-overflow")
        assertThrows(ChannelInboxCapacityException::class.java) {
            journal.record(localSource(platform, "overflow-event"), overflow)
        }
        val rejection = requireNotNull(journal.capacityRejection.value)
        val channelId = "fake-$platform-channel"
        assertEquals(platform, rejection.platform)
        assertEquals(channelId, rejection.channelId)
        assertEquals(ChannelInbox.MAX_PENDING_ITEMS, rejection.pendingCount)
        assertTrue(journal.capacityStatus(channelId).hasRejection)
        assertEquals(ChannelInbox.MAX_PENDING_ITEMS, journal.capacityStatus(channelId).pendingCount)

        val claimed = requireNotNull(journal.claimNextPending())
        assertEquals(platform, claimed.platform)
        journal.completeDispatch(claimed.dispatchId, ignored = false)
        assertTrue(recordLocal(platform, "recovered-event", "dispatch-recovered"))
        assertEquals(ChannelInbox.MAX_PENDING_ITEMS, journal.capacityStatus(channelId).pendingCount)
        assertTrue("本地回执恢复入队后仍保留最近一次容量失败", journal.capacityStatus(channelId).hasRejection)
        assertEquals(0, journal.capacityStatus("another-qq-config").pendingCount)
        assertFalse(journal.capacityStatus("another-qq-config").hasRejection)
    }

    private fun localSource(platform: String, eventId: String) = ChannelInbox.Source(
        platform = platform,
        from = "local-user",
        channelId = "fake-$platform-channel",
        eventId = eventId,
    )

    private fun localInbound(
        platform: String,
        summary: String,
        dispatchId: String,
    ) = ChannelInbox.Inbound(
        platform = platform,
        from = "local-user",
        summary = summary,
        sourceChannelId = "fake-$platform-channel",
        sourceEventId = "event-$dispatchId",
        dispatchId = dispatchId,
        dispatchState = ChannelInbox.DispatchState.PENDING,
    )

    private fun recordLocal(platform: String, eventId: String, dispatchId: String): Boolean =
        journal.record(localSource(platform, eventId), localInbound(platform, dispatchId, dispatchId))
}
