package io.zer0.muse.ui.agentbot

import io.zer0.muse.ui.common.form.MuseTextAction
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import io.zer0.common.Logger
import io.zer0.common.resultOf
import io.zer0.muse.R
import io.zer0.muse.data.skill.SkillEntity
import io.zer0.muse.tools.SkillImporter
import io.zer0.muse.ui.common.feedback.MuseDialog
import io.zer0.muse.ui.common.form.MuseTextField
import io.zer0.muse.ui.common.settings.ConfirmDeleteDialog
import io.zer0.muse.ui.theme.MuseSpacing

@Composable
internal fun ChatSkillEditorDialog(draft: ChatSkillDraft, onDismiss: () -> Unit, onSave: (String, String) -> Unit) {
    var name by remember(draft.scope, draft.messageId) {
        mutableStateOf(draft.sourceText.lineSequence().first().take(MAX_CHAT_SKILL_NAME))
    }
    var instructions by remember(draft.scope, draft.messageId) { mutableStateOf(draft.sourceText) }
    val exceedsLimit = instructions.trim().length > SkillImporter.MAX_PROMPT_CHARS
    val invalidated = draft.error == R.string.agent_about_you_preference_scope_changed ||
        draft.error == R.string.agent_about_you_preference_message_changed
    MuseDialog(
        title = stringResource(R.string.agent_chat_skill_create),
        onDismissRequest = onDismiss,
        confirmText = stringResource(R.string.common_save),
        confirmEnabled = !draft.saving && !invalidated && !exceedsLimit && name.isNotBlank() && instructions.isNotBlank(),
        onConfirm = { onSave(name, instructions) },
        content = {
            Column(verticalArrangement = Arrangement.spacedBy(MuseSpacing.sm)) {
                Text(
                    stringResource(R.string.agent_about_you_preference_target, draft.assistantName, draft.spaceName),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                MuseTextField(
                    value = name,
                    onValueChange = { name = it.take(MAX_CHAT_SKILL_NAME) },
                    label = { Text(stringResource(R.string.common_name)) },
                    modifier = Modifier.fillMaxWidth(),
                    enabled = !draft.saving,
                    singleLine = true,
                )
                MuseTextField(
                    value = instructions,
                    onValueChange = { instructions = it },
                    label = { Text(stringResource(R.string.agent_chat_skill_instructions)) },
                    modifier = Modifier.fillMaxWidth(),
                    enabled = !draft.saving,
                    minLines = 3,
                    maxLines = 7,
                )
                if (exceedsLimit) {
                    Text(stringResource(R.string.agent_chat_skill_limit, SkillImporter.MAX_PROMPT_CHARS), color = MaterialTheme.colorScheme.error)
                }
                draft.error?.let { Text(stringResource(it), color = MaterialTheme.colorScheme.error) }
            }
        },
    )
}

@Composable
internal fun ChatSkillDetailsDialog(
    skill: SkillEntity,
    readSource: suspend (SkillEntity) -> String?,
    onUse: () -> Unit,
    onDelete: () -> Unit,
    onDismiss: () -> Unit,
) {
    var showingSource by remember(skill.id) { mutableStateOf(false) }
    var showingTrial by remember(skill.id) { mutableStateOf(false) }
    var deleteConfirm by remember(skill.id) { mutableStateOf(false) }
    if (showingTrial) {
        SavedTeachSkillTrialDialog(skill) { showingTrial = false }
        return
    }
    if (deleteConfirm) {
        ConfirmDeleteDialog(
            title = stringResource(R.string.agent_chat_skill_delete),
            itemName = skill.name,
            onConfirm = { onDelete(); onDismiss() },
            onDismiss = { deleteConfirm = false },
        )
        return
    }
    MuseDialog(
        title = skill.name,
        onDismissRequest = onDismiss,
        confirmText = stringResource(R.string.agent_chat_skill_use),
        confirmEnabled = skill.enabled,
        onConfirm = onUse,
        dismissText = stringResource(R.string.common_close),
        content = {
            Column(verticalArrangement = Arrangement.spacedBy(MuseSpacing.sm)) {
                Text(stringResource(R.string.agent_chat_skill_scope), style = MaterialTheme.typography.bodySmall)
                Text(SkillImporter.decodePromptText(skill.implementationKotlin).orEmpty(), style = MaterialTheme.typography.bodyMedium)
                if (skill.teachProfileJson.isNotBlank()) {
                    MuseTextAction(text = stringResource(R.string.agent_hub_teach_trial_run), onClick = { showingTrial = true })
                }
                if (skill.sourceMessageId.isNotBlank()) {
                    MuseTextAction(text = stringResource(if (showingSource) R.string.common_close else R.string.agent_chat_skill_view_source), onClick = { showingSource = !showingSource })
                }
                if (showingSource) {
                    val source by produceState<SourcePreview>(SourcePreview.Loading, skill.id) {
                        value = resultOf { readSource(skill) }
                            .onError { _, error -> Logger.w("ChatSkillDetails", "无法读取技能来源", error) }
                            .getOrNull()?.let { SourcePreview.Found(it) }
                            ?: SourcePreview.Unavailable
                    }
                    Text(
                        text = when (val preview = source) {
                            SourcePreview.Loading -> stringResource(R.string.agent_chat_skill_source_loading)
                            SourcePreview.Unavailable -> stringResource(R.string.agent_chat_skill_source_unavailable)
                            is SourcePreview.Found -> preview.text
                        },
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                MuseTextAction(text = stringResource(R.string.agent_chat_skill_delete), onClick = { deleteConfirm = true }, destructive = true)
            }
        },
    )
}

private sealed interface SourcePreview {
    data object Loading : SourcePreview
    data object Unavailable : SourcePreview
    data class Found(val text: String) : SourcePreview
}
