package io.zer0.muse.ui.assist

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil.compose.AsyncImage
import coil.request.CachePolicy
import coil.request.ImageRequest
import io.zer0.common.ProcessWriteGate
import io.zer0.muse.R
import io.zer0.muse.ui.chat.ImageGenCoordinator
import io.zer0.muse.ui.common.feedback.MuseDialog
import io.zer0.muse.ui.common.feedback.MuseToast
import io.zer0.muse.ui.common.form.IosCapsuleButtonVariant
import io.zer0.muse.ui.common.form.MuseCapsuleButton
import io.zer0.muse.ui.common.form.MuseTextField
import io.zer0.muse.ui.common.settings.SettingsSwitchRow
import io.zer0.muse.ui.theme.MuseSpacing
import kotlinx.coroutines.delay

@Composable
internal fun AssistScreenPreview(
    currentTask: () -> AssistTaskDraft?,
    onInsertInTask: (AssistInbox.Draft, AssistDraftInput) -> AssistTaskInsertResult,
    onInsertInNewChat: (AssistDraftInput) -> Unit,
) {
    val context = LocalContext.current
    val pending by AssistInbox.pending.collectAsStateWithLifecycle()
    val draft = pending ?: return
    val original = remember(draft.id) { AssistHandoff.previewText(draft.snapshot) }
    val target = remember(draft.id) { draft.pinTask(currentTask) }
    val image = draft.snapshot.imageBase64
    val sharedImage = draft.snapshot.isSharedImage
    var edited by remember(draft.id) { mutableStateOf(original) }
    var imageReady by remember(draft.id) { mutableStateOf(false) }
    var imageFailed by remember(draft.id) { mutableStateOf(false) }
    var includeImage by remember(draft.id) { mutableStateOf(false) }
    var taskResult by remember(draft.id) { mutableStateOf<AssistTaskInsertResult?>(null) }
    val withImage = includeImage && imageReady
    val hasPreview = original.isNotBlank() || image != null
    val canInsert = edited.isNotBlank() || withImage

    val contextIntroduction = stringResource(
        if (sharedImage) R.string.assist_shared_material_instruction else R.string.assist_screen_material_instruction,
    )
    val backupRestoring = stringResource(R.string.settings_backup_restoring)
    fun input() = AssistHandoff.draftInput(draft.snapshot, edited, withImage, contextIntroduction)

    LaunchedEffect(draft.id) {
        delay(draft.remainingMs())
        AssistInbox.dismiss(draft)
    }

    MuseDialog(
        onDismissRequest = { AssistInbox.dismiss(draft) },
        title = stringResource(if (sharedImage) R.string.assist_shared_image_preview_title else R.string.assist_screen_preview_title),
        content = {
            Column(verticalArrangement = Arrangement.spacedBy(MuseSpacing.sm)) {
                draft.snapshot.packageName?.takeIf { it.isNotBlank() }?.let { source ->
                    Text(stringResource(R.string.assist_screen_preview_source, source), style = MaterialTheme.typography.bodySmall)
                }
                if (!hasPreview) {
                    Text(stringResource(R.string.assist_screen_preview_empty))
                }
                if (original.isNotBlank()) {
                    MuseTextField(
                        value = edited,
                        onValueChange = { if (it.length <= AssistHandoff.MAX_TEXT_CHARS) edited = it },
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text(stringResource(R.string.assist_screen_preview_text)) },
                        minLines = 3,
                        maxLines = 6,
                    )
                }
                if (image != null && !imageFailed) {
                    val request = remember(draft.id, context) {
                        ImageRequest.Builder(context)
                            .data("data:image/jpeg;base64,$image")
                            .memoryCachePolicy(CachePolicy.DISABLED)
                            .diskCachePolicy(CachePolicy.DISABLED)
                            .build()
                    }
                    AsyncImage(
                        model = request,
                        contentDescription = stringResource(
                            if (sharedImage) R.string.assist_shared_image_preview_title else R.string.assist_screen_preview_screenshot,
                        ),
                        modifier = Modifier.fillMaxWidth().aspectRatio(1f),
                        onSuccess = { imageReady = true },
                        onError = {
                            imageReady = false
                            imageFailed = true
                        },
                    )
                    SettingsSwitchRow(
                        title = stringResource(
                            if (sharedImage) R.string.assist_shared_image_attach else R.string.assist_screen_preview_use_screenshot,
                        ),
                        checked = withImage,
                        enabled = imageReady,
                        onCheckedChange = {
                            includeImage = it
                            if (taskResult == AssistTaskInsertResult.IMAGE_LIMIT) taskResult = null
                        },
                    )
                }
                if (imageFailed) Text(
                    stringResource(if (sharedImage) R.string.assist_shared_image_unavailable else R.string.assist_screen_preview_image_failed),
                )
                if (hasPreview && target != null) {
                    MuseCapsuleButton(
                        text = stringResource(R.string.assist_screen_preview_insert_task, target.title),
                        enabled = canInsert && taskResult != AssistTaskInsertResult.TASK_UNAVAILABLE,
                        variant = IosCapsuleButtonVariant.Text,
                        onClick = { taskResult = onInsertInTask(draft, input()) },
                    )
                }
                when (taskResult) {
                    AssistTaskInsertResult.TASK_UNAVAILABLE -> Text(stringResource(R.string.assist_screen_preview_task_changed))
                    AssistTaskInsertResult.IMAGE_LIMIT -> Text(
                        stringResource(R.string.agent_screen_attachment_limit, ImageGenCoordinator.MAX_PENDING_IMAGES),
                    )
                    AssistTaskInsertResult.INSERTED, null -> Unit
                }
            }
        },
        confirmText = stringResource(R.string.assist_screen_preview_insert),
        confirmEnabled = canInsert,
        onConfirm = if (!hasPreview) null else ({
            if (ProcessWriteGate.restoring) {
                MuseToast.show(backupRestoring)
            } else if (canInsert && AssistInbox.consume(draft)) {
                onInsertInNewChat(input())
            }
        }),
        dismissText = stringResource(if (hasPreview) R.string.common_cancel else R.string.common_close),
        onDismiss = { AssistInbox.dismiss(draft) },
    )
}
