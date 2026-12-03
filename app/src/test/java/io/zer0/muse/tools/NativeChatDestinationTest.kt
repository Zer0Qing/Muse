package io.zer0.muse.tools

import io.zer0.muse.data.session.MessageEntity
import io.zer0.muse.data.session.SessionEntity
import io.zer0.muse.ui.markdown.parseInline
import io.zer0.muse.ui.navigation.isNativeChatLinkSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NativeChatDestinationTest {
    @Test
    fun `assistant Markdown keeps the native link available to the chat tap handler`() {
        val url = NativeChatDestination.Page.DIAGNOSTICS.url
        val rendered = parseInline("[Diagnostics]($url)")
        assertEquals("Diagnostics", rendered.text)
        assertEquals(
            url,
            rendered.getStringAnnotations("URL", 0, rendered.length).single().item,
        )
    }

    @Test
    fun `only canonical app pages and scoped ids receive native links`() {
        for (page in NativeChatDestination.Page.entries) {
            assertEquals(page, NativeChatDestination.parse(page.url))
        }
        assertEquals(NativeChatDestination.Artifact("artifact-abc"), NativeChatDestination.parse("muse://open/artifact/artifact-abc"))
        assertEquals(NativeChatDestination.Task("task_12"), NativeChatDestination.parse("muse://open/task/task_12"))
        for (url in listOf(
            "muse://open/diagnostics?change=true",
            "muse://open/model_settings/",
            "muse://open/task/../diagnostics",
            "muse://open/artifact/id%2Fsecret",
            "muse://open/artifacts#secret",
            "muse://open/billing",
            "muse://other/diagnostics",
            "https://open/diagnostics",
            "muse://open/task/",
        )) {
            assertNull(url, NativeChatDestination.parse(url))
        }
        assertNull(NativeChatDestination.fromTarget("diagnostics", "external-id"))
    }

    @Test
    fun `native links belong to a live assistant reply in the visible local conversation`() {
        val destination = NativeChatDestination.Task("task_12")
        val session = SessionEntity(id = "agent-session", title = "Agent", createdAt = 1L, updatedAt = 1L, isAgentSession = true)
        val message = MessageEntity(
            id = "assistant-message",
            sessionId = session.id,
            role = "ASSISTANT",
            content = "[View task](${destination.url})",
            createdAt = 2L,
        )
        assertTrue(isNativeChatLinkSource(message, session, session.id, destination))
        assertFalse(isNativeChatLinkSource(message, session, "different-session", destination))
        assertFalse(isNativeChatLinkSource(message.copy(role = "USER"), session, session.id, destination))
        assertFalse(isNativeChatLinkSource(message.copy(deletedAt = 3L), session, session.id, destination))
        assertFalse(isNativeChatLinkSource(message, session.copy(deletedAt = 3L), session.id, destination))
        assertFalse(isNativeChatLinkSource(message, session.copy(externalA2aSession = true), session.id, destination))
        assertFalse(isNativeChatLinkSource(message, session, session.id, NativeChatDestination.Task("other-task")))
    }
}
