package io.zer0.muse.ui.channel

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.webkit.MimeTypeMap
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.core.content.FileProvider
import io.zer0.common.Logger
import io.zer0.common.ProcessWriteGate
import io.zer0.common.resultOf
import io.zer0.muse.R
import io.zer0.muse.channel.ChannelAttachmentExcerpt
import io.zer0.muse.channel.ChannelAttachmentSelection
import io.zer0.muse.channel.ChannelConversationStore
import io.zer0.muse.channel.ChannelManager
import io.zer0.muse.channel.channelAttachmentDisplayName
import io.zer0.muse.channel.readChannelAttachmentExcerpt
import io.zer0.muse.channel.replyScope
import io.zer0.muse.channel.resolveChannelAttachment
import io.zer0.muse.doc.OfficePreviewFormat
import io.zer0.muse.ui.common.feedback.MuseDialog
import io.zer0.muse.ui.common.feedback.MuseToast
import io.zer0.muse.ui.common.form.IosCapsuleButtonVariant
import io.zer0.muse.ui.common.form.MuseCapsuleButton
import io.zer0.muse.ui.common.state.MuseSpinner
import io.zer0.muse.ui.theme.MuseButtonSize
import io.zer0.muse.ui.theme.MuseIconSizes
import io.zer0.muse.ui.workspace.WorkspaceOfficePreview
import io.zer0.muse.workspace.WorkspaceFileKind
import io.zer0.muse.workspace.WorkspaceManager
import io.zer0.muse.workspace.copyWorkspaceStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale
import java.util.UUID

private val exportProcessId = UUID.randomUUID().toString()

private val pendingExportSaver = listSaver<ChannelAttachmentSelection?, String>(
    save = { selection ->
        selection?.let { listOf(exportProcessId, it.channelId, it.replyScope, it.from, it.path, it.generation.toString()) }.orEmpty()
    },
    restore = { values ->
        if (values.size != 6 || values[0] != exportProcessId) {
            null
        } else {
            values[5].toLongOrNull()?.let { ChannelAttachmentSelection(values[1], values[2], values[3], values[4], it) }
        }
    },
)

@Composable
internal fun ChannelAttachmentActions(
    selection: ChannelAttachmentSelection?,
    manager: ChannelManager,
    channelId: String,
    from: String,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val isCurrentConversation by rememberUpdatedState<(ChannelAttachmentSelection) -> Boolean> {
        val current = manager.channels.value.firstOrNull { config -> config.id == channelId }
        current != null && it.matchesConversation(channelId, current.replyScope, from)
    }
    var exportRequest by rememberSaveable(stateSaver = pendingExportSaver) { mutableStateOf<ChannelAttachmentSelection?>(null) }
    var writing by remember { mutableStateOf(false) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val request = exportRequest
        exportRequest = null
        if (result.resultCode != Activity.RESULT_OK) return@rememberLauncherForActivityResult
        val destination = result.data?.data
        if (destination == null) {
            MuseToast.show(context.getString(R.string.workspace_export_failed))
            return@rememberLauncherForActivityResult
        }
        writing = true
        scope.launch {
            try {
                val description = exportChannelAttachment(context, destination, request, manager) { isCurrentConversation(it) }
                MuseToast.show(context.getString(description))
            } finally {
                writing = false
            }
        }
    }
    val selected = selection ?: return
    val name = channelAttachmentDisplayName(selected.path).ifBlank { stringResource(R.string.channel_attachment_title) }
    val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase(Locale.ROOT))
        ?: "application/octet-stream"
    val preview by produceState<AttachmentPreview>(AttachmentPreview.Loading, selected) {
        value = AttachmentPreview.Loading
        value = withContext(Dispatchers.IO) {
            val file = currentChannelFile(context, selected, manager) ?: return@withContext AttachmentPreview.Missing
            val excerpt = readChannelAttachmentExcerpt(context.filesDir, file.path)
            if (selected.isCurrent(manager)) AttachmentPreview.Ready(excerpt) else AttachmentPreview.Missing
        }
    }

    val saveCopy: (() -> Unit)? = if (exportRequest != null || writing || preview !is AttachmentPreview.Ready) {
        null
    } else {
        {
            if (exportRequest == null && !writing) {
                exportRequest = selected
                val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = mime
                    putExtra(Intent.EXTRA_TITLE, name)
                }
                runCatching { picker.launch(intent) }.onFailure { cause ->
                    exportRequest = null
                    Logger.w("ChannelAttachment", "Unable to launch the file destination picker", cause)
                    MuseToast.show(context.getString(R.string.workspace_export_failed))
                }
            }
        }
    }
    val office = OfficePreviewFormat.from(name, mime)
    if (preview is AttachmentPreview.Ready && office != null) {
        WorkspaceOfficePreview(
            fileName = name,
            path = selected.path,
            format = office,
            openSource = {
                withContext(Dispatchers.IO) {
                    val file = currentChannelFile(context, selected, manager)
                    val uri = file?.let { channelFileUri(context, it) }
                    if (file != null && uri != null) {
                        WorkspaceManager.MediaTarget(name, WorkspaceFileKind.ARCHIVE, office.mimeType, file.length(), uri)
                    } else {
                        null
                    }
                }
            },
            onDismiss = onDismiss,
            onSaveCopy = saveCopy,
        )
        return
    }
    MuseDialog(
        onDismissRequest = onDismiss,
        title = name,
        content = {
            when (val state = preview) {
                AttachmentPreview.Loading -> MuseSpinner(size = MuseIconSizes.iconMedium)
                AttachmentPreview.Missing -> Text(stringResource(R.string.channel_attachment_missing))
                is AttachmentPreview.Ready -> AttachmentPreviewBody(state.excerpt, mime) {
                    scope.launch {
                        openChannelAttachment(context, selected, manager, mime) { isCurrentConversation(selected) }
                    }
                }
            }
        },
        confirmText = stringResource(R.string.workspace_export),
        onConfirm = saveCopy,
        dismissText = stringResource(R.string.common_close),
        onDismiss = onDismiss,
    )
}

