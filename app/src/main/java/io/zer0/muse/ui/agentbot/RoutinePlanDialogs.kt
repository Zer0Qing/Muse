package io.zer0.muse.ui.agentbot

import io.zer0.muse.ui.common.settings.SettingsSwitchRow
import androidx.compose.foundation.layout.PaddingValues
import io.zer0.muse.ui.common.form.MuseTextAction
import android.content.ClipData
import android.content.ClipboardManager
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.zer0.muse.R
import io.zer0.muse.data.agentbot.BotRoutineEntity
import io.zer0.muse.data.agentbot.BotTaskEntity
import io.zer0.muse.data.agentbot.RoutineWorkflowPlan
import io.zer0.muse.data.agentbot.RoutineWorkflowRun
import io.zer0.muse.data.agentbot.isSkillBacked
import io.zer0.muse.ui.common.feedback.MuseDialog
import io.zer0.muse.ui.common.feedback.MuseToast
import io.zer0.muse.ui.common.form.MuseTextField
import io.zer0.muse.ui.common.surface.MuseListItem
import io.zer0.muse.ui.theme.MuseDateFormats
import io.zer0.muse.ui.theme.MuseSpacing
import java.util.Date
import kotlinx.coroutines.launch

@Composable
internal fun RoutineStepsField(value: String, onChange: (String) -> Unit, enabled: Boolean, stepByStep: Boolean) {
    MuseTextField(
        value = value,
        onValueChange = onChange,
        enabled = enabled,
        modifier = Modifier.fillMaxWidth(),
        label = { Text(stringResource(if (stepByStep) R.string.routine_workflow_steps else R.string.agent_hub_routine_steps)) },
        supportingText = {
            Text(stringResource(if (stepByStep) R.string.routine_workflow_step_limit else R.string.agent_hub_routine_step_per_line))
        },
        maxLines = 8,
    )
}

@Composable
internal fun RoutineStepModeSwitch(value: Boolean, enabled: Boolean, onChange: (Boolean) -> Unit) {
    SettingsSwitchRow(
        title = stringResource(R.string.routine_workflow_mode),
        checked = value,
        onCheckedChange = onChange,
        enabled = enabled,
        contentPadding = PaddingValues(),
    )
}

