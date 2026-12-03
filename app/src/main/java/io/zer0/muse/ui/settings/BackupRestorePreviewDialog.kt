package io.zer0.muse.ui.settings

import io.zer0.muse.ui.common.form.MuseRadioIndicator
import android.net.Uri
import android.system.ErrnoException
import android.system.OsConstants
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.PasswordVisualTransformation
import io.zer0.common.Logger
import io.zer0.common.resultOf
import io.zer0.muse.R
import io.zer0.muse.backup.AutoBackupRestorePreview
import io.zer0.muse.backup.BackupImportMode
import io.zer0.muse.backup.BackupPasswordRequired
import io.zer0.muse.backup.BackupService
import io.zer0.muse.backup.PortableBackupPreview
import io.zer0.muse.backup.PreparedBackupImport
import io.zer0.muse.ui.common.feedback.MuseDialog
import io.zer0.muse.ui.common.form.MuseTextField
import io.zer0.muse.ui.theme.MusePaddings
import kotlinx.coroutines.launch
import java.text.DateFormat
import java.util.Date
import javax.crypto.BadPaddingException

@Composable
internal fun BackupRestorePreviewDialog(
    uri: Uri,
    backupService: BackupService,
    onDismiss: () -> Unit,
    onRestore: (PreparedBackupImport, BackupImportMode) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var password by remember(uri) { mutableStateOf("") }
    var prepared by remember(uri) { mutableStateOf<PreparedBackupImport?>(null) }
    var mode by remember(uri) { mutableStateOf<BackupImportMode?>(null) }
    var checking by remember(uri) { mutableStateOf(false) }
    var errorRes by remember(uri) { mutableStateOf<Int?>(null) }
    DisposableEffect(uri) {
        onDispose { prepared?.close() }
    }

    val preview = prepared?.preview
    val confirmText = when {
        preview == null -> R.string.settings_backup_preview_check
        mode == BackupImportMode.MERGE -> R.string.settings_backup_merge_confirm_action
        mode == BackupImportMode.OVERWRITE -> R.string.settings_backup_overwrite_confirm_action
        else -> R.string.settings_backup_import
    }
    MuseDialog(
        onDismissRequest = onDismiss,
        title = stringResource(if (preview == null) R.string.settings_backup_import else R.string.settings_backup_preview_title),
        content = {
            Column(verticalArrangement = Arrangement.spacedBy(MusePaddings.contentGap)) {
                if (preview == null) {
                    MuseTextField(
                        value = password,
                        onValueChange = {
                            password = it
                            errorRes = null
                        },
                        enabled = !checking,
                        label = { Text(stringResource(R.string.settings_backup_import_password_hint)) },
                        visualTransformation = PasswordVisualTransformation(),
                    )
                    if (checking) {
                        Text(
                            stringResource(R.string.settings_backup_preview_reading),
                            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                        )
                    }
                    errorRes?.let { error ->
                        Text(
                            stringResource(error),
                            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                } else {
                    BackupPreviewContents(preview)
                    if (preview.isLegacy) {
                        Text(stringResource(R.string.settings_backup_preview_legacy))
                    } else {
                        Column(Modifier.selectableGroup()) {
                            BackupModeChoice(
                                R.string.settings_backup_import_mode_merge,
                                mode == BackupImportMode.MERGE,
                            ) { mode = BackupImportMode.MERGE }
                            BackupModeChoice(
                                R.string.settings_backup_import_mode_overwrite,
                                mode == BackupImportMode.OVERWRITE,
                            ) { mode = BackupImportMode.OVERWRITE }
                        }
                    }
                    when (mode) {
                        BackupImportMode.MERGE -> Text(stringResource(R.string.settings_backup_merge_confirm))
                        BackupImportMode.OVERWRITE -> BackupOverwriteNotice(preview)
                        null -> Unit
                    }
                }
            }
        },
        confirmText = stringResource(confirmText),
        confirmEnabled = !checking && (preview == null || mode != null),
        destructive = mode == BackupImportMode.OVERWRITE,
        onConfirm = {
            val ready = prepared
            val selectedMode = mode
            if (ready != null && selectedMode != null) {
                prepared = null
                onRestore(ready, selectedMode)
            } else if (!checking && selectedMode == null && ready == null) {
                val requestedPassword = password.trim().takeIf { it.isNotEmpty() }
                checking = true
                errorRes = null
                scope.launch {
                    try {
                        resultOf { backupService.prepareImport(context, uri, requestedPassword) }
                            .onSuccess { result ->
                                mode = BackupImportMode.OVERWRITE.takeIf { result.preview.isLegacy }
                                prepared = result
                                password = ""
                            }
                            .onError { _, error -> errorRes = previewError(error) }
                    } finally {
                        checking = false
                    }
                }
            }
        },
        onDismiss = onDismiss,
    )
}

@Composable
internal fun CloudRestorePreviewDialog(
    fileName: String?,
    backupService: BackupService,
    onDismiss: () -> Unit,
    onRestore: (PreparedBackupImport) -> Unit,
) {
    var prepared by remember(fileName) { mutableStateOf<PreparedBackupImport?>(null) }
    var attempt by remember(fileName) { mutableStateOf(0) }
    var failed by remember(fileName) { mutableStateOf(false) }
    DisposableEffect(fileName) {
        onDispose { prepared?.close() }
    }
    LaunchedEffect(fileName, attempt) {
        resultOf { backupService.prepareCloudImport(fileName) }
            .onSuccess { prepared = it }
            .onError { _, error ->
                Logger.w("BackupRestorePreview", "Cloud backup preview failed", error)
                failed = true
            }
    }
    val preview = prepared?.preview
    val titleRes = when {
        preview != null -> R.string.settings_backup_preview_title
        fileName == null -> R.string.cloud_backup_restore_latest
        else -> R.string.cloud_backup_restore_this
    }
    MuseDialog(
        onDismissRequest = onDismiss,
        title = stringResource(titleRes),
        content = {
            Column(verticalArrangement = Arrangement.spacedBy(MusePaddings.contentGap)) {
                when {
                    preview != null -> {
                        BackupPreviewContents(preview)
                        BackupOverwriteNotice(preview)
                    }
                    failed -> Text(
                        stringResource(R.string.cloud_backup_restore_failed_desc),
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                        color = MaterialTheme.colorScheme.error,
                    )
                    else -> Text(
                        stringResource(R.string.settings_backup_preview_reading),
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    )
                }
            }
        },
        confirmText = stringResource(
            if (failed) R.string.common_retry else R.string.settings_backup_overwrite_confirm_action,
        ),
        confirmEnabled = preview != null || failed,
        destructive = preview != null,
        onConfirm = {
            val ready = prepared
            if (ready != null) {
                prepared = null
                onRestore(ready)
            } else if (failed) {
                failed = false
                attempt++
            }
        },
        onDismiss = onDismiss,
    )
}

@Composable
private fun BackupOverwriteNotice(preview: PortableBackupPreview) {
    Text(stringResource(R.string.settings_backup_overwrite_confirm))
    if (preview.hasSettings) {
        Text(
            stringResource(R.string.settings_backup_mcp_restore_notice),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun BackupPreviewContents(preview: PortableBackupPreview) {
    val counts = preview.counts
    preview.exportedAt?.takeIf { it > 0 }?.let { BackupPreviewDate(it) }
    Text(stringResource(R.string.settings_backup_summary_sessions, counts.sessions, counts.messages))
    Text(
        stringResource(
            R.string.settings_backup_summary_assets,
            counts.assistants,
            counts.knowledgeDocs,
            counts.scheduledTasks,
            counts.quickNotes,
            counts.groupChats,
        ),
    )
    if (preview.hasSettings) {
        Text(stringResource(R.string.settings_backup_preview_has_settings))
    }
    if (!preview.isLegacy) {
        Text(
            stringResource(R.string.settings_backup_preview_declared),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
internal fun AutoBackupPreviewContents(preview: AutoBackupRestorePreview, exportedAt: Long) {
    BackupPreviewDate(exportedAt)
    Text(stringResource(R.string.settings_backup_preview_snapshot_chats))
    if (preview.includesSummaries) Text(stringResource(R.string.settings_backup_preview_snapshot_summaries))
    if (preview.includesFacts) Text(stringResource(R.string.settings_backup_preview_snapshot_facts))
    if (preview.includesSettings) Text(stringResource(R.string.settings_backup_preview_has_settings))
    Text(stringResource(R.string.settings_backup_restore_auto_confirm))
}

@Composable
private fun BackupPreviewDate(time: Long) {
    val locale = LocalConfiguration.current.locales[0]
    val formatted = remember(time, locale) {
        DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT, locale).format(Date(time))
    }
    Text(stringResource(R.string.settings_backup_preview_date, formatted))
}

@Composable
private fun BackupModeChoice(@StringRes label: Int, selected: Boolean, onSelect: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth()
            .selectable(selected = selected, role = Role.RadioButton, onClick = onSelect)
            .padding(vertical = MusePaddings.contentGap),
        horizontalArrangement = Arrangement.spacedBy(MusePaddings.contentGap),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        MuseRadioIndicator(selected = selected)
        Text(stringResource(label))
    }
}

@StringRes
private fun previewError(error: Throwable?): Int {
    val causes = generateSequence(error) { cause -> cause.cause?.takeUnless { it === cause } }.toList()
    return when {
        causes.any { it is BackupPasswordRequired || it is BadPaddingException } ->
            R.string.settings_backup_preview_password_error
        causes.any { it is ErrnoException && it.errno == OsConstants.ENOSPC } ->
            R.string.backup_import_error_space
        else -> R.string.backup_import_error_unreadable
    }
}
