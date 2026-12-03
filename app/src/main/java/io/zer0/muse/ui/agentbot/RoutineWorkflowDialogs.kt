package io.zer0.muse.ui.agentbot

import io.zer0.muse.ui.common.form.MuseRadioIndicator
import io.zer0.muse.ui.common.form.MuseTextAction
import android.content.ClipData
import android.content.ClipboardManager
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.zer0.common.Logger
import io.zer0.common.resultOf
import io.zer0.muse.R
import io.zer0.muse.data.agentbot.AgentBotRepository
import io.zer0.muse.data.agentbot.BotRoutineEntity
import io.zer0.muse.data.agentbot.BotTaskEntity
import io.zer0.muse.data.agentbot.ROUTINE_WORKFLOW_STEP_PREFIX
import io.zer0.muse.data.agentbot.RoutineWorkflowDecision
import io.zer0.muse.data.agentbot.RoutineWorkflowIntervention
import io.zer0.muse.data.agentbot.RoutineWorkflowPlan
import io.zer0.muse.data.agentbot.RoutineWorkflowRun
import io.zer0.muse.data.agentbot.RoutineWorkflowStatus
import io.zer0.muse.ui.common.feedback.MuseDialog
import io.zer0.muse.ui.common.feedback.MuseToast
import io.zer0.muse.ui.common.form.MuseTextField
import io.zer0.muse.ui.common.state.MuseErrorStateBox
import io.zer0.muse.ui.common.state.MuseSpinner
import io.zer0.muse.ui.common.surface.MuseListItem
import io.zer0.muse.ui.theme.MuseDateFormats
import io.zer0.muse.ui.theme.MuseSpacing
import io.zer0.muse.tools.ToolDataPrivacy
import java.util.Date
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.catch
import org.koin.compose.koinInject

@Composable
internal fun RoutineWorkflowStartDialog(routine: BotRoutineEntity, onDismiss: () -> Unit, onRun: (String) -> Unit) {
    val steps = remember(routine.stepsSummary) { RoutineWorkflowPlan.stepsFrom(routine.stepsSummary) }
    var input by rememberSaveable(routine.routineId) { mutableStateOf("") }
    MuseDialog(
        title = routine.title,
        onDismissRequest = onDismiss,
        content = {
            Column(verticalArrangement = Arrangement.spacedBy(MuseSpacing.sm)) {
                steps.forEachIndexed { index, step ->
                    Text(stringResource(R.string.workflow_recovery_step, index + 1, step))
                }
                MuseTextField(
                    value = input,
                    onValueChange = { input = it.take(RoutineWorkflowPlan.MAX_VALUE_LENGTH) },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text(stringResource(R.string.routine_workflow_input)) },
                    maxLines = 5,
                )
            }
        },
        confirmText = stringResource(R.string.agent_hub_routines_run_now),
        confirmEnabled = RoutineWorkflowPlan.isValid(steps),
        onConfirm = { onRun(input) },
        dismissText = stringResource(R.string.common_cancel),
        onDismiss = onDismiss,
    )
}

