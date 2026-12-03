package io.zer0.muse.ui.channel

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import io.zer0.muse.R
import io.zer0.muse.channel.ChannelConversationStore
import io.zer0.muse.channel.channelAttachmentDisplayName
import io.zer0.muse.ui.common.form.MuseActionSheetRow
import io.zer0.muse.ui.common.form.MuseSelectionSheet
import io.zer0.muse.ui.common.icons.MuseIcons
import io.zer0.muse.ui.theme.MuseDateFormats
import io.zer0.muse.ui.theme.MusePaddings
import java.util.Date

@Composable
internal fun ChannelConversationAttachments(
    attachments: List<ChannelConversationStore.AttachmentRef>,
    onDismiss: () -> Unit,
    onOpen: (String) -> Unit,
) {
    MuseSelectionSheet(title = stringResource(R.string.channel_attachment_archive_title), onDismissRequest = onDismiss) {
        if (attachments.isEmpty()) {
            Text(
                text = stringResource(R.string.channel_attachment_archive_empty),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxWidth().heightIn(max = MusePaddings.dialogContentMaxHeight),
                verticalArrangement = Arrangement.spacedBy(MusePaddings.itemGap),
            ) {
                items(attachments, key = { it.path }) { item ->
                    val name = channelAttachmentDisplayName(item.path).ifBlank { stringResource(R.string.channel_attachment_title) }
                    val receivedAt = remember(item.receivedAt) {
                        MuseDateFormats.dateTimeShort().format(Date(item.receivedAt))
                    }
                    MuseActionSheetRow(
                        text = "$name\n$receivedAt",
                        icon = MuseIcons.paperclip,
                        onClick = { onOpen(item.path) },
                    )
                }
            }
        }
    }
}
