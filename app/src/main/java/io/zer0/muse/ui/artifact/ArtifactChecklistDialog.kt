package io.zer0.muse.ui.artifact

import io.zer0.muse.ui.common.form.MuseCheckbox
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.zer0.common.Logger
import io.zer0.common.resultOf
import io.zer0.muse.R
import io.zer0.muse.data.artifact.ArtifactChecklist
import io.zer0.muse.data.artifact.ArtifactChecklistItem
import io.zer0.muse.data.artifact.ArtifactEntity
import io.zer0.muse.data.artifact.ArtifactRepository
import io.zer0.muse.ui.common.feedback.MuseDialog
import io.zer0.muse.ui.common.form.IosCapsuleButtonVariant
import io.zer0.muse.ui.common.form.MuseCapsuleButton
import io.zer0.muse.ui.common.form.MuseTextField
import io.zer0.muse.ui.theme.MuseDateFormats
import io.zer0.muse.ui.theme.MuseSpacing
import java.util.Date
import kotlinx.coroutines.launch
import org.koin.compose.koinInject

@Composable
internal fun ArtifactChecklistDialog(
    artifact: ArtifactEntity,
    onDismiss: () -> Unit,
    onCopy: (String) -> Unit,
    onOpenSource: (() -> Unit)?,
    onUseDraft: ((String) -> Unit)?,
    repository: ArtifactRepository = koinInject(),
) {
    val scope = rememberCoroutineScope()
    val flow = remember(repository, artifact.id) { repository.observeById(artifact.id) }
    val latestArtifact by flow.collectAsStateWithLifecycle(initialValue = artifact)
    val current = latestArtifact
    val checklist = remember(current?.content) { current?.content?.let { ArtifactChecklist.decode(it) } }
    if (current == null || checklist == null) {
        MuseDialog(
            onDismissRequest = onDismiss,
            title = artifact.title,
            content = { Text(stringResource(R.string.artifact_checklist_unavailable)) },
            dismissText = stringResource(R.string.common_close),
        )
        return
    }

    var historicalIndex by remember(artifact.id) { mutableStateOf<Int?>(null) }
    var editingBase by remember(artifact.id) { mutableStateOf<ArtifactEntity?>(null) }
    var editor by remember(artifact.id) { mutableStateOf("") }
    var showChanges by remember(artifact.id) { mutableStateOf(false) }
    var saving by remember(artifact.id) { mutableStateOf(false) }
    var error by remember(artifact.id) { mutableStateOf<Int?>(null) }
    val lastIndex = checklist.versions.lastIndex
    val index = historicalIndex?.coerceIn(0, lastIndex) ?: lastIndex
    val version = checklist.versions[index]
    val base = editingBase

    fun saveVersion(expected: ArtifactEntity, items: List<ArtifactChecklistItem>) {
        if (saving || items.isEmpty()) return
        saving = true
        error = null
        scope.launch {
            try {
                resultOf { repository.saveChecklistVersion(expected, items) }.onSuccess { saved ->
                    if (saved) {
                        editingBase = null
                    } else {
                        error = R.string.artifact_checklist_conflict
                    }
                }.onError { _, cause ->
                    Logger.w("ArtifactChecklist", "Could not save checklist: " + cause?.javaClass?.simpleName)
                    error = R.string.artifact_checklist_save_error
                }
            } finally {
                saving = false
            }
        }
    }

    if (base != null) {
        val items = remember(editor) { ArtifactChecklist.editedItems(editor) }
        val conflict = current.content != base.content
        MuseDialog(
            onDismissRequest = { if (!saving) editingBase = null },
            title = stringResource(R.string.artifact_checklist_edit),
            content = {
                MuseTextField(
                    value = editor,
                    onValueChange = { editor = it },
                    modifier = Modifier.fillMaxWidth(),
                    enabled = !saving,
                    label = { Text(stringResource(R.string.artifact_checklist_items)) },
                    supportingText = { Text(stringResource(R.string.artifact_checklist_item_per_line)) },
                    minLines = 3,
                    maxLines = 12,
                )
                ChecklistError(if (conflict) R.string.artifact_checklist_conflict else error)
            },
            confirmText = stringResource(R.string.artifact_checklist_save_version),
            confirmEnabled = !saving && !conflict && items.isNotEmpty(),
            onConfirm = { saveVersion(base, items) },
        )
        return
    }

    MuseDialog(
        onDismissRequest = { if (!saving) onDismiss() },
        title = current.title,
        content = {
            Column(verticalArrangement = Arrangement.spacedBy(MuseSpacing.sm)) {
                Text(
                    text = stringResource(
                        R.string.artifact_checklist_version,
                        index + 1,
                        MuseDateFormats.dateTimeShort().format(Date(version.savedAt)),
                    ),
                    style = MaterialTheme.typography.labelMedium,
                )
                for ((itemIndex, item) in version.items.withIndex()) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        MuseCheckbox(
                            checked = item.checked,
                            onCheckedChange = if (index != lastIndex || saving) null else { checked ->
                                val items = version.items.toMutableList()
                                items[itemIndex] = item.copy(checked = checked)
                                saveVersion(current, items)
                            },
                            enabled = index == lastIndex && !saving,
                        )
                        Text(item.text, style = MaterialTheme.typography.bodyMedium)
                    }
                }
                if (lastIndex > 0) {
                    Row(horizontalArrangement = Arrangement.spacedBy(MuseSpacing.sm)) {
                        if (index > 0) {
                            MuseCapsuleButton(
                                text = stringResource(R.string.artifact_checklist_previous),
                                onClick = {
                                    historicalIndex = index - 1
                                    showChanges = false
                                },
                                variant = IosCapsuleButtonVariant.Text,
                                fillWidth = false,
                            )
                        }
                        if (index < lastIndex) {
                            MuseCapsuleButton(
                                text = stringResource(R.string.artifact_checklist_next),
                                onClick = {
                                    historicalIndex = (index + 1).takeIf { it < lastIndex }
                                    showChanges = false
                                },
                                variant = IosCapsuleButtonVariant.Text,
                                fillWidth = false,
                            )
                        }
                    }
                }
                if (index > 0) {
                    MuseCapsuleButton(
                        text = stringResource(
                            if (showChanges) R.string.artifact_checklist_hide_changes else R.string.artifact_checklist_compare,
                        ),
                        onClick = { showChanges = !showChanges },
                        variant = IosCapsuleButtonVariant.Text,
                    )
                    if (showChanges) {
                        val changes = version.changesFrom(checklist.versions[index - 1])
                        Text(stringResource(R.string.artifact_checklist_added), style = MaterialTheme.typography.labelMedium)
                        Text(changes.added.joinToString("\n") { it.markdown() }.ifBlank {
                            stringResource(R.string.artifact_checklist_no_items)
                        })
                        Text(stringResource(R.string.artifact_checklist_removed), style = MaterialTheme.typography.labelMedium)
                        Text(changes.removed.joinToString("\n") { it.markdown() }.ifBlank {
                            stringResource(R.string.artifact_checklist_no_items)
                        })
                    }
                }
                ChecklistError(error)
                MuseCapsuleButton(
                    text = stringResource(R.string.common_copy),
                    onClick = { onCopy(version.markdown()) },
                    variant = IosCapsuleButtonVariant.Text,
                )
                onOpenSource?.let { open ->
                    MuseCapsuleButton(
                        text = stringResource(R.string.artifact_checklist_source),
                        onClick = open,
                        variant = IosCapsuleButtonVariant.Text,
                    )
                }
                if (onUseDraft != null) {
                    MuseCapsuleButton(
                        text = stringResource(R.string.artifact_checklist_use_draft),
                        onClick = { onUseDraft(version.markdown()) },
                        variant = IosCapsuleButtonVariant.Text,
                    )
                }
            }
        },
        dismissText = stringResource(R.string.common_close),
        confirmText = stringResource(R.string.artifact_checklist_edit),
        confirmEnabled = index == lastIndex && !saving,
        onConfirm = {
            editor = version.markdown()
            editingBase = current
            error = null
        },
    )
}

@Composable
private fun ChecklistError(message: Int?) {
    if (message != null) Text(stringResource(message), color = MaterialTheme.colorScheme.error)
}
