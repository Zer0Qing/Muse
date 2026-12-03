package io.zer0.muse.data.agentbot

import io.zer0.muse.tools.WorkspaceTool

data class TaskHistoryEntry(val at: Long, val event: TaskHistoryEvent)

sealed interface TaskHistoryEvent {
    data object Planned : TaskHistoryEvent
    data object InstructionsUpdated : TaskHistoryEvent
    data class RunStarted(val attempt: Int, val usage: TaskRunModelUsage?) : TaskHistoryEvent
    data class RunFinished(val attempt: Int, val status: String, val durationMs: Long?, val usage: TaskRunModelUsage) : TaskHistoryEvent
    data class Approval(val source: TaskHistorySource, val status: String) : TaskHistoryEvent
    data class Step(
        val attempt: Int,
        val stepNumber: Int,
        val source: TaskHistorySource,
        val status: TaskHistoryStepStatus,
        val durationMs: Long?,
    ) : TaskHistoryEvent
    data class Review(val status: String) : TaskHistoryEvent
}

enum class TaskHistorySource { WORKSPACE, KNOWLEDGE, MEMORY, NETWORK, PHONE, MCP, OTHER }

enum class TaskHistoryStepStatus { RUNNING, WAITING_APPROVAL, SUCCEEDED, FAILED, UNCONFIRMED }

internal data class TaskHistorySnapshot(
    val task: BotTaskEntity,
    val latestRun: TaskRunEntity?,
    val latestReview: ReviewDecision?,
    val entries: List<TaskHistoryEntry>,
)

internal fun buildTaskHistory(
    task: BotTaskEntity,
    runs: List<TaskRunEntity>,
    steps: List<TaskStepEntity>,
    approvals: List<ApprovalRequestEntity>,
    events: List<BotEventEntity>,
): TaskHistorySnapshot {
    val runIndex = runs.filter { it.taskId == task.taskId }.associateBy { it.runId }
    val ownedApprovals = approvals.filter {
        it.taskId == task.taskId && it.botId == task.botId && it.originSessionId == task.originSessionId &&
            (it.runId.isBlank() || it.runId in runIndex)
    }
    val waitingSteps = ownedApprovals.filter { it.status == ApprovalStatus.PENDING }.mapTo(hashSetOf()) { it.stepId }
    val orderedEvents = events.filter {
        it.taskId == task.taskId && it.botId == task.botId && it.originSessionId == task.originSessionId &&
            (it.runId.isBlank() || it.runId in runIndex)
    }.sortedBy { it.sequence }
    val reviews = orderedEvents.filter { it.kind == BotEventKind.REVIEW_READY }.mapNotNull { event ->
        val run = runIndex[event.runId] ?: return@mapNotNull null
        val decision = ReviewDecision.decode(event.payloadRef) ?: return@mapNotNull null
        (event to decision).takeIf { decision.taskRevision == run.taskRevision }
    }

    val entries = buildList {
        fun append(time: Long, event: TaskHistoryEvent) {
            if (time > 0L) add(TaskHistoryEntry(time, event))
        }
        append(task.createdAt, TaskHistoryEvent.Planned)
        for (run in runIndex.values.sortedBy { it.attempt }) {
            append(run.startedAt, TaskHistoryEvent.RunStarted(run.attempt, run.modelUsage.takeIf { run.finishedAt == 0L }))
        }
        for (approval in ownedApprovals) {
            val source = historySource(approval.toolName)
            append(approval.readyAt.takeIf { it > 0L } ?: approval.createdAt, TaskHistoryEvent.Approval(source, ApprovalStatus.PENDING))
            if (ApprovalStatus.isSettled(approval.status)) {
                append(approval.resolvedAt, TaskHistoryEvent.Approval(source, approval.status))
            }
        }
        for (step in steps.sortedBy { it.stepIndex }) {
            val run = runIndex[step.runId] ?: continue
            val status = when (step.status) {
                StepExecutionStatus.SUCCEEDED -> TaskHistoryStepStatus.SUCCEEDED
                StepExecutionStatus.FAILED -> TaskHistoryStepStatus.FAILED
                StepExecutionStatus.RUNNING -> when {
                    step.stepId in waitingSteps -> TaskHistoryStepStatus.WAITING_APPROVAL
                    run.finishedAt > 0L -> TaskHistoryStepStatus.UNCONFIRMED
                    else -> TaskHistoryStepStatus.RUNNING
                }
                else -> TaskHistoryStepStatus.UNCONFIRMED
            }
            append(step.startedAt, TaskHistoryEvent.Step(
                run.attempt, step.stepIndex + 1, historySource(step.toolName), status, elapsed(step.startedAt, step.finishedAt),
            ))
        }
        for (run in runIndex.values) {
            append(run.finishedAt, TaskHistoryEvent.RunFinished(
                run.attempt, run.status, elapsed(run.startedAt, run.finishedAt), run.modelUsage,
            ))
        }
        for (event in orderedEvents) {
            if (event.kind == BotEventKind.TASK_STEERED || event.kind == BotEventKind.TASK_USER_DECISION) {
                append(event.createdAt, TaskHistoryEvent.InstructionsUpdated)
            }
        }
        for ((event, decision) in reviews) append(event.createdAt, TaskHistoryEvent.Review(decision.finalState))
    }.sortedBy { it.at }

    val latestRun = runIndex.values.maxByOrNull { it.attempt }
    val latestReview = reviews.lastOrNull { (event) -> event.runId == latestRun?.runId }?.second
    return TaskHistorySnapshot(task, latestRun, latestReview, entries)
}

private fun elapsed(start: Long, end: Long): Long? = if (start > 0L && end >= start) end - start else null

private fun historySource(tool: String): TaskHistorySource = when {
    tool in workspaceTools -> TaskHistorySource.WORKSPACE
    tool in knowledgeTools -> TaskHistorySource.KNOWLEDGE
    tool == "search_memory" || tool == "memory_search" -> TaskHistorySource.MEMORY
    tool in networkTools -> TaskHistorySource.NETWORK
    tool.startsWith("screen_") || tool.startsWith("virtual_screen") || tool in phoneTools -> TaskHistorySource.PHONE
    tool.startsWith("mcp_") && "__" in tool -> TaskHistorySource.MCP
    else -> TaskHistorySource.OTHER
}

private val workspaceTools = setOf(WorkspaceTool.NAME_READ, WorkspaceTool.NAME_WRITE, WorkspaceTool.NAME_EDIT, WorkspaceTool.NAME_LIST, WorkspaceTool.NAME_GREP, WorkspaceTool.NAME_DELETE, WorkspaceTool.NAME_MKDIR, WorkspaceTool.NAME_MOVE, WorkspaceTool.NAME_COPY, WorkspaceTool.NAME_MOUNTS)
private val knowledgeTools = setOf("knowledge_search", "knowledge_list", "knowledge_read", "knowledge_read_chunk")
private val networkTools = setOf("web_search", "web_fetch", "fetch_url", "web_read")
private val phoneTools = setOf("app_launch", "ui_agent", "automation_workflow")
