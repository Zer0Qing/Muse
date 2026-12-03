package io.zer0.muse.ui.chat

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import io.zer0.muse.R
import io.zer0.muse.data.plugin.PluginSecurityGate
import io.zer0.muse.ui.common.feedback.MuseDialog
import io.zer0.muse.ui.common.form.IosCapsuleButtonVariant
import io.zer0.muse.ui.common.form.MuseCapsuleButton
import io.zer0.muse.ui.common.surface.MuseSurface
import io.zer0.muse.ui.settings.PluginCapabilityCopy
import io.zer0.muse.ui.theme.MuseShapes
import io.zer0.muse.ui.theme.MuseSpacing

@Composable
internal fun PluginInstallApprovalCard(
    preview: PluginSecurityGate.InstallPreview,
    onApprove: () -> Unit,
    onDeny: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val capabilities = (preview.capabilities + preview.permissions).distinct()
    val capabilityText = capabilities.take(8).joinToString(" · ") { PluginCapabilityCopy.text(context, it) }
        .ifBlank { stringResource(R.string.muse_plugins_none) }
    var showDetails by remember(preview.id, preview.contentSha256) { mutableStateOf(false) }
    MuseSurface(
        modifier = modifier.fillMaxWidth().padding(horizontal = MuseSpacing.sm, vertical = MuseSpacing.xs),
        shape = MuseShapes.medium,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        Column(
            modifier = Modifier.padding(MuseSpacing.md),
            verticalArrangement = Arrangement.spacedBy(MuseSpacing.xs),
        ) {
            Text(
                stringResource(R.string.muse_plugins_install_confirm_title, preview.name),
                style = MaterialTheme.typography.titleMedium,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                stringResource(R.string.plugin_chat_install_identity, preview.version, preview.publisherId, preview.runtime),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (preview.description.isNotBlank()) {
                Text(preview.description, style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            Text(
                stringResource(R.string.muse_plugins_install_confirm_capabilities, capabilityText),
                style = MaterialTheme.typography.bodySmall,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
            )
            MuseCapsuleButton(
                text = stringResource(R.string.plugin_chat_install_review_more),
                variant = IosCapsuleButtonVariant.Text,
                onClick = { showDetails = true },
            )
            if (preview.requiresPublisherTrust) {
                Text(
                    stringResource(R.string.plugin_chat_install_trust_effect, preview.publisherKeyFingerprint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            MuseCapsuleButton(
                text = stringResource(
                    if (preview.requiresPublisherTrust) R.string.muse_plugins_install_trust_publisher_action
                    else R.string.muse_plugins_install_confirm_action,
                ),
                onClick = onApprove,
            )
            MuseCapsuleButton(
                text = stringResource(R.string.tool_approval_deny),
                variant = IosCapsuleButtonVariant.Text,
                onClick = onDeny,
            )
        }
    }
    if (showDetails) {
        MuseDialog(
            onDismissRequest = { showDetails = false },
            title = preview.name,
            content = { io.zer0.muse.ui.settings.PluginInstallPreviewContent(preview) },
        )
    }
}
