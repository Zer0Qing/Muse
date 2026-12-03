package io.zer0.muse.data.agentbot

internal data class TaskSteeringTarget(val taskId: String, val botId: String, val sessionId: String, val revision: Int) {
    fun accepts(task: BotTaskEntity): Boolean = task.taskId == taskId && task.botId == botId &&
        task.originSessionId == sessionId && task.revision == revision &&
        task.status != BotTaskStatus.CANCEL_REQUESTED && !BotTaskStatus.isTerminal(task.status)

    companion object {
        fun from(task: BotTaskEntity) = TaskSteeringTarget(task.taskId, task.botId, task.originSessionId, task.revision)
    }
}

internal data class PendingTaskInstruction(
    val id: Long,
    val text: String,
    val editVersion: Int = 0,
    val runId: String? = null,
)

internal data class PendingTaskSteering(
    val target: TaskSteeringTarget,
    val restoreGeneration: Long,
    val instructions: List<PendingTaskInstruction>,
)
