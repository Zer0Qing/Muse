package io.zer0.muse.schedule

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import io.mockk.coEvery
import io.mockk.mockk
import io.zer0.muse.data.assistant.AssistantEntity
import io.zer0.muse.data.assistant.AssistantRepository
import io.zer0.muse.data.schedule.AutomationConfig.Action
import io.zer0.muse.data.schedule.ScheduledTaskAction
import io.zer0.muse.data.schedule.ScheduledTaskEntity
import io.zer0.muse.data.schedule.decodeActionForExecution
import io.zer0.muse.data.session.MuseDb
import io.zer0.muse.tools.ScheduledTaskToolsImpl
import io.zer0.muse.tools.ToolApprovalPolicy
import io.zer0.muse.tools.ToolConfigStore
import io.zer0.muse.tools.ToolOutcome
import io.zer0.muse.tools.ToolRegistry
import io.zer0.muse.tools.ToolRiskLevel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class ScheduledTaskActionTest {
    @Test
    fun actionEditsKeepUnspecifiedValuesAndLegacyRowsUseTheirOriginalText() {
        val body = "One line\nA \"quoted\" line"
        val note = task("note", mapOf("action_type" to Action.CREATE_QUICK_NOTE, "note_content" to body, "note_tags" to "day, memo"))
        val changed = ScheduledTaskToolsImpl.resolveAction(mapOf("note_title" to "Updated"), "Renamed task", "Prompt", note)
        assertEquals(
            ScheduledTaskAction.QuickNote("Updated", body, listOf("day", "memo")),
            note.copy(actionConfigJson = changed.json).decodeActionForExecution(),
        )
        assertEquals(ScheduledTaskAction.QuickNote(note.name, note.prompt, emptyList()), note.copy(actionConfigJson = "").decodeActionForExecution())
        assertEquals(
            ScheduledTaskAction.Notification(note.name, note.prompt),
            note.copy(actionType = Action.NOTIFY, actionConfigJson = "").decodeActionForExecution(),
        )
        assertTrue(runCatching { task("invalid", mapOf("action_type" to Action.CALL_TOOL, "tool_id" to "calculator", "tool_params" to "[]")) }.isFailure)
        assertTrue(runCatching { note.copy(actionType = "unknown").decodeActionForExecution() }.isFailure)
    }

    @Test
    fun noteAndExecutionRollbackTogetherAndRetryWritesOneNote() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(context, MuseDb::class.java).allowMainThreadQueries().build()
        try {
            val note = task("note", mapOf("action_type" to Action.CREATE_QUICK_NOTE, "note_content" to "line 1\nline 2"))
            val dao = db.scheduledTaskDao()
            dao.upsert(note)
            val runner = runner(context, db, backgroundScope)
            db.openHelper.writableDatabase.execSQL(
                "CREATE TRIGGER reject_schedule_history BEFORE INSERT ON scheduled_task_executions " +
                    "BEGIN SELECT RAISE(ABORT, 'test write failure'); END",
            )

            assertNull(runner.executeTask(note))
            assertTrue(db.quickNoteDao().getAll().isEmpty())
            assertTrue(db.scheduledTaskExecutionDao().queryByTaskId(note.id).isEmpty())

            db.openHelper.writableDatabase.execSQL("DROP TRIGGER reject_schedule_history")
            dao.recoverStuckClaim(Long.MAX_VALUE, staleBefore = Long.MAX_VALUE, now = 1)
            assertEquals("success", runner.executeTask(note)?.status)
            assertEquals("line 1\nline 2", db.quickNoteDao().getAll().single().content)
            assertEquals(1, db.scheduledTaskExecutionDao().queryByTaskId(note.id).size)
        } finally {
            db.close()
        }
    }

    @Test
    fun toolActionsKeepNestedArgumentsAndRecordFailuresOrDeniedCalls() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(context, MuseDb::class.java).build()
        val name = "scheduled_local_payload"
        val policies = mockk<ToolConfigStore>()
        var policy: ToolApprovalPolicy? = null
        coEvery { policies.getConfiguredPolicy(name) } answers { policy }
        var calls = 0
        try {
            val registry = ToolRegistry(context)
            val definition = ToolRegistry.ToolDef(
                name, "Read a local test value", mapOf("payload" to "object"),
                required = setOf("payload"), parameterTypes = mapOf("payload" to "object"), riskLevel = ToolRiskLevel.SAFE,
            )
            registry.registerJson(definition) { args ->
                calls++
                check(args["payload"] is JsonObject)
                "read ok"
            }
            val runner = runner(context, db, backgroundScope, registry, policies)
            val first = task("first", mapOf("action_type" to Action.CALL_TOOL, "tool_id" to name, "tool_params" to """{"payload":{"count":2}}"""))
            db.scheduledTaskDao().upsert(first)
            assertEquals("read ok", runner.executeTask(first)?.replySummary)

            val failing = first.copy(id = "failing")
            registry.registerOutcome(definition.copy(parameterTypes = emptyMap())) { ToolOutcome.error("test error") }
            db.scheduledTaskDao().upsert(failing)
            assertEquals("failed", runner.executeTask(failing)?.status)
            assertEquals("test error", db.scheduledTaskExecutionDao().queryByTaskId(failing.id).single().errorMessage)

            registry.registerJson(definition) { calls++; "unexpected tool execution" }
            policy = ToolApprovalPolicy.ALWAYS_DENY
            val denied = first.copy(id = "denied")
            db.scheduledTaskDao().upsert(denied)
            assertEquals("failed", runner.executeTask(denied)?.status)
            assertEquals(1, calls)
        } finally {
            db.close()
        }
    }

    private fun task(id: String, config: Map<String, String>): ScheduledTaskEntity {
        val action = ScheduledTaskToolsImpl.resolveAction(config, "Task name", "Task text", existing = null)
        return ScheduledTaskEntity(
            id, "Task name", prompt = "Task text", assistantId = "assigned", interval = "once", nextRunAt = 1,
            actionType = action.type, actionConfigJson = action.json,
        )
    }

    private fun runner(
        context: Context,
        db: MuseDb,
        scope: CoroutineScope,
        registry: ToolRegistry? = null,
        policies: ToolConfigStore? = null,
    ): ScheduledTaskRunner {
        val assistants = mockk<AssistantRepository>()
        coEvery { assistants.getById("assigned") } returns AssistantEntity("assigned", "Assigned")
        return ScheduledTaskRunner(
            db.scheduledTaskDao(), mockk(), mockk(), assistants, context, db, scope,
            toolRegistry = registry, quickNoteDao = db.quickNoteDao(), toolConfigStore = policies,
        )
    }
}
