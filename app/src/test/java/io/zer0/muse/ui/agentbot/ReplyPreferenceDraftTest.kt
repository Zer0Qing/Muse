package io.zer0.muse.ui.agentbot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ReplyPreferenceDraftTest {
    private val scope = ReplyPreferenceScope("assistant", "session", "work", 2, 3)

    @Test
    fun preferenceIsReservedForExactlyOneSubmissionAndReleasedWhenSendFails() {
        val draft = TurnAttachmentDraft<String>()
        draft.attach(scope, "Use three bullets")

        val first = requireNotNull(draft.reserve(1))
        assertNull(draft.reserve(2))
        assertTrue(draft.settle(first, accepted = false))
        val retry = requireNotNull(draft.reserve(3))
        assertEquals(first.value, retry.value)
        assertFalse(draft.settle(first, accepted = true))
        assertTrue(draft.settle(retry, accepted = true))
        assertNull(draft.reserve(4))
    }

    @Test
    fun spaceChangeAndReplacementInvalidatePreviousReservations() {
        val draft = TurnAttachmentDraft<String>()
        draft.attach(scope, "Use three bullets")
        val first = requireNotNull(draft.reserve(1))

        draft.clearOtherSpace("personal")
        assertFalse(draft.settle(first, accepted = false))
        assertNull(draft.attachment.value)
        draft.attach(scope.copy(spaceId = "personal"), "Reply in plain text")
        assertFalse(draft.settle(first, accepted = true))
        assertEquals("Reply in plain text", draft.attachment.value?.value)
    }

    @Test
    fun sessionCreationCanCompleteInTheOriginalScope() {
        assertTrue(scope.copy(sessionId = "").matchesConversation("assistant", "new", 2, 3))
        assertFalse(scope.matchesConversation("assistant", "new", 2, 3))
        assertFalse(scope.matchesConversation("other", "session", 2, 3))
        assertFalse(scope.matchesConversation("assistant", "session", 4, 3))
        assertFalse(scope.matchesConversation("assistant", "session", 2, 4))
    }
}