@Composable
private fun AttachmentPreviewBody(excerpt: ChannelAttachmentExcerpt, mime: String, onOpen: () -> Unit) {
    val canOpen = mime == "application/pdf" || mime.startsWith("audio/") || mime.startsWith("video/") || mime.startsWith("image/")
    when (excerpt) {
        is ChannelAttachmentExcerpt.Text -> {
            val text = if (excerpt.content.isBlank()) {
                stringResource(R.string.workspace_office_preview_empty)
            } else if (excerpt.truncated) {
                stringResource(R.string.channel_attachment_excerpt, excerpt.content)
            } else {
                excerpt.content
            }
            Text(text, style = MaterialTheme.typography.bodyMedium)
        }
        ChannelAttachmentExcerpt.Unsupported, ChannelAttachmentExcerpt.Unavailable -> if (!canOpen) {
            Text(stringResource(R.string.chat_attachment_preview_failed), style = MaterialTheme.typography.bodyMedium)
        }
    }
    if (canOpen) {
        MuseCapsuleButton(
            text = stringResource(R.string.channel_attachment_open),
            onClick = onOpen,
            variant = IosCapsuleButtonVariant.Text,
            size = MuseButtonSize.Compact,
            fillWidth = false,
        )
    }
}

private fun ChannelAttachmentSelection.isCurrent(manager: ChannelManager): Boolean =
    !ProcessWriteGate.restoring &&
        manager.channels.value.any { it.id == channelId && it.replyScope == replyScope } &&
        hasSource(ChannelConversationStore.conversation(replyScope, from), ProcessWriteGate.generation)

private sealed interface AttachmentPreview {
    data object Loading : AttachmentPreview
    data object Missing : AttachmentPreview
    data class Ready(val excerpt: ChannelAttachmentExcerpt) : AttachmentPreview
}

private fun currentChannelFile(context: Context, selection: ChannelAttachmentSelection, manager: ChannelManager): File? =
    resultOf {
        if (selection.isCurrent(manager)) resolveChannelAttachment(context.filesDir, selection.path) else null
    }.onError { _, cause -> Logger.w("ChannelAttachment", "Unable to resolve the selected channel file", cause) }.getOrNull()

private fun channelFileUri(context: Context, file: File): Uri? =
    resultOf { FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file) }
        .onError { _, cause -> Logger.w("ChannelAttachment", "Unable to create read-only file URI", cause) }.getOrNull()

private suspend fun openChannelAttachment(
    context: Context,
    selection: ChannelAttachmentSelection,
    manager: ChannelManager,
    mime: String,
    isCurrentConversation: () -> Boolean,
) {
    val uri = withContext(Dispatchers.IO) {
        currentChannelFile(context, selection, manager)?.let { channelFileUri(context, it) }
    }
    if (uri == null || !isCurrentConversation() || !selection.isCurrent(manager)) {
        MuseToast.show(context.getString(R.string.channel_attachment_missing))
        return
    }
    val intent = Intent(Intent.ACTION_VIEW).apply {
        setDataAndType(uri, mime)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    runCatching { context.startActivity(intent) }.onFailure { cause ->
        Logger.w("ChannelAttachment", "Unable to open the channel attachment", cause)
        MuseToast.show(context.getString(R.string.channel_attachment_open_failed))
    }
}

private suspend fun exportChannelAttachment(
    context: Context,
    destination: Uri,
    request: ChannelAttachmentSelection?,
    manager: ChannelManager,
    isCurrentConversation: (ChannelAttachmentSelection) -> Boolean,
): Int = withContext(Dispatchers.IO) {
    if (!DocumentsContract.isDocumentUri(context, destination)) return@withContext R.string.workspace_export_failed
    val resolver = context.contentResolver
    var saved = false
    var removed = false
    try {
        val selection = requireNotNull(request) { "Save request expired" }
        check(isCurrentConversation(selection)) { "The channel conversation changed" }
        val file = requireNotNull(currentChannelFile(context, selection, manager)) { "Channel file no longer available" }
        val expectedBytes = file.length()
        val operation = currentCoroutineContext()
        file.inputStream().use { input ->
            val output = checkNotNull(resolver.openOutputStream(destination)) { "Cannot write to the selected destination" }
            output.use {
                val copiedBytes = copyWorkspaceStream(input, it, expectedBytes) {
                    operation.ensureActive()
                    check(isCurrentConversation(selection) && selection.isCurrent(manager)) { "Channel attachment is no longer available" }
                }
                check(copiedBytes == expectedBytes) { "Channel file changed during export" }
            }
        }
        check(isCurrentConversation(selection) && selection.isCurrent(manager)) { "Channel attachment is no longer available" }
        saved = true
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (cause: Exception) {
        Logger.w("ChannelAttachment", "Unable to save a copy of the channel file", cause)
    } finally {
        if (!saved) {
            removed = withContext(NonCancellable) {
                resultOf { DocumentsContract.deleteDocument(resolver, destination) }
                    .onError { _, cause -> Logger.w("ChannelAttachment", "Unable to remove the unfinished copy", cause) }
                    .getOrNull() == true
            }
        }
    }
    when {
        saved -> R.string.workspace_export_saved
        removed -> R.string.workspace_export_failed
        else -> R.string.workspace_export_incomplete
    }
}
