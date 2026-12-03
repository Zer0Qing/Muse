package io.zer0.muse.data.session

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import io.zer0.ai.core.MessageRole
import io.zer0.muse.data.agentbot.RoutineWorkflowRun
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class AgentChatHistoryTest {
    private lateinit var database: MuseDb
    private lateinit var repository: SessionRepository

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        database = Room.inMemoryDatabaseBuilder(context, MuseDb::class.java).build()
        repository = SessionRepository(
            sessionDao = database.sessionDao(),
            messageDao = database.messageDao(),
            database = database,
            context = context,
            messageImageStore = MessageImageStore(File(context.cacheDir, "agent-chat-history")),
        )
    }

    @After
    fun tearDown() {
        database.close()
    }

    @Test
    fun upgradeLeavesBothChatsReadableButKeepsTasksAndRemoteSessionsOutOfHistory() = runTest {
        addSession("old-agent", updatedAt = 10)
        addSession("new-agent", updatedAt = 20)
        addSession("other-assistant", assistantId = "other")
        addSession("regular-task", isAgent = false)
        addSession("remote-chat", external = true)
        addSession("phone-run")
        addSession("deleted-chat", deletedAt = 100)
        addSession("empty-chat")
        database.routineWorkflowRunDao().upsert(RoutineWorkflowRun(
            runId = "phone-run", routineId = "routine", botId = "default", originSessionId = "phone-run", planJson = "",
            firstTaskId = "step", currentTaskId = "step", stepIndex = 0, skippedSteps = 0, interventionsJson = "",
            previousResult = "", status = "RUNNING", pauseRequested = false, runAt = 0, scheduledAt = null,
            createdAt = 0, updatedAt = 0,
        ))
        listOf("old-agent", "new-agent", "other-assistant", "regular-task", "remote-chat", "phone-run", "deleted-chat")
            .forEachIndexed { index, id -> addMessage(id, index + 1, "$id message") }

        assertEquals(listOf("new-agent", "old-agent"), repository.observeAgentChatHistory("default").first().map { it.id })
        assertEquals(listOf("other-assistant"), repository.observeAgentChatHistory("other").first().map { it.id })
        assertEquals("old-agent message", repository.readAgentChatHistory("default", "old-agent", null)?.messages?.single()?.content)
        assertEquals("new-agent message", repository.readAgentChatHistory("default", "new-agent", null)?.messages?.single()?.content)
        for (id in listOf("other-assistant", "regular-task", "remote-chat", "phone-run", "deleted-chat", "empty-chat")) {
            assertNull(repository.readAgentChatHistory("default", id, null))
        }
        assertEquals(listOf("regular-task"), database.sessionDao().observeTaskSessions().first().map { it.id })
    }

    @Test
    fun historyPagesKeepLegacyMessagesWithIdenticalSequenceAndTime() = runTest {
        addSession("old-agent")
        addMessage("old-agent", 1, "first")
        addMessage("old-agent", 2, "deleted", deletedAt = 200)
        addMessage("old-agent", 3, "third")
        addMessage("old-agent", 4, "fourth")

        val newest = requireNotNull(repository.readAgentChatHistory("default", "old-agent", null, pageSize = 1))
        val middle = requireNotNull(repository.readAgentChatHistory("default", "old-agent", requireNotNull(newest.older), pageSize = 1))
        val oldest = requireNotNull(repository.readAgentChatHistory("default", "old-agent", requireNotNull(middle.older), pageSize = 1))
        assertEquals(listOf("fourth", "third", "first"), (newest.messages + middle.messages + oldest.messages).map { it.content })
        assertNull(oldest.older)
    }

    private suspend fun addSession(
        id: String,
        assistantId: String = "default",
        updatedAt: Long = 0,
        isAgent: Boolean = true,
        external: Boolean = false,
        deletedAt: Long? = null,
    ) {
        database.sessionDao().insert(SessionEntity(
            id = id, title = "Agent", createdAt = 0, updatedAt = updatedAt, assistantId = assistantId,
            isAgentSession = isAgent, externalA2aSession = external, deletedAt = deletedAt,
        ))
    }

    private suspend fun addMessage(sessionId: String, ordinal: Int, text: String, deletedAt: Long? = null) {
        val id = "00000000-0000-0000-0000-${ordinal.toString().padStart(12, '0')}"
        database.messageDao().upsert(MessageEntity(
            id = id, sessionId = sessionId, role = MessageRole.USER.name, content = text, createdAt = 1,
            deletedAt = deletedAt,
        ))
    }
}
