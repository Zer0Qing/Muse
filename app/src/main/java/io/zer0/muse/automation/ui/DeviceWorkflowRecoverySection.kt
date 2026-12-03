package io.zer0.muse.automation.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.text.format.DateUtils
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.zer0.common.Logger
import io.zer0.common.resultOf
import io.zer0.muse.R
import io.zer0.muse.automation.tools.AutomationWorkflowBindings
import io.zer0.muse.automation.tools.DeviceWorkflowPause
import io.zer0.muse.automation.tools.DeviceWorkflowRecovery
import io.zer0.muse.automation.tools.DeviceWorkflowResolution
import io.zer0.muse.automation.tools.WORKFLOW_MAX_BOUND_TEXT
import io.zer0.muse.ui.common.feedback.MuseDialog
import io.zer0.muse.ui.common.feedback.MuseToast
import io.zer0.muse.ui.common.form.MuseTextField
import io.zer0.muse.ui.common.surface.CardGroup
import io.zer0.muse.ui.common.surface.actionItem
import io.zer0.muse.ui.common.surface.navigationItem
import io.zer0.muse.ui.theme.MuseSpacing
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.launch
import org.koin.core.context.GlobalContext

@Composable
internal fun DeviceWorkflowRecoverySection() {
    val recovery = remember { GlobalContext.getOrNull()?.getOrNull<DeviceWorkflowRecovery>() } ?: return
    val context = LocalContext.current
    var selected by remember { mutableStateOf<DeviceWorkflowPause?>(null) }
    var attempt by remember { mutableIntStateOf(0) }
    var failed by remember { mutableStateOf(false) }
    val pendingFlow = remember(recovery, attempt) {
        recovery.observePending().catch { error ->
            Logger.w("WorkflowRecovery", "Unable to load pending device workflows: ${error.javaClass.simpleName}")
            failed = true
        }
    }
    val pending by pendingFlow.collectAsStateWithLifecycle(initialValue = emptyList())
    CardGroup(title = { Text(stringResource(R.string.workflow_recovery_title)) }) {
        when {
            failed -> {
                item(headlineContent = { Text(stringResource(R.string.workflow_recovery_load_failed)) })
                actionItem(
                    title = stringResource(R.string.common_retry),
                    onClick = {
                        failed = false
                        attempt++
                    },
                )
            }
            pending.isEmpty() -> item(headlineContent = { Text(stringResource(R.string.workflow_recovery_empty)) })
            else -> for (pause in pending) {
                val timestamp = DateUtils.formatDateTime(
                    context, pause.recordedAt, DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_TIME,
                )
                navigationItem(
                    key = pause.checkpointId,
                    title = workflowStepTitle(pause),
                    subtitle = stringResource(R.string.workflow_recovery_run_date, pause.runId.takeLast(8), timestamp),
                    onClick = { selected = pause },
                )
            }
        }
    }
    selected?.let { pause -> WorkflowResolutionDialog(pause, recovery, onClose = { selected = null }) }
}

@Composable
internal fun WorkflowResolutionDialog(
    pause: DeviceWorkflowPause,
    recovery: DeviceWorkflowRecovery,
    inTaskDetails: Boolean = false,
    onClose: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var resolution by remember(pause.checkpointId) { mutableStateOf<DeviceWorkflowResolution?>(null) }
    var text by remember(pause.checkpointId) { mutableStateOf("") }
    var saving by remember(pause.checkpointId) { mutableStateOf(false) }
    val chosen = resolution
    val canSave = chosen != null && !saving &&
        (chosen != DeviceWorkflowResolution.SUPPLY_TEXT || AutomationWorkflowBindings.validText(text) != null)
    val clipLabel = stringResource(R.string.workflow_recovery_run_label)

    MuseDialog(
        title = workflowStepTitle(pause),
        onDismissRequest = { if (!saving) onClose() },
        content = {
            Column(verticalArrangement = Arrangement.spacedBy(MuseSpacing.sm)) {
                Text(stringResource(
                    if (pause.outcomeUnknown) R.string.workflow_recovery_unknown else R.string.workflow_recovery_incomplete,
                ))
                CardGroup {
                    for (option in DeviceWorkflowResolution.entries) {
                        item(
                            key = option,
                            onClick = { if (!saving) resolution = option },
                            headlineContent = { Text(stringResource(resolutionLabel(option))) },
                            trailingContent = { RadioButton(selected = chosen == option, onClick = null, enabled = !saving) },
                        )
                    }
                }
                if (chosen == DeviceWorkflowResolution.SUPPLY_TEXT) {
                    MuseTextField(
                        value = text,
                        onValueChange = { text = it.take(WORKFLOW_MAX_BOUND_TEXT) },
                        label = { Text(stringResource(R.string.workflow_recovery_result_label)) },
                        supportingText = { Text(stringResource(R.string.workflow_recovery_result_hint)) },
                        enabled = !saving,
                        maxLines = 5,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                TextButton(onClick = {
                    val clipboard = context.getSystemService(ClipboardManager::class.java)
                    clipboard?.setPrimaryClip(ClipData.newPlainText(clipLabel, pause.runId))
                    if (clipboard != null) MuseToast.show(context.getString(R.string.chat_copied_toast))
                }) { Text(stringResource(R.string.workflow_recovery_copy_run)) }
            }
        },
        confirmText = stringResource(R.string.workflow_recovery_save),
        confirmEnabled = canSave,
        onConfirm = {
            if (chosen != null && canSave) {
                saving = true
                scope.launch {
                    try {
                        resultOf { recovery.settle(pause, chosen, text) }
                            .onSuccess { saved ->
                                if (!saved) {
                                    MuseToast.show(context.getString(R.string.workflow_recovery_stale))
                                } else if (!inTaskDetails) {
                                    MuseToast.show(context.getString(R.string.workflow_recovery_saved))
                                }
                                onClose()
                            }
                            .onError { _, error ->
                                Logger.w("WorkflowRecovery", "Unable to save workflow decision: ${error?.javaClass?.simpleName}")
                                MuseToast.show(context.getString(R.string.workflow_recovery_save_failed))
                            }
                    } finally {
                        saving = false
                    }
                }
            }
        },
    )
}

@Composable
private fun workflowStepTitle(pause: DeviceWorkflowPause): String {
    val action = stringResource(when (pause.action) {
        "launch", "virtual_launch" -> R.string.workflow_recovery_action_launch
        "tap_text", "virtual_tap", "virtual_tap_text" -> R.string.workflow_recovery_action_tap
        "input_text", "virtual_text" -> R.string.workflow_recovery_action_input
        "read", "virtual_read" -> R.string.workflow_recovery_action_read
        "node_script" -> R.string.workflow_recovery_action_script
        "wait", "virtual_wait" -> R.string.workflow_recovery_action_wait
        "swipe", "virtual_swipe" -> R.string.workflow_recovery_action_swipe
        else -> R.string.workflow_recovery_action_device
    })
    return stringResource(R.string.workflow_recovery_step, pause.stepIndex + 1, action)
}

private fun resolutionLabel(resolution: DeviceWorkflowResolution): Int = when (resolution) {
    DeviceWorkflowResolution.SKIP -> R.string.workflow_recovery_skip
    DeviceWorkflowResolution.SUPPLY_TEXT -> R.string.workflow_recovery_supply
    DeviceWorkflowResolution.RETRY -> R.string.workflow_recovery_retry
}
