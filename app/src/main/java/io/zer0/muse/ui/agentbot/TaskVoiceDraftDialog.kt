package io.zer0.muse.ui.agentbot

import io.zer0.muse.ui.common.form.MuseTextAction
import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.core.content.ContextCompat
import io.zer0.muse.R
import io.zer0.muse.asr.ASRState
import io.zer0.muse.asr.ASRStatus
import io.zer0.muse.asr.AsrProviderType
import io.zer0.muse.ui.common.feedback.MuseDialog
import io.zer0.muse.ui.common.form.MuseTextField
import io.zer0.muse.ui.speech.SpeechInput
import io.zer0.muse.ui.theme.MuseSpacing
import io.zer0.muse.util.launchSafely

@Composable
internal fun TaskVoiceDraftDialog(
    draft: TaskVoiceDraft,
    asr: ASRState,
    provider: AsrProviderType,
    viewModel: AgentBotViewModel,
) = key(draft.requestId) {
    val context = LocalContext.current
    val request = draft.requestId
    val useApi = viewModel.shouldUseApiRecording()
    val unavailable = stringResource(R.string.agent_hub_voice_unavailable)
    val prompt = stringResource(R.string.agent_hub_voice_recording)
    var waitingForSystem by rememberSaveable { mutableStateOf(false) }
    var recordingError by remember { mutableStateOf<String?>(null) }
    val speech = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        waitingForSystem = false
        SpeechInput.parseResult(result.resultCode, result.data?.extras)?.let { viewModel.applyTaskSystemVoiceDraft(request, it) }
    }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        recordingError = if (granted) null else context.getString(R.string.chat_err_mic_permission)
    }
    val unlockDraft = !draft.sending && !asr.isRecording && !waitingForSystem
    val asrError = asr.errorMessage?.takeIf { asr.status == ASRStatus.Error }

    MuseDialog(
        title = stringResource(R.string.agent_steer_voice_title),
        onDismissRequest = { if (!draft.sending) viewModel.dismissTaskVoiceDraft(request) },
        content = {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(MuseSpacing.sm)) {
                if (draft.title.isNotBlank()) Text(draft.title, style = MaterialTheme.typography.titleSmall)
                MuseTextField(
                    value = draft.text,
                    onValueChange = { viewModel.editTaskVoiceDraft(request, it) },
                    modifier = Modifier.fillMaxWidth(),
                    enabled = unlockDraft,
                    placeholder = { Text(stringResource(R.string.agent_hub_mission_steer_hint)) },
                    maxLines = 6,
                )
                Text(
                    stringResource(when {
                        !useApi -> R.string.agent_steer_voice_system
                        provider == AsrProviderType.LOCAL_SENSEVOICE -> R.string.agent_steer_voice_local
                        else -> R.string.agent_steer_voice_cloud
                    }),
                    style = MaterialTheme.typography.bodySmall,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(MuseSpacing.sm)) {
                    MuseTextAction(
                        text = stringResource(if (asr.isRecording) R.string.voice_stop_recording else R.string.agent_steer_voice_start),
                        enabled = !draft.sending && !draft.targetUnavailable && !waitingForSystem && asr.status != ASRStatus.Stopping,
                        onClick = {
                            recordingError = null
                            when {
                                asr.isRecording -> viewModel.stopTaskVoiceRecording(request)
                                !useApi -> {
                                    if (!SpeechInput.isAvailable(context)) {
                                        recordingError = unavailable
                                    } else {
                                        waitingForSystem = speech.launchSafely(SpeechInput.createIntent(prompt), context, unavailable)
                                    }
                                }
                                ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED -> {
                                    permission.launchSafely(Manifest.permission.RECORD_AUDIO, context)
                                }
                                !viewModel.startTaskVoiceRecording(request) -> {
                                    recordingError = viewModel.asrState.value.errorMessage ?: unavailable
                                }
                                else -> Unit
                            }
                        },
                    )
                    if (asr.isRecording) {
                        MuseTextAction(text = stringResource(R.string.agent_steer_voice_cancel_recording), onClick = { viewModel.cancelTaskVoiceRecording(request) })
                    }
                }
                if (asr.status == ASRStatus.Stopping) Text(stringResource(R.string.agent_steer_voice_transcribing))
                val failure = when {
                    draft.sendFailed || draft.targetUnavailable -> stringResource(R.string.agent_steer_voice_send_failed)
                    else -> asrError ?: recordingError
                }
                if (failure != null) Text(failure, color = MaterialTheme.colorScheme.error)
            }
        },
        confirmText = stringResource(R.string.agent_hub_mission_steer_send),
        confirmEnabled = unlockDraft && !draft.targetUnavailable && draft.text.isNotBlank(),
        onConfirm = { if (unlockDraft && !draft.targetUnavailable) viewModel.submitTaskVoiceDraft(request) },
        dismissText = if (draft.sending) null else stringResource(R.string.common_cancel),
    )
}
