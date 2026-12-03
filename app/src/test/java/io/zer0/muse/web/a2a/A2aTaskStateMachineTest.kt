package io.zer0.muse.web.a2a

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** M07 行为验证：提交中不接受取消，终态不可被普通完成覆盖。 */
class A2aTaskStateMachineTest {

    @Test
    fun `commit wins once cancel cannot enter committing`() {
        assertTrue(A2aTaskStateMachine.beginCommit(A2aTaskStateMachine.Phase.WORKING))
        assertFalse(A2aTaskStateMachine.tryCancel(A2aTaskStateMachine.Phase.COMMITTING))
    }

    @Test
    fun `cancel wins only while working`() {
        assertTrue(A2aTaskStateMachine.tryCancel(A2aTaskStateMachine.Phase.WORKING))
        assertFalse(A2aTaskStateMachine.beginCommit(A2aTaskStateMachine.Phase.CANCELED))
    }

    @Test
    fun `failed commit publishes failed terminal`() {
        assertTrue(A2aTaskStateMachine.beginCommit(A2aTaskStateMachine.Phase.WORKING))
        val phase = A2aTaskStateMachine.commitFailed()

        assertTrue(A2aTaskStateMachine.isTerminal(phase))
        assertFalse(phase == A2aTaskStateMachine.Phase.COMPLETED)
    }
}
