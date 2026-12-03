package io.zer0.muse.ui.agentbot

import io.zer0.muse.ui.common.form.MuseTextAction
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import coil.compose.SubcomposeAsyncImage
import coil.request.CachePolicy
import coil.request.ImageRequest
import io.zer0.muse.R
import io.zer0.muse.data.agentbot.AgentBotUiState
import io.zer0.muse.data.media.ReviewedMediaFormat
import io.zer0.muse.ui.common.feedback.MuseDialog
import io.zer0.muse.ui.common.state.MuseSpinner
import io.zer0.muse.ui.media.MuseVideoPlayerDialog
import io.zer0.muse.ui.theme.MusePaddings
import io.zer0.muse.ui.theme.MuseSpacing
import java.nio.ByteBuffer

@Composable
internal fun AgentGeneratedFilePreview(preview: AgentBotUiState.CandidatePreview, stateLine: String, onClose: () -> Unit) {
    val media = preview.generatedMedia
    val title = preview.generatedFileTitle?.takeIf(String::isNotBlank) ?: preview.targetRef
    var playVideo by remember(preview) { mutableStateOf(false) }
    if (media?.format == ReviewedMediaFormat.MP4 && playVideo) {
        MuseVideoPlayerDialog(
            videoUri = "",
            promptSummary = title,
            onDismiss = { playVideo = false },
            reviewBytes = media.bytes,
        )
        return
    }
    MuseDialog(
        onDismissRequest = onClose,
        title = title,
        content = {
            Column(verticalArrangement = Arrangement.spacedBy(MuseSpacing.sm)) {
                if (preview.targetRef != title) Text(preview.targetRef, style = MaterialTheme.typography.bodySmall)
                Text(stateLine, style = MaterialTheme.typography.bodySmall)
                when {
                    media == null -> Text(stringResource(R.string.agent_history_generated_file_pending))
                    media.format == ReviewedMediaFormat.MP4 -> {
                        MuseTextAction(text = stringResource(R.string.agent_history_preview_video), onClick = { playVideo = true })
                    }
                    else -> {
                        val context = LocalContext.current
                        val image = remember(context, media) {
                            ImageRequest.Builder(context)
                                .data(ByteBuffer.wrap(media.bytes))
                                .memoryCachePolicy(CachePolicy.DISABLED)
                                .diskCachePolicy(CachePolicy.DISABLED)
                                .networkCachePolicy(CachePolicy.DISABLED)
                                .build()
                        }
                        SubcomposeAsyncImage(
                            model = image,
                            contentDescription = title,
                            contentScale = ContentScale.Fit,
                            modifier = Modifier.fillMaxWidth().heightIn(max = MusePaddings.dialogContentMaxHeight),
                            loading = { MuseSpinner() },
                            error = { Text(stringResource(R.string.chat_attachment_preview_failed)) },
                        )
                    }
                }
            }
        },
        confirmText = stringResource(R.string.common_close),
        onConfirm = onClose,
    )
}
