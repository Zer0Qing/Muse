package io.zer0.muse.data.agentbot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 跟进项通知的退避、暂停与可见状态。 */
class WatcherNotificationBackoffTest {

    @Test
    fun `failure delays the next attempt and keeps a visible status`() {
        val state = WatcherNotificationBackoff.firstFailure(1_000L)

        assertEquals(1, state.attempts)
        assertFalse(WatcherNotificationBackoff.isDue(state, 1_000L))
        assertTrue(WatcherNotificationBackoff.isDue(state, 31_000L))
        assertTrue(state.visibleStatus.contains("重试"))
    }

    @Test
    fun `paused state is visible and is never due`() {
        val state = WatcherNotificationBackoff.firstFailure(1_000L).copy(paused = true)

        assertTrue(state.visibleStatus.contains("暂停"))
        assertFalse(WatcherNotificationBackoff.isDue(state, 1_000_000L))
    }

    @Test
    fun `backoff grows with attempts and is capped`() {
        val first = WatcherNotificationBackoff.firstFailure(0L)
        val second = WatcherNotificationBackoff.next(first, 0L, paused = false)
        val third = WatcherNotificationBackoff.next(second, 0L, paused = false)
        val fourth = WatcherNotificationBackoff.next(third, 0L, paused = false)

        assertEquals(30_000L, first.nextRetryAtMs)
        assertEquals(120_000L, second.nextRetryAtMs)
        assertEquals(600_000L, third.nextRetryAtMs)
        assertEquals(600_000L, fourth.nextRetryAtMs)
    }
}
