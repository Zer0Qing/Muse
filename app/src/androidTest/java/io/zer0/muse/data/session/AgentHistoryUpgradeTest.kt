package io.zer0.muse.data.session

import androidx.room.Room
import androidx.room.testing.MigrationTestHelper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.zer0.muse.data.agentbot.TranscriptRestorer
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AgentHistoryUpgradeTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext

    @get:Rule
    val helper = MigrationTestHelper(instrumentation, MuseDb::class.java)

    @Test
    fun upgradesLegacyAgentAndTaskMessagesAcrossReleaseSchemas() = runBlocking {
        for (version in listOf(132, 138, 142)) {
            val dbName = "agent-history-upgrade-$version.db"
            context.deleteDatabase(dbName)
            try {
                helper.createDatabase(dbName, version).use { legacy ->
                    legacy.execSQL(
                        "INSERT INTO sessions (id, title, createdAt, updatedAt, lastMessagePreview, assistantId, isAgentSession) " +
                            "VALUES ('old-agent', 'Agent', 1, 2, 'Legacy reply', 'default', 1), " +
                            "('task', 'Task', 1, 1, 'Task message', 'default', 0)",
                    )
                    legacy.execSQL(
                        "INSERT INTO messages (id, sessionId, role, content, createdAt, seq) " +
                            "VALUES ('00000000-0000-0000-0000-000000000001', 'old-agent', 'USER', 'Legacy question', 1, 1), " +
                            "('00000000-0000-0000-0000-000000000002', 'old-agent', 'ASSISTANT', 'Legacy reply', 2, 2), " +
                            "('00000000-0000-0000-0000-000000000003', 'task', 'USER', 'Task message', 1, 3)",
                    )
                    if (version >= 138) {
                        legacy.execSQL(
                            "INSERT INTO sessions (id, title, createdAt, updatedAt, lastMessagePreview, assistantId, isAgentSession) " +
                                "VALUES ('empty-agent', 'Agent', 3, 3, '', 'default', 1)",
                        )
                    }
                }
                val database = Room.databaseBuilder(context, MuseDb::class.java, dbName)
                    .addMigrations(*MuseDb.migrations(context).toTypedArray())
                    .build()
                try {
                        val sessions = SessionRepository(
                            sessionDao = database.sessionDao(),
                            messageDao = database.messageDao(),
                            database = database,
                            context = context,
                            messageImageStore = MessageImageStore(context.cacheDir.resolve("agent-history-upgrade-images")),
                        )
                        val legacyTranscript = listOf("Legacy question", "Legacy reply")
                        assertEquals(
                            "Schema $version",
                            legacyTranscript,
                            TranscriptRestorer(sessions).observe("old-agent").first().map { it.text },
                        )
                        assertEquals(listOf("old-agent"), sessions.observeAgentChatHistory("default").first().map { it.id })
                        assertEquals(
                            legacyTranscript,
                            sessions.readAgentChatHistory("default", "old-agent", null)?.messages?.map { it.content },
                        )
                        assertEquals(listOf("task"), database.sessionDao().observeTaskSessions().first().map { it.id })
                        assertEquals("Task message", sessions.observeMessages("task").first().single().content)
                } finally {
                    database.close()
                }
            } finally {
                context.deleteDatabase(dbName)
            }
        }
    }
}
