package io.zer0.muse.ui.artifact

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.zer0.ai.core.AttachmentRef
import io.zer0.muse.R
import io.zer0.muse.data.artifact.ArtifactEntity
import io.zer0.muse.data.artifact.ArtifactRepository
import io.zer0.muse.data.artifact.WORKSPACE_FILE_ARTIFACT_TYPE
import io.zer0.muse.data.artifact.WorkspaceFileArtifact
import io.zer0.muse.ui.chat.WorkspaceAttachmentPreview
import io.zer0.muse.ui.chat.WorkspaceQuickPickDialog
import io.zer0.muse.ui.common.feedback.MuseDialog
import io.zer0.muse.ui.common.state.MuseSpinner
import io.zer0.muse.ui.theme.MuseSpacing
import io.zer0.muse.workspace.WorkspaceManager
import kotlinx.coroutines.launch
import org.koin.compose.koinInject

@Composable
internal fun WorkspaceArtifactOpenHost(artifact: ArtifactEntity, onDismiss: () -> Unit) = key(artifact.id) {
    val repository: ArtifactRepository = koinInject()
    val workspace: WorkspaceManager = koinInject()
    val records = remember(repository) { repository.observeById(artifact.id) }
    val live by records.collectAsStateWithLifecycle(initialValue = artifact)
    val reference = remember(live?.content, live?.type) {
        live?.takeIf { it.type == WORKSPACE_FILE_ARTIFACT_TYPE }?.content?.let { WorkspaceFileArtifact.decode(it) }
    }
    val scope = rememberCoroutineScope()
    var choosing by remember { mutableStateOf(false) }
    var selection by remember { mutableStateOf<RelinkSelection?>(null) }
    var saving by remember { mutableStateOf(false) }
    var failure by remember { mutableStateOf<WorkspaceManager.RelinkArtifactResult?>(null) }
    var locationChecks by remember { mutableStateOf(0) }
    val available = key(reference, live?.sessionId, locationChecks) {
        produceState<Boolean?>(null) {
            val current = live
            if (reference?.pendingMove != null) workspace.recoverFileReferences()
            value = current != null && reference != null && workspace.isArtifactFileAvailable(reference, current.sessionId)
        }.value
    }
    val current = live
    val selected = selection
    when {
        available == true && reference != null && current != null -> key(reference.path) {
            WorkspaceAttachmentPreview(
                AttachmentRef(
                    id = artifact.id, name = reference.fileName, mimeType = reference.mimeType,
                    size = reference.sizeBytes, workspacePath = reference.path,
                ),
                onDismiss = onDismiss,
                sessionId = current.sessionId,
            )
        }
        choosing && current != null && reference != null -> WorkspaceQuickPickDialog(
            sessionId = current.sessionId,
            onDismiss = { choosing = false },
            onSelectFile = { path ->
                choosing = false
                selection = RelinkSelection(path, current.content, reference.recoverySha256 == null)
                failure = null
            },
        )
        selected != null && current != null -> RelinkArtifactDialog(
            selected, saving, failure,
            onBack = {
                if (!saving) {
                    selection = null
                    choosing = true
                }
            },
            onSave = {
                if (!saving) {
                    saving = true
                    scope.launch {
                        try {
                            when (val result = workspace.relinkArtifactFile(current.id, selected.expectedContent, selected.path)) {
                                WorkspaceManager.RelinkArtifactResult.SAVED -> {
                                    selection = null
                                    locationChecks++
                                }
                                else -> failure = result
                            }
                        } finally {
                            saving = false
                        }
                    }
                }
            },
        )
        else -> MuseDialog(
            title = current?.title ?: artifact.title,
            onDismissRequest = onDismiss,
            dismissText = stringResource(R.string.common_close),
            onDismiss = onDismiss,
            confirmText = stringResource(R.string.chat_artifact_relink),
            onConfirm = if (available == false && reference != null && current != null) {
                { choosing = true }
            } else null,
            content = {
                when {
                    available == null && reference != null -> MuseSpinner()
                    reference != null -> Text(stringResource(R.string.chat_artifact_file_location_unconfirmed))
                    else -> Text(stringResource(R.string.chat_attachment_preview_failed))
                }
            },
        )
    }
}

private data class RelinkSelection(val path: String, val expectedContent: String, val needsManualCheck: Boolean)

@Composable
private fun RelinkArtifactDialog(
    selection: RelinkSelection,
    saving: Boolean,
    failure: WorkspaceManager.RelinkArtifactResult?,
    onBack: () -> Unit,
    onSave: () -> Unit,
) {
    MuseDialog(
        title = stringResource(R.string.chat_artifact_relink),
        onDismissRequest = onBack,
        dismissText = if (saving) null else stringResource(R.string.chat_artifact_choose_file),
        onDismiss = if (saving) null else onBack,
        confirmText = stringResource(R.string.common_confirm),
        confirmEnabled = !saving && failure != WorkspaceManager.RelinkArtifactResult.RECORD_CHANGED,
        onConfirm = onSave,
        content = {
            Column(verticalArrangement = Arrangement.spacedBy(MuseSpacing.sm)) {
                Text(selection.path)
                if (selection.needsManualCheck) Text(stringResource(R.string.chat_artifact_relink_legacy))
                if (saving) MuseSpinner()
                val message = when (failure) {
                    WorkspaceManager.RelinkArtifactResult.FILE_UNAVAILABLE -> R.string.chat_artifact_relink_unavailable
                    WorkspaceManager.RelinkArtifactResult.DIFFERENT_FILE -> R.string.chat_artifact_relink_mismatch
                    WorkspaceManager.RelinkArtifactResult.RECORD_CHANGED -> R.string.chat_artifact_relink_changed
                    WorkspaceManager.RelinkArtifactResult.FAILED -> R.string.chat_artifact_relink_failed
                    WorkspaceManager.RelinkArtifactResult.SAVED, null -> null
                }
                if (message != null) Text(stringResource(message), color = MaterialTheme.colorScheme.error)
            }
        },
    )
}
