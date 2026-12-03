package io.zer0.muse.ui.agentbot

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

internal data class ReplyPreferenceScope(
    val assistantId: String,
    val sessionId: String,
    val spaceId: String,
    val scopeGeneration: Long,
    val restoreGeneration: Long,
) {
    fun matchesConversation(assistantId: String, sessionId: String, generation: Long, restore: Long): Boolean =
        this.assistantId == assistantId && scopeGeneration == generation && restoreGeneration == restore &&
            (this.sessionId.isBlank() || this.sessionId == sessionId)
}

internal data class ReplyPreferenceEditor(val scope: ReplyPreferenceScope, val initialText: String)

internal class TurnAttachmentDraft<T> {
    data class Attachment<T>(val scope: ReplyPreferenceScope, val value: T, val submissionId: Long? = null)

    private val _attachment = MutableStateFlow<Attachment<T>?>(null)
    val attachment = _attachment.asStateFlow()

    fun attach(scope: ReplyPreferenceScope, value: T) {
        _attachment.value = Attachment(scope, value)
    }

    fun clear() {
        _attachment.value = null
    }

    fun clearOtherSpace(spaceId: String) {
        _attachment.update { current -> current?.takeIf { it.scope.spaceId == spaceId } }
    }

    fun clearIf(predicate: (T) -> Boolean) {
        _attachment.update { current -> current?.takeUnless { predicate(it.value) } }
    }

    fun reserve(submissionId: Long): Attachment<T>? {
        val pending = _attachment.value ?: return null
        if (pending.submissionId != null) return null
        val reserved = pending.copy(submissionId = submissionId)
        return reserved.takeIf { _attachment.compareAndSet(pending, reserved) }
    }

    fun settle(reserved: Attachment<T>?, accepted: Boolean): Boolean {
        if (reserved == null) return false
        return _attachment.compareAndSet(reserved, if (accepted) null else reserved.copy(submissionId = null))
    }
}
