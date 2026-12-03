package io.zer0.muse.automation.agent

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UiAgentAppLocksTest {
    @Test
    fun `same app waits while other apps run and cancelled waiters do not retain ownership`() = runTest {
        val locks = UiAgentAppLocks()
        val releaseFirst = CompletableDeferred<Unit>()
        val first = async(start = CoroutineStart.UNDISPATCHED) {
            locks.withApp("com.example.notes", 5_000, {}) { releaseFirst.await() }
        }
        var queued = false
        val cancelled = async(start = CoroutineStart.UNDISPATCHED) {
            locks.withApp("com.example.notes", 5_000, { queued = true }) { error("cancelled waiter must not launch") }
        }
        assertTrue(queued)
        assertFalse(cancelled.isCompleted)
        assertEquals("other", locks.withApp("com.example.clock", 5_000, {}) { "other" })
        cancelled.cancelAndJoin()

        val next = async(start = CoroutineStart.UNDISPATCHED) {
            locks.withApp("com.example.notes", 5_000, {}) { "next" }
        }
        assertFalse(next.isCompleted)
        releaseFirst.complete(Unit)
        first.await()
        assertEquals("next", next.await())
    }

    @Test
    fun `cross app launch never waits on another run and releases newly claimed targets`() = runTest {
        val locks = UiAgentAppLocks()
        locks.withApp("com.example.notes", 5_000, {}) { notes ->
            locks.withApp("com.example.clock", 5_000, {}) { clock ->
                assertFalse(notes.claimAdditionalApp("com.example.clock"))
                assertFalse(clock.claimAdditionalApp("com.example.notes"))
            }
            assertTrue(notes.claimAdditionalApp("com.example.clock"))
        }
        assertEquals("available", locks.withApp("com.example.clock", 5_000, {}) { "available" })
    }
}
