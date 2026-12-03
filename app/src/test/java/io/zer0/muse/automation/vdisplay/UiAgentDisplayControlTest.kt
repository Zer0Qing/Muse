package io.zer0.muse.automation.vdisplay

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UiAgentDisplayControlTest {
    @Test
    fun `takeover waits for the current action and rejects decisions from before the handoff`() = runTest {
        val control = UiAgentDisplayControl(15)
        val firstFrame = requireNotNull(control.awaitAssistant())
        val finishAction = CompletableDeferred<Unit>()
        val currentAction = async(start = CoroutineStart.UNDISPATCHED) {
            control.runForAssistant(firstFrame) { finishAction.await() }
        }
        val takeover = async(start = CoroutineStart.UNDISPATCHED) { control.takeOver(firstFrame) }
        assertFalse(takeover.isCompleted)
        assertEquals(UiAgentDisplayControl.Owner.ASSISTANT, control.state.value.owner)

        finishAction.complete(Unit)
        currentAction.await()
        assertTrue(takeover.await())
        val userFrame = control.state.value
        assertTrue(control.runForUser(userFrame) { true })
        assertNull(control.runForAssistant(firstFrame) { error("old model action must not run") })

        assertTrue(control.returnToAssistant(userFrame))
        val freshFrame = requireNotNull(control.awaitAssistant())
        assertFalse(control.runForUser(userFrame) { error("old user action must not run") })
        assertNull(control.runForAssistant(firstFrame) { error("old model action must not run after resume") })
        assertEquals("fresh", control.runForAssistant(freshFrame) { "fresh" })
    }

    @Test
    fun `display replacement and close both revoke outstanding controls`() = runTest {
        val control = UiAgentDisplayControl(15)
        val old = requireNotNull(control.awaitAssistant())
        assertEquals(23, control.captureForAssistant(old, { it }) { 23 })
        assertFalse(control.takeOver(old))
        val replacement = requireNotNull(control.awaitAssistant())
        assertEquals(23, replacement.displayId)
        assertTrue(control.takeOver(replacement))
        val manual = control.state.value
        control.close()
        assertNull(control.awaitAssistant())
        assertFalse(control.runForUser(manual) { error("closed display must not receive input") })
    }
}
