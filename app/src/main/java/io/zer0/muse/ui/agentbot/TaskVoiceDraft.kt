package io.zer0.muse.ui.agentbot

import io.zer0.muse.data.agentbot.TaskSteeringTarget

internal data class TaskVoiceDraft(
    val requestId: Long,
    val target: TaskSteeringTarget,
    val scopeKey: String,
    val restoreGeneration: Long,
    val title: String,
    val text: String = "",
    val sending: Boolean = false,
    val sendFailed: Boolean = false,
    val targetUnavailable: Boolean = false,
)
