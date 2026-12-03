package io.zer0.muse.ui.agentbot

import io.zer0.muse.ui.common.form.MuseTextAction
import android.text.format.DateUtils
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import io.zer0.muse.R
import io.zer0.muse.data.agentbot.AgentBotUiState
import io.zer0.muse.data.agentbot.ApprovalStatus
import io.zer0.muse.data.agentbot.TaskHistoryEvent
import io.zer0.muse.data.agentbot.TaskHistorySource
import io.zer0.muse.data.agentbot.TaskHistoryStepStatus
import io.zer0.muse.data.agentbot.TaskRunModelUsage
import io.zer0.muse.data.agentbot.TaskRunStatus
import io.zer0.muse.tools.ToolDataPrivacy
import io.zer0.muse.ui.common.form.MuseTextField
import io.zer0.muse.ui.common.formatToolDuration
import io.zer0.muse.ui.common.surface.CardGroup
import io.zer0.muse.ui.common.surface.navigationItem
import io.zer0.muse.ui.theme.MuseSpacing

@Composable
internal fun AgentTaskHistory(details: AgentBotUiState.TaskDetails, onOpenOutput: (String) -> Unit) {
    if (details.outputRefs.isNotEmpty()) {
        CardGroup(title = { Text(stringResource(R.string.agent_history_outputs)) }) {
            for (target in details.outputRefs) {
                navigationItem(key = target, title = taskOutputName(target), onClick = { onOpenOutput(target) })
            }
        }
    }
    if (details.history.isEmpty()) return

    var query by remember(details.taskId) { mutableStateOf("") }
    var visibleCount by remember(details.taskId) { mutableIntStateOf(HISTORY_PAGE_SIZE) }
    val context = LocalContext.current
    val rows = details.history.asReversed().map { entry ->
        val time = DateUtils.formatDateTime(context, entry.at, DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_TIME)
        TaskHistoryLine(historyTitle(entry.event), historyDetails(entry.event), time)
    }
    val term = query.trim()
    val matches = if (term.isEmpty()) rows else rows.filter { row ->
        row.title.contains(term, ignoreCase = true) || row.details.any { it.contains(term, ignoreCase = true) } ||
            row.time.contains(term, ignoreCase = true)
    }
    Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(MuseSpacing.sm)) {
        Text(stringResource(R.string.agent_history_title), style = MaterialTheme.typography.titleSmall)
        if (rows.size > 1) {
            MuseTextField(
                value = query,
                onValueChange = {
                    query = it
                    visibleCount = HISTORY_PAGE_SIZE
                },
                modifier = Modifier.fillMaxWidth(),
                label = { Text(stringResource(R.string.agent_history_search)) },
                singleLine = true,
            )
        }
        if (matches.isEmpty()) {
            Text(stringResource(R.string.agent_history_no_matches), style = MaterialTheme.typography.bodySmall)
        }
        for (row in matches.take(visibleCount)) {
            Column {
                Text(row.title, style = MaterialTheme.typography.bodyMedium)
                Text(row.time, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                for (detail in row.details) {
                    Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
        if (matches.size > visibleCount) {
            MuseTextAction(text = stringResource(R.string.agent_history_show_earlier), onClick = { visibleCount += HISTORY_PAGE_SIZE })
        }
    }
}

private data class TaskHistoryLine(val title: String, val details: List<String>, val time: String)

@Composable
private fun historyTitle(event: TaskHistoryEvent): String = when (event) {
    TaskHistoryEvent.Planned -> stringResource(R.string.agent_history_planned)
    TaskHistoryEvent.InstructionsUpdated -> stringResource(R.string.agent_history_instructions_updated)
    is TaskHistoryEvent.RunStarted -> stringResource(R.string.agent_history_run_started, event.attempt)
    is TaskHistoryEvent.RunFinished -> stringResource(R.string.agent_history_run_finished, event.attempt, runStatus(event.status))
    is TaskHistoryEvent.Approval -> stringResource(approvalStatus(event.status))
    is TaskHistoryEvent.Step -> stringResource(R.string.agent_history_step, event.attempt, event.stepNumber)
    is TaskHistoryEvent.Review -> stringResource(R.string.agent_history_review, agentStatusLabel(event.status))
}

@Composable
private fun historyDetails(event: TaskHistoryEvent): List<String> = buildList {
    when (event) {
        is TaskHistoryEvent.Approval -> add(stringResource(sourceLabel(event.source)))
        is TaskHistoryEvent.Step -> {
            add(stringResource(sourceLabel(event.source)))
            add(stringResource(stepStatus(event.status)))
            event.durationMs?.let { add(stringResource(R.string.task_card_step_duration, formatToolDuration(it))) }
        }
        is TaskHistoryEvent.RunStarted -> event.usage?.let { addAll(usageDetails(it)) }
        is TaskHistoryEvent.RunFinished -> {
            event.durationMs?.let { add(stringResource(R.string.task_card_step_duration, formatToolDuration(it))) }
            addAll(usageDetails(event.usage))
        }
        TaskHistoryEvent.Planned, TaskHistoryEvent.InstructionsUpdated, is TaskHistoryEvent.Review -> Unit
    }
}

@Composable
private fun usageDetails(usage: TaskRunModelUsage): List<String> = buildList {
    if (usage.reportedResponses > 0) {
        add(stringResource(R.string.agent_history_usage, usage.inputTokens, usage.outputTokens))
    }
    if (usage.responses > usage.reportedResponses) {
        add(stringResource(R.string.agent_history_usage_coverage, usage.reportedResponses, usage.responses))
    }
}

@Composable
private fun runStatus(status: String): String = when (status) {
    TaskRunStatus.COMPLETED -> stringResource(R.string.agent_history_run_execution_ended)
    TaskRunStatus.WAITING_APPROVAL -> stringResource(R.string.agent_bot_status_waiting_approval)
    TaskRunStatus.WAITING_USER -> stringResource(R.string.agent_bot_status_needs_user)
    TaskRunStatus.WAITING_RESOURCE -> stringResource(R.string.agent_bot_status_waiting_resource)
    TaskRunStatus.CANCELLED -> stringResource(R.string.agent_bot_status_cancelled)
    TaskRunStatus.FAILED -> stringResource(R.string.agent_bot_status_failed)
    else -> stringResource(R.string.agent_bot_status_unknown)
}

private fun approvalStatus(status: String): Int = when (status) {
    ApprovalStatus.PENDING -> R.string.agent_history_approval_requested
    ApprovalStatus.APPROVED -> R.string.agent_history_approved
    ApprovalStatus.DENIED -> R.string.agent_history_denied
    ApprovalStatus.EXPIRED -> R.string.agent_history_approval_expired
    ApprovalStatus.INVALIDATED -> R.string.agent_history_approval_invalidated
    ApprovalStatus.CANCELLED -> R.string.agent_history_approval_cancelled
    else -> R.string.agent_bot_status_unknown
}

private fun stepStatus(status: TaskHistoryStepStatus): Int = when (status) {
    TaskHistoryStepStatus.RUNNING -> R.string.agent_bot_status_running
    TaskHistoryStepStatus.WAITING_APPROVAL -> R.string.agent_bot_status_waiting_approval
    TaskHistoryStepStatus.SUCCEEDED -> R.string.common_done
    TaskHistoryStepStatus.FAILED -> R.string.agent_bot_status_failed
    TaskHistoryStepStatus.UNCONFIRMED -> R.string.agent_bot_status_unknown
}

private fun sourceLabel(source: TaskHistorySource): Int = when (source) {
    TaskHistorySource.WORKSPACE -> R.string.agent_history_source_workspace
    TaskHistorySource.KNOWLEDGE -> R.string.agent_history_source_knowledge
    TaskHistorySource.MEMORY -> R.string.agent_history_source_memory
    TaskHistorySource.NETWORK -> R.string.agent_history_source_web
    TaskHistorySource.PHONE -> R.string.agent_history_source_phone
    TaskHistorySource.MCP -> R.string.agent_history_source_mcp
    TaskHistorySource.OTHER -> R.string.agent_history_source_tool
}

internal fun taskOutputName(reference: String): String =
    ToolDataPrivacy.redactText(reference.trimEnd('/', '\\').substringAfterLast('/').substringAfterLast('\\')).take(160)

private const val HISTORY_PAGE_SIZE = 20
