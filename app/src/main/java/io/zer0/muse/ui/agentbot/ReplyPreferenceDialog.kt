package io.zer0.muse.ui.agentbot

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import io.zer0.muse.R
import io.zer0.muse.data.agentbot.MAX_REPLY_PREFERENCE_CHARS
import io.zer0.muse.ui.common.feedback.MuseDialog
import io.zer0.muse.ui.common.form.MuseTextField

@Composable
internal fun ReplyPreferenceDialog(editor: ReplyPreferenceEditor, onDismiss: () -> Unit, onAttach: (String) -> Unit) {
    var text by remember(editor) { mutableStateOf(editor.initialText) }
    MuseDialog(
        title = stringResource(R.string.agent_reply_preference_title),
        onDismissRequest = onDismiss,
        confirmText = stringResource(R.string.agent_reply_preference_apply),
        confirmEnabled = text.isNotBlank(),
        onConfirm = { onAttach(text) },
        content = {
            MuseTextField(
                value = text,
                onValueChange = { text = it.take(MAX_REPLY_PREFERENCE_CHARS) },
                modifier = Modifier.fillMaxWidth(),
                label = { Text(stringResource(R.string.agent_reply_preference_input)) },
                minLines = 2,
                maxLines = 6,
            )
        },
    )
}