@Composable
internal fun routineWorkflowStatus(run: RoutineWorkflowRun): String = when {
    run.status == RoutineWorkflowStatus.PAUSED -> stringResource(R.string.routine_workflow_paused)
    run.status == RoutineWorkflowStatus.RUNNING && run.pauseRequested -> stringResource(R.string.routine_workflow_pausing)
    else -> agentStatusLabel(run.status)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun RoutineWorkflowDetailsDialog(
    run: RoutineWorkflowRun,
    viewModel: AgentBotViewModel,
    onDismiss: () -> Unit,
    onOpenTask: (String) -> Unit,
) {
    val tasks by remember(run.runId) { viewModel.observeRoutineWorkflowTasks(run) }.collectAsStateWithLifecycle(initialValue = emptyList())
    RoutineWorkflowDetailsDialog(run, tasks, onDismiss, viewModel, onOpenTask)
}

@Composable
internal fun RoutineWorkflowNotificationDialog(
    sessionId: String,
    runId: String,
    onDismiss: () -> Unit,
    repository: AgentBotRepository = koinInject(),
) = key(sessionId, runId) {
    var retry by remember { mutableStateOf(0) }
    val state by produceState<RoutineResultState>(RoutineResultState.Loading, repository, retry) {
        value = RoutineResultState.Loading
        resultOf {
            repository.observeLocalRoutineResult(sessionId, runId).collect { run ->
                value = if (run == null) RoutineResultState.Missing else RoutineResultState.Found(run)
            }
        }.onError { _, error ->
            Logger.w("RoutineWorkflow", "无法读取通知对应的运行记录", error)
            value = RoutineResultState.Failed
        }
    }
    val current = state
    if (current is RoutineResultState.Found) {
        val run = current.run
        val taskFlow = remember(repository, run.botId) {
            repository.observeRoutineWorkflowTasks(run.botId, run.originSessionId, run.runId).catch { error ->
                Logger.w("RoutineWorkflow", "无法读取运行步骤记录", error)
                emit(emptyList())
            }
        }
        val tasks by taskFlow.collectAsStateWithLifecycle(initialValue = emptyList())
        RoutineWorkflowDetailsDialog(run, tasks, onDismiss)
    } else {
        MuseDialog(
            title = stringResource(R.string.agent_hub_routine_runs),
            onDismissRequest = onDismiss,
            content = {
                when (current) {
                    RoutineResultState.Loading -> MuseSpinner()
                    RoutineResultState.Missing -> Text(stringResource(R.string.routine_workflow_result_unavailable))
                    RoutineResultState.Failed -> MuseErrorStateBox(
                        message = stringResource(R.string.common_load_failed), onRetry = { retry++ },
                    )
                    is RoutineResultState.Found -> Unit
                }
            },
            dismissText = stringResource(R.string.common_close),
            onDismiss = onDismiss,
        )
    }
}

private sealed interface RoutineResultState {
    data object Loading : RoutineResultState
    data object Missing : RoutineResultState
    data object Failed : RoutineResultState
    data class Found(val run: RoutineWorkflowRun) : RoutineResultState
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RoutineWorkflowDetailsDialog(
    run: RoutineWorkflowRun,
    tasks: List<BotTaskEntity>,
    onDismiss: () -> Unit,
    viewModel: AgentBotViewModel? = null,
    onOpenTask: ((String) -> Unit)? = null,
) {
    val plan = remember(run.planJson) { RoutineWorkflowPlan.decode(run.planJson) }
    val attempts = remember(run.runId, tasks) {
        val prefix = "$ROUTINE_WORKFLOW_STEP_PREFIX${run.runId}:"
        tasks.groupBy { it.requestMessageId.removePrefix(prefix).substringBefore(':').toIntOrNull() }
    }
    val decisions = remember(run.interventionsJson) { RoutineWorkflowIntervention.decode(run.interventionsJson).groupBy { it.stepIndex } }
    val scope = rememberCoroutineScope()
    var showReview by remember(run.currentTaskId, run.stepIndex) { mutableStateOf(false) }
    var showStop by remember(run.runId) { mutableStateOf(false) }
    var saving by remember(run.runId) { mutableStateOf(false) }
    var failed by remember(run.runId) { mutableStateOf(false) }
    val dateFormat = MuseDateFormats.dateTimeShort()
    val context = LocalContext.current
    val runLabel = stringResource(R.string.workflow_recovery_run_label)

    fun submit(change: suspend () -> Boolean) {
        if (saving) return
        saving = true
        failed = false
        scope.launch {
            try {
                failed = !change()
            } finally {
                saving = false
            }
        }
    }

    MuseDialog(
        title = plan?.title ?: stringResource(R.string.agent_hub_routine_runs),
        onDismissRequest = { if (!saving) onDismiss() },
        content = {
            Column(verticalArrangement = Arrangement.spacedBy(MuseSpacing.sm)) {
                Text(routineWorkflowStatus(run), style = MaterialTheme.typography.labelMedium)
                Text(dateFormat.format(Date(run.createdAt)), style = MaterialTheme.typography.bodySmall)
                if (plan == null) {
                    Text(stringResource(R.string.routine_workflow_read_failed))
                } else {
                    plan.steps.forEachIndexed { index, step ->
                        Text(
                            stringResource(R.string.workflow_recovery_step, index + 1, ToolDataPrivacy.redactText(step)),
                            style = MaterialTheme.typography.titleSmall,
                        )
                        for (task in attempts[index].orEmpty()) {
                            MuseListItem(
                                headlineContent = { Text(agentStatusLabel(task.status)) },
                                supportingContent = { Text(dateFormat.format(Date(task.createdAt))) },
                                onClick = onOpenTask?.let { open -> { open(task.taskId) } },
                            )
                        }
                        for (decision in decisions[index].orEmpty()) {
                            val label = when (decision.decision) {
                                RoutineWorkflowDecision.SUPPLY_RESULT -> R.string.routine_workflow_result_entered
                                RoutineWorkflowDecision.SKIP -> R.string.routine_workflow_step_skipped
                                RoutineWorkflowDecision.RETRY -> R.string.routine_workflow_retry_confirmed
                            }
                            Text(stringResource(label), style = MaterialTheme.typography.labelMedium)
                            if (decision.result.isNotBlank()) Text(decision.result, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
                if (run.previousResult.isNotBlank()) {
                    Text(stringResource(R.string.routine_workflow_result), style = MaterialTheme.typography.titleSmall)
                    Text(run.previousResult, style = MaterialTheme.typography.bodySmall)
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(MuseSpacing.sm)) {
                    if (RoutineWorkflowStatus.hasSummary(run.status)) {
                        MuseTextAction(
                            text = stringResource(R.string.workflow_recovery_copy_run),
                            onClick = {
                            val clipboard = context.getSystemService(ClipboardManager::class.java)
                            clipboard?.setPrimaryClip(ClipData.newPlainText(runLabel, run.runId))
                            if (clipboard != null) MuseToast.show(context.getString(R.string.chat_copied_toast))
                        },
                        )
                    }
                    if (viewModel != null && run.status == RoutineWorkflowStatus.NEEDS_REVIEW && plan != null) {
                        MuseTextAction(text = stringResource(R.string.workflow_recovery_review_step), onClick = { showReview = true }, enabled = !saving)
                    }
                    val canPause = run.status == RoutineWorkflowStatus.RUNNING
                    val canResume = run.status == RoutineWorkflowStatus.PAUSED || canPause && run.pauseRequested
                    if (viewModel != null && (canPause || canResume)) {
                        MuseTextAction(
                            text = stringResource(if (canResume) R.string.workflow_recovery_continue else R.string.routine_workflow_pause),
                            onClick = { submit { viewModel.pauseRoutineWorkflow(run, paused = !canResume) } },
                            enabled = !saving && plan != null,
                        )
                    }
                    if (viewModel != null && run.status in setOf(RoutineWorkflowStatus.RUNNING, RoutineWorkflowStatus.PAUSED, RoutineWorkflowStatus.NEEDS_REVIEW)) {
                        MuseTextAction(text = stringResource(R.string.routine_workflow_stop), onClick = { showStop = true }, enabled = !saving)
                    }
                }
                if (failed) Text(stringResource(R.string.routine_workflow_update_failed), color = MaterialTheme.colorScheme.error)
            }
        },
        dismissText = stringResource(R.string.common_close),
        onDismiss = { if (!saving) onDismiss() },
    )
    if (viewModel != null && showReview && run.status == RoutineWorkflowStatus.NEEDS_REVIEW) {
        RoutineWorkflowStepReviewDialog(onDismiss = { showReview = false }) { decision, text ->
            showReview = false
            submit { viewModel.decideRoutineWorkflow(run, decision, text) }
        }
    }
    if (viewModel != null && showStop) {
        MuseDialog(
            title = stringResource(R.string.routine_workflow_stop),
            onDismissRequest = { showStop = false },
            content = { Text(stringResource(R.string.routine_workflow_stop_message)) },
            dismissText = stringResource(R.string.common_cancel),
            onDismiss = { showStop = false },
            confirmText = stringResource(R.string.routine_workflow_stop),
            onConfirm = {
                showStop = false
                submit { viewModel.stopRoutineWorkflow(run) }
            },
        )
    }
}

@Composable
private fun RoutineWorkflowStepReviewDialog(onDismiss: () -> Unit, onSave: (RoutineWorkflowDecision, String) -> Unit) {
    var choice by remember { mutableStateOf<RoutineWorkflowDecision?>(null) }
    var text by remember { mutableStateOf("") }
    val selected = choice
    MuseDialog(
        title = stringResource(R.string.workflow_recovery_review_step),
        onDismissRequest = onDismiss,
        content = {
            Column(verticalArrangement = Arrangement.spacedBy(MuseSpacing.sm)) {
                Text(stringResource(R.string.routine_workflow_review_message))
                RoutineWorkflowDecision.entries.forEach { option ->
                    val label = when (option) {
                        RoutineWorkflowDecision.SUPPLY_RESULT -> R.string.workflow_recovery_supply
                        RoutineWorkflowDecision.SKIP -> R.string.workflow_recovery_skip
                        RoutineWorkflowDecision.RETRY -> R.string.workflow_recovery_retry
                    }
                    MuseListItem(
                        headlineContent = { Text(stringResource(label)) },
                        trailingContent = { MuseRadioIndicator(selected = selected == option) },
                        onClick = { choice = option },
                    )
                }
                if (selected == RoutineWorkflowDecision.SUPPLY_RESULT) {
                    MuseTextField(
                        value = text,
                        onValueChange = { text = it.take(RoutineWorkflowPlan.MAX_VALUE_LENGTH) },
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text(stringResource(R.string.workflow_recovery_result_label)) },
                        maxLines = 5,
                    )
                }
            }
        },
        confirmText = stringResource(R.string.workflow_recovery_save),
        confirmEnabled = selected != null && (selected != RoutineWorkflowDecision.SUPPLY_RESULT || text.isNotBlank()),
        onConfirm = { if (selected != null) onSave(selected, text) },
        dismissText = stringResource(R.string.common_cancel),
        onDismiss = onDismiss,
    )
}
