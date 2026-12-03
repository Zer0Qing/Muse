package io.zer0.muse.tools

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.zer0.muse.data.schedule.ScheduledTaskExecutionEntity
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class ScheduledTaskToolsRegistrarTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    @Test
    fun register_registersScheduledTaskTools() {
        val registry = ToolRegistry(context)
        ScheduledTaskToolsRegistrar(context, registry)
        val names = registry.listTools().map { it.name }
        listOf(
            "scheduled_task_create",
            "scheduled_task_list",
            "scheduled_task_update",
            "scheduled_task_delete",
            "scheduled_task_execute",
            "scheduled_task_get_history",
        ).forEach { name -> assertTrue("missing $name", name in names) }
    }

    @Test
    fun batteryChangeCanBeConfiguredThroughCreateAndUpdateButRequiresARecurringTask() = runTest {
        val registry = ToolRegistry(context)
        ScheduledTaskToolsRegistrar(context, registry)
        val tools = registry.listTools().associateBy { it.name }
        for (tool in listOf("scheduled_task_create", "scheduled_task_update")) {
            val definition = tools.getValue(tool)
            assertTrue(definition.parameters.getValue("condition_type").contains("battery_change"))
            assertTrue("condition_change_points" in definition.parameters)
        }
        val result = ScheduledTaskToolsImpl(context).execScheduledTaskCreate(mapOf(
            "name" to "Battery reminder",
            "prompt" to "Battery changed",
            "interval" to "once",
            "condition_type" to "battery_change",
            "condition_change_points" to "10",
        ))
        assertTrue(result.isError)
        assertTrue(result.content.contains("需要重复执行"))
    }

    @Test
    fun executionDetailsUseTheRecordedAssistantOrOriginalSession() {
        val execution = ScheduledTaskExecutionEntity(
            id = "exec-target", taskId = "task",
            resultAssistantId = "owner", resultSessionId = "original-session",
        )
        val owner = ToolExecutionContext("owner", "default", assistantId = "owner", sessionId = "owner-chat")
        val other = ToolExecutionContext("other", "default", assistantId = "other", sessionId = "other-chat")
        assertTrue(ScheduledTaskToolsImpl.mayReadExecution(execution, owner))
        assertTrue(ScheduledTaskToolsImpl.mayReadExecution(execution, other.copy(sessionId = "original-session")))
        assertFalse(ScheduledTaskToolsImpl.mayReadExecution(execution, other))
        assertFalse(ScheduledTaskToolsImpl.mayReadExecution(execution, owner.copy(isSubagentContext = true)))
        assertFalse(ScheduledTaskToolsImpl.mayReadExecution(execution.copy(resultAssistantId = "", resultSessionId = ""), owner))
    }
}
