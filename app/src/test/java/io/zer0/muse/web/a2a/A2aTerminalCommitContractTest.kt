package io.zer0.muse.web.a2a

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** A2A 完成与 cancellation 必须共享一次终态提交。 */
class A2aTerminalCommitContractTest {

    @Test
    fun lateFailureCannotReplaceAnExistingTerminalSnapshot() {
        val registry = A2aTaskRegistry()
        val completed = A2aTask(id = "t3", state = A2aTaskState.COMPLETED)
        registry.record(completed)
        registry.record(A2aTask(id = "t3", state = A2aTaskState.FAILED))

        assertTrue(registry.get("t3") == completed)
    }

    @Test
    fun `cancel after completion cannot commit a second terminal state`() {
        val registry = A2aTaskRegistry()
        registry.record(A2aTask(id = "t1", state = A2aTaskState.WORKING))
        assertTrue(registry.finishOnce("t1", A2aTask(id = "t1", state = A2aTaskState.COMPLETED)))
        assertFalse(registry.finishOnce("t1", A2aTask(id = "t1", state = A2aTaskState.CANCELED)))
        assertTrue(registry.get("t1")?.state == A2aTaskState.COMPLETED)
    }

    @Test
    fun `cancel first prevents completion from overwriting`() {
        val registry = A2aTaskRegistry()
        registry.record(A2aTask(id = "t2", state = A2aTaskState.WORKING))
        assertTrue(registry.finishOnce("t2", A2aTask(id = "t2", state = A2aTaskState.CANCELED)))
        assertFalse(registry.finishOnce("t2", A2aTask(id = "t2", state = A2aTaskState.COMPLETED)))
        assertTrue(registry.get("t2")?.state == A2aTaskState.CANCELED)
    }
}
