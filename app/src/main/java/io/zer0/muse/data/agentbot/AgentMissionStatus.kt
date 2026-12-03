package io.zer0.muse.data.agentbot

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal data class AgentMissionStatus(
    val taskId: String,
    val goal: String,
    val currentTaskStatus: String?,
    val run: TaskRunEntity?,
    val stepsDone: Int,
    val stepsTotal: Int,
    val reviewStatus: String?,
    val reviewedSummary: String,
) {
    fun toToolResult(): String = buildJsonObject {
        put("task_id", taskId)
        put("goal", goal)
        if (currentTaskStatus != null) put("current_task_status", currentTaskStatus)
        put("has_run", run != null)
        run?.let {
            put("run_id", it.runId)
            put("attempt", it.attempt)
            put("run_status", it.status)
            if (it.startedAt > 0) put("started_at_ms", it.startedAt)
            if (it.finishedAt > 0) put("finished_at_ms", it.finishedAt)
            put("steps_done", stepsDone)
            put("steps_total", stepsTotal)
        }
        if (reviewStatus != null) put("review_status", reviewStatus)
        if (reviewedSummary.isNotBlank()) put("reviewed_summary", reviewedSummary)
    }.toString()
}
