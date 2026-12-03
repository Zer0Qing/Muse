package io.zer0.muse.ui.workspace

import androidx.annotation.StringRes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import io.zer0.common.Logger
import io.zer0.common.Result
import io.zer0.muse.R
import io.zer0.muse.doc.DocumentParser
import io.zer0.muse.doc.OfficePreviewArchive
import io.zer0.muse.doc.OfficePreviewFormat
import io.zer0.muse.ui.artifact.ArtifactRenderMode
import io.zer0.muse.ui.artifact.FullScreenDocumentReader
import io.zer0.muse.ui.artifact.ReaderExtraAction
import io.zer0.muse.ui.common.feedback.MuseDialog
import io.zer0.muse.ui.common.icons.MuseIcons
import io.zer0.muse.ui.common.state.MuseSpinner
import io.zer0.muse.ui.theme.MuseIconSizes
import io.zer0.muse.workspace.WorkspaceManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.koin.compose.koinInject

private sealed interface OfficePreview {
    enum class Status(@StringRes val label: Int?) : OfficePreview {
        LOADING(null),
        TOO_LARGE(R.string.artifact_preview_too_large_text),
        FAILED(R.string.chat_attachment_preview_failed),
        EMPTY(R.string.workspace_office_preview_empty),
    }
    data class TextContent(val body: String) : OfficePreview
}

@Composable
internal fun WorkspaceOfficePreview(
    fileName: String,
    path: String,
    format: OfficePreviewFormat,
    openSource: suspend () -> WorkspaceManager.MediaTarget?,
    onDismiss: () -> Unit,
    onSaveCopy: (() -> Unit)?,
) {
    val context = LocalContext.current
    val parser: DocumentParser = koinInject()
    val preview by produceState<OfficePreview>(OfficePreview.Status.LOADING, path, format) {
        value = OfficePreview.Status.LOADING
        val source = openSource()
        val uri = source?.uri
        value = when {
            source == null || uri == null -> OfficePreview.Status.FAILED
            source.sizeBytes > OfficePreviewArchive.MAX_SOURCE_BYTES -> OfficePreview.Status.TOO_LARGE
            else -> withContext(Dispatchers.IO) {
                val operation = currentCoroutineContext()
                when (val result = parser.parseOfficePreview(uri, format, context) { operation.ensureActive() }) {
                    is Result.Success -> if (result.data.isBlank()) OfficePreview.Status.EMPTY else OfficePreview.TextContent(result.data)
                    is Result.Error -> {
                        Logger.w("WorkspaceOfficePreview", "无法读取办公文档预览: ${result.throwable?.javaClass?.simpleName}")
                        OfficePreview.Status.FAILED
                    }
                }
            }
        }
    }

    when (val current = preview) {
        is OfficePreview.TextContent -> FullScreenDocumentReader(
            title = fileName,
            subtitle = stringResource(R.string.workspace_office_text_preview),
            mode = ArtifactRenderMode.PlainText,
            content = current.body,
            onDismiss = onDismiss,
            extraActions = if (onSaveCopy == null) emptyList() else listOf(
                ReaderExtraAction(
                    icon = MuseIcons.download,
                    label = stringResource(R.string.workspace_export),
                    onClick = onSaveCopy,
                ),
            ),
        )
        is OfficePreview.Status -> MuseDialog(
            onDismissRequest = onDismiss,
            title = fileName,
            content = {
                val label = current.label
                if (label == null) {
                    MuseSpinner(size = MuseIconSizes.iconMedium)
                } else {
                    Text(text = stringResource(label), style = MaterialTheme.typography.bodyMedium)
                }
            },
            confirmText = stringResource(R.string.workspace_export),
            onConfirm = onSaveCopy,
            dismissText = stringResource(R.string.common_close),
            onDismiss = onDismiss,
        )
    }
}
