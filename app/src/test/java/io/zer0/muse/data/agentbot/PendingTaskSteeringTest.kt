package io.zer0.muse.data.agentbot

import io.zer0.common.ProcessWriteGate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class PendingTaskSteeringTest {
    private val bus = LiveMissionProgressBus()
    private val target = TaskSteeringTarget("task-1", "bot-1", "session-1", 1)
    private val generation = ProcessWriteGate.generation

    @Test
    fun `editing and withdrawing preserve order and reject stale snapshots`() {
        assertTrue(bus.enqueueSteer(target, generation, "First"))
        assertTrue(bus.enqueueSteer(target, generation, "Second"))
        assertTrue(bus.enqueueSteer(target, generation, "Third"))
        val (first, second, third) = pending()

        assertFalse(bus.updateSteer(target, generation, first, " "))
        assertTrue(bus.updateSteer(target, generation, second, "  Edited second  "))
        assertFalse(bus.updateSteer(target, generation, second, null))
        assertTrue(bus.updateSteer(target, generation, third, null))
        assertEquals(listOf("First", "Edited second"), bus.drainSteer(target, generation))
        assertFalse(bus.updateSteer(target, generation, first, "Already claimed"))
        assertNull(bus.currentSteering(target, generation))
    }

    @Test
    fun `new revision and restored database do not inherit pending instructions`() {
        val newRevision = target.copy(revision = 2)
        assertTrue(bus.enqueueSteer(target, generation, "Old revision"))
        assertTrue(bus.drainSteer(newRevision, generation).isEmpty())
        assertTrue(bus.drainSteer(target.copy(sessionId = "other"), generation).isEmpty())
        assertTrue(bus.enqueueSteer(newRevision, generation, "New revision"))
        assertTrue(bus.drainSteer(target, generation).isEmpty())

        assertTrue(ProcessWriteGate.begin())
        try {
            assertTrue(bus.drainSteer(newRevision, generation).isEmpty())
        } finally {
            ProcessWriteGate.end()
        }
        assertTrue(bus.drainSteer(newRevision, ProcessWriteGate.generation).isEmpty())
        assertTrue(bus.enqueueSteer(newRevision, ProcessWriteGate.generation, "New database"))
        assertEquals(listOf("New database"), bus.drainSteer(newRevision, ProcessWriteGate.generation))
    }

    @Test
    fun `concurrent withdrawal and claim have exactly one winner`() {
        assertTrue(bus.enqueueSteer(target, generation, "Pending action"))
        val instruction = pending().single()
        val start = CountDownLatch(1)
        val workers = Executors.newFixedThreadPool(2)
        try {
            val claim = workers.submit<List<String>> {
                check(start.await(5, TimeUnit.SECONDS))
                bus.drainSteer(target, generation)
            }
            val withdraw = workers.submit<Boolean> {
                check(start.await(5, TimeUnit.SECONDS))
                bus.updateSteer(target, generation, instruction, null)
            }
            start.countDown()
            val claimed = claim.get(5, TimeUnit.SECONDS)
            assertEquals(if (withdraw.get(5, TimeUnit.SECONDS)) emptyList() else listOf("Pending action"), claimed)
            assertTrue(bus.drainSteer(target, generation).isEmpty())
        } finally {
            workers.shutdownNow()
        }
    }

    @Test
    fun `a new attempt with the same revision does not claim the previous run instructions`() {
        assertTrue(bus.enqueueSteer(target, generation, "Old attempt", runId = "attempt-1"))
        assertTrue(bus.enqueueSteer(target, generation, "Task queued"))
        assertTrue(bus.enqueueSteer(target, generation, "New attempt", runId = "attempt-2"))

        assertEquals(listOf("Task queued", "New attempt"), bus.drainSteer(target, generation, "attempt-2"))
        bus.discardRunSteering(target, generation, "attempt-1")
        assertNull(bus.currentSteering(target, generation))
    }

    private fun pending(): List<PendingTaskInstruction> = requireNotNull(bus.currentSteering(target, generation)).instructions
}
