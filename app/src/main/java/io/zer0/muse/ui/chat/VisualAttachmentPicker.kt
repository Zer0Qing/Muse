package io.zer0.muse.ui.chat

import android.content.ContentResolver
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import io.zer0.muse.R
import io.zer0.muse.ui.common.feedback.MuseToast
import io.zer0.muse.util.launchSafely
import java.io.Serializable

internal data class VisualAttachmentRequest(
    val recipient: String,
    val asOcr: Boolean = false,
) : Serializable {
    fun belongsTo(currentRecipient: String?): Boolean = recipient == currentRecipient
}

@Composable
internal fun rememberVisualAttachmentPicker(
    maxItems: Int,
    currentRecipient: () -> String?,
    onSelected: (VisualAttachmentRequest, List<Uri>) -> Unit,
): (Boolean, Boolean) -> Unit {
    val context = LocalContext.current
    var pending by rememberSaveable { mutableStateOf<VisualAttachmentRequest?>(null) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(maxItems)) { result ->
        val request = pending
        pending = null
        if (request != null && result.isNotEmpty()) {
            if (!request.belongsTo(currentRecipient())) {
                MuseToast.show(context.getString(R.string.chat_media_selection_expired))
            } else {
                val selected = visualAttachmentUris(result, maxItems)
                if (selected.isEmpty()) {
                    MuseToast.show(context.getString(R.string.err_image_gen_read_failed))
                } else {
                    onSelected(request, selected.take(maxItems))
                    if (selected.size > maxItems) {
                        MuseToast.show(context.getString(R.string.chat_media_selection_limit, maxItems))
                    }
                }
            }
        }
    }
    return launch@{ asOcr, includeVideos ->
        if (pending != null) return@launch
        val recipient = currentRecipient() ?: return@launch
        pending = VisualAttachmentRequest(recipient, asOcr)
        val mediaType = if (includeVideos && !asOcr) {
            ActivityResultContracts.PickVisualMedia.ImageAndVideo
        } else {
            ActivityResultContracts.PickVisualMedia.ImageOnly
        }
        val launched = launcher.launchSafely(
            PickVisualMediaRequest(mediaType),
            context,
            context.getString(R.string.chat_media_picker_unavailable),
        )
        if (!launched) pending = null
    }
}

// The document picker fallback may return more results than requested.
internal fun visualAttachmentUris(uris: List<Uri>, maxItems: Int): List<Uri> = uris.asSequence()
    .filter { it.scheme == ContentResolver.SCHEME_CONTENT }
    .distinct()
    .take(maxItems + 1)
    .toList()
