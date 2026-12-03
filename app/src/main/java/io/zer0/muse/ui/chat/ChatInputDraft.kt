package io.zer0.muse.ui.chat

import io.zer0.common.AppJson
import io.zer0.common.Logger
import kotlinx.serialization.Serializable

@Serializable
internal data class ChatInputDraft(
    val text: String = "",
    val documents: List<PendingDocument> = emptyList(),
) {
    val hasContent: Boolean get() = text.isNotBlank() || documents.isNotEmpty()

    fun encode(): String = if (documents.isEmpty() && !text.startsWith(PREFIX)) {
        text
    } else {
        PREFIX + AppJson.encodeToString(serializer(), this)
    }

    fun forRestore(pendingTexts: List<String>, lastSentText: String?): ChatInputDraft {
        if (documents.isEmpty()) return ChatInputDraft(dropAlreadySentDraft(text, pendingTexts, lastSentText))
        val submittedText = buildSendText(text.trim(), documents.map { it.content })
        return if (dropAlreadySentDraft(submittedText, pendingTexts, lastSentText).isEmpty()) ChatInputDraft() else this
    }

    companion object {
        private const val PREFIX = "\u001eMuseDraft:1\n"

        fun capture(text: String, documents: List<PendingDocument>) =
            ChatInputDraft(text, documents.filter(PendingDocument::persistWithDraft).map { it.copy(uri = null) })

        fun decode(value: String): ChatInputDraft {
            if (!value.startsWith(PREFIX)) return ChatInputDraft(text = value)
            return runCatching { AppJson.decodeFromString(serializer(), value.removePrefix(PREFIX)) }
                .onFailure { Logger.w("ChatInputDraft", "无法解析会话草稿: ${it.javaClass.simpleName}") }
                .getOrElse { ChatInputDraft(text = value) }
        }
    }
}
