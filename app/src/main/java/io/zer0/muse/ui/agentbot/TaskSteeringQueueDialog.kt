package io.zer0.muse.ui.agentbot

import io.zer0.muse.ui.common.form.MuseTextAction
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.zer0.muse.R
import io.zer0.muse.data.agentbot.PendingTaskInstruction
import io.zer0.muse.data.agentbot.TaskSteeringTarget
import io.zer0.muse.ui.common.feedback.MuseDialog
import io.zer0.muse.ui.common.form.MuseTextField
import io.zer0.muse.ui.theme.MuseSpacing
import kotlinx.coroutines.launch

internal data class TaskSteeringSelection(
    val id: Long,
    val target: TaskSteeringTarget,
    val restoreGeneration: Long,
    val taskTitle: String,
)

internal sealed interface TaskSteeringQueueState {
    data object Loading : TaskSteeringQueueState
    data object Unavailable : TaskSteeringQueueState
    data class Ready(val instructions: List<PendingTaskInstruction>) : TaskSteeringQueueState
}

@Composable
internal fun TaskSteeringQueueDialog(selection: TaskSteeringSelection, viewModel: AgentBotViewModel) = key(selection.id) {
    val queue = remember(selection) { viewModel.observePendingSteering(selection) }
    val state by queue.collectAsStateWithLifecycle(initialValue = TaskSteeringQueueState.Loading)
    val scope = rememberCoroutineScope()
    var editing by remember { mutableStateOf<PendingTaskInstruction?>(null) }
    var draft by remember { mutableStateOf("") }
    var saving by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }

    fun update(instruction: PendingTaskInstruction, replacement: String?) {
        if (saving) return
        saving = true
        failed = false
        scope.launch {
            try {
                if (viewModel.updatePendingSteering(selection, instruction, replacement)) {
                    editing = null
                    draft = ""
                } else {
                    failed = true
                }
            } finally {
                saving = false
            }
        }
    }

    val selected = editing
    MuseDialog(
        title = stringResource(R.string.agent_task_steering_queue_title),
        onDismissRequest = viewModel::closeTaskSteeringQueue,
        dismissText = stringResource(if (selected == null) R.string.common_close else R.string.common_cancel),
        onDismiss = {
            if (selected == null) viewModel.closeTaskSteeringQueue()
            else {
                editing = null
                draft = ""
                failed = false
            }
        },
        confirmText = stringResource(R.string.common_save),
        onConfirm = selected?.let { instruction -> { update(instruction, draft) } },
        confirmEnabled = !saving && selected != null && draft.isNotBlank() && draft.trim() != selected.text,
        content = {
            Column(verticalArrangement = Arrangement.spacedBy(MuseSpacing.sm)) {
                if (selection.taskTitle.isNotBlank()) Text(selection.taskTitle, style = MaterialTheme.typography.titleSmall)
                when (val queueState = state) {
                    TaskSteeringQueueState.Loading -> Text(stringResource(R.string.agent_task_steering_queue_loading))
                    TaskSteeringQueueState.Unavailable -> Text(stringResource(R.string.agent_task_steering_queue_unavailable))
                    is TaskSteeringQueueState.Ready -> if (selected != null) {
                        MuseTextField(
                            value = draft,
                            onValueChange = { draft = it },
                            modifier = Modifier.fillMaxWidth(),
                            enabled = !saving,
                            maxLines = 6,
                            label = { Text(stringResource(R.string.agent_task_steering_edit)) },
                        )
                    } else if (queueState.instructions.isEmpty()) {
                        Text(stringResource(R.string.agent_task_steering_queue_empty))
                    } else {
                        queueState.instructions.forEach { instruction ->
                            key(instruction.id) {
                                Text(instruction.text, style = MaterialTheme.typography.bodyMedium)
                                Row(horizontalArrangement = Arrangement.spacedBy(MuseSpacing.sm)) {
                                    MuseTextAction(
                                        text = stringResource(R.string.agent_task_steering_edit),
                                        enabled = !saving,
                                        onClick = {
                                            editing = instruction
                                            draft = instruction.text
                                            failed = false
                                        },
                                    )
                                    MuseTextAction(
                                        text = stringResource(R.string.agent_task_steering_retract),
                                        enabled = !saving,
                                        onClick = { update(instruction, null) },
                                    )
                                }
                            }
                        }
                    }
                }
                if (failed) {
                    Text(stringResource(R.string.agent_task_steering_update_failed), color = MaterialTheme.colorScheme.error)
                }
            }
        },
    )
}
