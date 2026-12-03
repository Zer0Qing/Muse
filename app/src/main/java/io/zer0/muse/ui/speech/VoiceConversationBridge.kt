package io.zer0.muse.ui.speech

import io.zer0.ai.core.UIMessage
import kotlinx.coroutines.flow.StateFlow

internal data class VoiceConversationOrigin(val sessionId: String, val assistantId: String, val restoreGeneration: Long)

internal interface VoiceConversationBridge {
    val assistantName: StateFlow<String>
    val isCurrent: StateFlow<Boolean>
    val isGenerating: StateFlow<Boolean>
    val messages: StateFlow<List<UIMessage>>

    fun isCurrentSession(): Boolean
    fun isGeneratingReply(): Boolean

    /** Returns the assistant message id assigned by the send queue. */
    fun sendVoiceUtterance(text: String): String?

    fun stopGeneration(replyId: String)
}
