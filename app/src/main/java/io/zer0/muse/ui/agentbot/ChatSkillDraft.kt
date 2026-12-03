package io.zer0.muse.ui.agentbot

internal const val MAX_CHAT_SKILL_NAME = 48

internal data class ChatSkillDraft(
    val scope: ReplyPreferenceScope,
    val assistantName: String,
    val spaceName: String,
    val messageId: String,
    val sourceText: String,
    val saving: Boolean = false,
    val error: Int? = null,
)

internal data class ChatSkillSelection(val id: String, val name: String)
