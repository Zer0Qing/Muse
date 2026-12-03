package io.zer0.muse.web.a2a

import io.zer0.common.ProcessWriteGate
import io.zer0.muse.data.agentbot.AgentBotRepository
import io.zer0.muse.data.agentbot.BotRoutineEntity
import io.zer0.muse.data.agentbot.BotTaskStatus
import io.zer0.muse.data.agentbot.BotTaskScheduler
import io.zer0.muse.data.agentbot.RemoteRoutineAccess
import io.zer0.muse.data.agentbot.RoutineWorkflowPlan
import io.zer0.muse.data.agentbot.RoutineWorkflowStatus
import io.zer0.muse.data.agentbot.hasSameWorkflowPlan
import io.zer0.muse.data.agentbot.isSkillBacked
import io.zer0.muse.data.agentbot.isScopedSkillRoutine
import io.zer0.muse.tools.ToolDataPrivacy
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import java.util.UUID

internal const val MAX_ROUTINE_INPUT_CHARS = RoutineWorkflowPlan.MAX_VALUE_LENGTH

internal data class PhoneRoutinePreview(val routine: BotRoutineEntity, val input: String) {
    fun matches(other: PhoneRoutinePreview): Boolean = routine.hasSameWorkflowPlan(other.routine) && input == other.input
}

internal enum class PhoneRoutineDecision { STARTED, CHANGED, UNAVAILABLE }

internal data class PhoneWorkflowLocalRun(val sessionId: String, val title: String, val status: String)

internal class A2aWorkflowRunService(
    private val repository: AgentBotRepository,
    private val scheduler: BotTaskScheduler,
    private val enabled: () -> Boolean,
) {
    fun isEnabled(): Boolean = enabled()

    fun observeLocalRuns(): Flow<List<PhoneWorkflowLocalRun>> = repository.observeRemoteRoutineWorkflows().map { runs ->
        runs.map { PhoneWorkflowLocalRun(it.originSessionId, RoutineWorkflowPlan.decode(it.planJson)?.title.orEmpty(), it.status) }
    }

    suspend fun preview(task: A2aPhoneTask, input: String): PhoneRoutinePreview? {
        val request = task.routineRequest ?: return null
        if (!enabled() || ProcessWriteGate.restoring) return null
        val routine = repository.getRoutine(request.routineId)?.takeIf {
            it.enabled && it.runStepByStep && !it.isSkillBacked && !it.isScopedSkillRoutine
        } ?: return null
        if (!RoutineWorkflowPlan.isValid(RoutineWorkflowPlan.stepsFrom(routine.stepsSummary))) return null
        return PhoneRoutinePreview(routine, ToolDataPrivacy.redactText(input.trim()).take(MAX_ROUTINE_INPUT_CHARS))
    }

    suspend fun start(task: A2aPhoneTask, signingScope: String, preview: PhoneRoutinePreview, restoreGeneration: Long): Boolean {
        if (!enabled()) return false
        val run = repository.startRemoteRoutineWorkflow(
            preview.routine, preview.input, runId(task), RemoteRoutineAccess(task.owner, signingScope, task.grant), restoreGeneration,
        ) ?: return false
        check(run.firstTaskId.isNotBlank())
        scheduler.requestImmediateTick()
        return true
    }

    suspend fun project(task: A2aPhoneTask, connection: A2aConnection, includeRunId: Boolean): A2aTaskPageEntry? {
        if (!task.mayHaveWorkflowRun || task.owner != connection.id) return null
        if (ProcessWriteGate.restoring) throw A2aRpcFailure(A2aErrors.INTERNAL_ERROR, "phone data is being restored")
        val access = RemoteRoutineAccess(task.owner, connection.signingScope, task.grant)
        val run = repository.getRemoteRoutineWorkflow(runId(task), access) ?: return null
        val step = repository.remoteRoutineStepStatus(run)
        val status = when (run.status) {
            RoutineWorkflowStatus.SUCCEEDED, RoutineWorkflowStatus.PARTIAL -> A2aTaskState.COMPLETED
            RoutineWorkflowStatus.CANCELLED -> A2aTaskState.CANCELED
            RoutineWorkflowStatus.PAUSED, RoutineWorkflowStatus.NEEDS_REVIEW -> A2aTaskState.INPUT_REQUIRED
            RoutineWorkflowStatus.STOPPING -> A2aTaskState.WORKING
            RoutineWorkflowStatus.RUNNING -> when (step?.status) {
                BotTaskStatus.WAITING_APPROVAL -> A2aTaskState.AUTH_REQUIRED
                BotTaskStatus.NEEDS_USER -> A2aTaskState.INPUT_REQUIRED
                BotTaskStatus.QUEUED, BotTaskStatus.WAITING_RESOURCE -> A2aTaskState.SUBMITTED
                else -> A2aTaskState.WORKING
            }
            else -> A2aTaskState.FAILED
        }
        val message = when {
            run.status == RoutineWorkflowStatus.PARTIAL -> "The workflow completed with skipped steps."
            run.status == RoutineWorkflowStatus.STOPPING -> "The workflow is stopping."
            status == A2aTaskState.AUTH_REQUIRED || status == A2aTaskState.INPUT_REQUIRED -> "Open Muse on the phone to review the workflow."
            else -> null
        }
        return A2aTaskPageEntry(
            A2aTask(
                id = task.id, contextId = task.id, state = status, error = message,
                workflowRunId = run.runId.takeIf { includeRunId && connection.workflowRunGrant == task.grant },
            ),
            A2aTaskCursor(maxOf(task.updatedAt, run.updatedAt, step?.updatedAt ?: 0L), task.id),
        )
    }

    suspend fun cancel(task: A2aPhoneTask, connection: A2aConnection): A2aTask? {
        if (!task.mayHaveWorkflowRun || task.owner != connection.id || task.grant != connection.workflowRunGrant) return null
        val access = RemoteRoutineAccess(task.owner, connection.signingScope, task.grant)
        val run = repository.getRemoteRoutineWorkflow(runId(task), access) ?: return null
        if (!repository.requestRoutineWorkflowStop(run)) return null
        scheduler.requestImmediateTick()
        return project(task, connection, includeRunId = false)?.task
    }

    fun wakeScheduler() = scheduler.requestImmediateTick()

    private fun runId(task: A2aPhoneTask): String =
        UUID.nameUUIDFromBytes("a2a-workflow:${task.id}".toByteArray(Charsets.UTF_8)).toString()
}
