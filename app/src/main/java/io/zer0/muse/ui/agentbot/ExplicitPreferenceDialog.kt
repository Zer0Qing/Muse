package io.zer0.muse.ui.agentbot

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import io.zer0.memory.runtime.MemoryScopeKey
import io.zer0.muse.R
import io.zer0.muse.ui.common.feedback.MuseDialog
import io.zer0.muse.ui.common.form.MuseTextField
import io.zer0.muse.ui.theme.MuseSpacing

internal data class ExplicitPreferenceDraft(
    val scope: MemoryScopeKey,
    val assistantName: String,
    val spaceName: String,
    val originSessionId: String,
    val restoreGeneration: Long,
    val saving: Boolean = false,
    val error: Int? = null,
    val sourceMessageId: String? = null,
    val initialText: String = "",
)

@Composable
internal fun ExplicitPreferenceDialog(
    draft: ExplicitPreferenceDraft,
    onDismiss: () -> Unit,
    onSave: (String) -> Unit,
) {
    var text by remember(draft.scope, draft.originSessionId, draft.sourceMessageId) { mutableStateOf(draft.initialText) }
    val scopeChanged = draft.error == R.string.agent_about_you_preference_scope_changed
    val sourceChanged = draft.error == R.string.agent_about_you_preference_message_changed
    MuseDialog(
        onDismissRequest = onDismiss,
        title = stringResource(R.string.agent_about_you_preference_add),
        content = {
            Column(verticalArrangement = Arrangement.spacedBy(MuseSpacing.sm)) {
                Text(
                    text = stringResource(
                        R.string.agent_about_you_preference_target, draft.assistantName, draft.spaceName,
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                MuseTextField(
                    value = text,
                    onValueChange = { text = it },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text(stringResource(R.string.agent_about_you_preference_text)) },
                    enabled = !draft.saving,
                    minLines = 2,
                    maxLines = 6,
                )
                draft.error?.let {
                    Text(stringResource(it), color = MaterialTheme.colorScheme.error)
                }
            }
        },
        confirmText = stringResource(R.string.common_save),
        confirmEnabled = !draft.saving && !scopeChanged && !sourceChanged && text.isNotBlank(),
        onConfirm = { onSave(text) },
    )
}