@Composable
internal fun RoutinePlanEditorDialog(
    routine: BotRoutineEntity,
    onDismiss: () -> Unit,
    onSave: suspend (String, String, String, Boolean) -> Boolean,
) {
    var title by remember(routine.routineId) { mutableStateOf(routine.title) }
    var goal by remember(routine.routineId) { mutableStateOf(routine.goalPrompt) }
    var steps by remember(routine.routineId) { mutableStateOf(routine.stepsSummary) }
    var stepByStep by remember(routine.routineId) { mutableStateOf(routine.runStepByStep) }
    var saving by remember(routine.routineId) { mutableStateOf(false) }
    var failed by remember(routine.routineId) { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val routineIdLabel = stringResource(R.string.a2a_workflow_run_id)
    val copiedMessage = stringResource(R.string.chat_copied_toast)
    MuseDialog(
        onDismissRequest = { if (!saving) onDismiss() },
        title = stringResource(R.string.common_edit),
        content = {
            Column(verticalArrangement = Arrangement.spacedBy(MuseSpacing.sm)) {
                MuseTextField(
                    value = title,
                    onValueChange = { title = it },
                    modifier = Modifier.fillMaxWidth(),
                    enabled = !saving,
                    label = { Text(stringResource(R.string.common_name)) },
                    singleLine = true,
                )
                MuseTextField(
                    value = goal,
                    onValueChange = { goal = it },
                    modifier = Modifier.fillMaxWidth(),
                    enabled = !saving,
                    label = { Text(stringResource(R.string.agent_hub_routine_goal)) },
                    maxLines = 5,
                )
                if (!routine.isSkillBacked) RoutineStepModeSwitch(stepByStep, !saving) { stepByStep = it }
                RoutineStepsField(value = steps, onChange = { steps = it }, enabled = !saving, stepByStep = stepByStep)
                if (routine.runStepByStep && !routine.isSkillBacked) {
                    MuseTextAction(
                        text = stringResource(R.string.a2a_workflow_run_copy_id),
                        enabled = !saving,
                        onClick = {
                            val clipboard = context.getSystemService(ClipboardManager::class.java)
                            clipboard?.setPrimaryClip(ClipData.newPlainText(routineIdLabel, routine.routineId))
                            if (clipboard != null) MuseToast.show(copiedMessage)
                        },
                    )
                }
                if (failed) Text(stringResource(R.string.agent_hub_routine_plan_failed), color = MaterialTheme.colorScheme.error)
            }
        },
        confirmText = stringResource(R.string.common_save),
        confirmEnabled = !saving && title.isNotBlank() && goal.isNotBlank() &&
            (!stepByStep || RoutineWorkflowPlan.isValid(RoutineWorkflowPlan.stepsFrom(steps))),
        onConfirm = {
            if (!saving) {
                saving = true
                failed = false
                scope.launch {
                    try {
                        if (onSave(title, goal, steps, stepByStep)) onDismiss() else failed = true
                    } finally {
                        saving = false
                    }
                }
            }
        },
    )
}

@Composable
internal fun RoutineRunHistoryDialog(
    routine: BotRoutineEntity,
    viewModel: AgentBotViewModel,
    onDismiss: () -> Unit,
    onOpen: (String) -> Unit,
) {
    val tasks by remember(routine.routineId) { viewModel.observeRoutineRuns(routine) }.collectAsStateWithLifecycle(initialValue = emptyList())
    val workflows by remember(routine.routineId) { viewModel.observeRoutineWorkflows(routine) }
        .collectAsStateWithLifecycle(initialValue = emptyList())
    var selectedId by remember(routine.routineId) { mutableStateOf<String?>(null) }
    var runSearch by rememberSaveable(routine.routineId) { mutableStateOf("") }
    val selected = workflows.firstOrNull { it.runId == selectedId }
    if (selected != null) {
        RoutineWorkflowDetailsDialog(selected, viewModel, onDismiss = { selectedId = null }, onOpenTask = onOpen)
        return
    }
    val history = remember(tasks, workflows) {
        (tasks.map { RoutineHistoryItem.Task(it) } + workflows.map { RoutineHistoryItem.Workflow(it) })
            .sortedByDescending { it.createdAt }
    }
    val query = runSearch.trim()
    val shown = remember(history, query) {
        if (query.isEmpty()) history else history.filter {
            it is RoutineHistoryItem.Workflow && it.run.runId.contains(query, ignoreCase = true)
        }
    }
    val dateFormat = MuseDateFormats.dateTimeShort()
    MuseDialog(
        onDismissRequest = onDismiss,
        title = stringResource(R.string.agent_hub_routine_runs),
        content = {
            Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(MuseSpacing.sm)) {
                Text(routine.title, style = MaterialTheme.typography.titleSmall)
                if (workflows.isNotEmpty() || runSearch.isNotEmpty()) {
                    MuseTextField(
                        value = runSearch,
                        onValueChange = { runSearch = it.take(64) },
                        label = { Text(stringResource(R.string.routine_workflow_find_run)) },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                    )
                }
                if (shown.isEmpty()) {
                    Text(stringResource(
                        if (query.isEmpty()) R.string.agent_hub_routine_runs_empty else R.string.routine_workflow_lookup_no_match,
                    ))
                }
                shown.forEach { entry ->
                    when (entry) {
                        is RoutineHistoryItem.Task -> MuseListItem(
                            headlineContent = { Text(agentStatusLabel(entry.task.status)) },
                            supportingContent = { Text(dateFormat.format(Date(entry.createdAt))) },
                            onClick = { onOpen(entry.task.taskId) },
                        )
                        is RoutineHistoryItem.Workflow -> MuseListItem(
                            headlineContent = { Text(routineWorkflowStatus(entry.run)) },
                            supportingContent = { Text(dateFormat.format(Date(entry.createdAt))) },
                            onClick = { selectedId = entry.run.runId },
                        )
                    }
                }
            }
        },
        dismissText = stringResource(R.string.common_close),
    )
}

private sealed interface RoutineHistoryItem {
    val createdAt: Long

    data class Task(val task: BotTaskEntity) : RoutineHistoryItem {
        override val createdAt: Long get() = task.createdAt
    }

    data class Workflow(val run: RoutineWorkflowRun) : RoutineHistoryItem {
        override val createdAt: Long get() = run.createdAt
    }
}
