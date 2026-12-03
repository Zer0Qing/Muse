package io.zer0.muse.channel

import java.io.File

internal const val CHANNEL_MEDIA_DIRECTORY = "channel_media"

private val STORAGE_PREFIX = Regex("^(?:[0-9a-fA-F]{8}-(?:[0-9a-fA-F]{4}-){3}[0-9a-fA-F]{12}|[0-9]{13})_")

internal fun channelAttachmentDisplayName(path: String): String {
    val name = File(path).name
    return safeChannelFileName(name.replaceFirst(STORAGE_PREFIX, "")).ifBlank { safeChannelFileName(name) }
}

internal fun resolveChannelAttachment(filesDir: File, path: String): File? {
    val root = File(filesDir.canonicalFile, CHANNEL_MEDIA_DIRECTORY)
    val requested = File(path)
    if (!requested.isAbsolute || requested.parentFile?.canonicalFile != root) return null
    val target = File(root, requested.name)
    return target.takeIf { requested.canonicalFile == target && it.isFile }
}

internal fun ChannelConversationStore.Turn.inboundAttachmentRef(): ChannelConversationStore.AttachmentRef? =
    mediaPath.takeIf { role == "user" && it.isNotBlank() }?.let { ChannelConversationStore.AttachmentRef(it, at) }

internal fun ChannelConversationStore.Conversation.attachmentReferences(): List<ChannelConversationStore.AttachmentRef> =
    (turns.mapNotNull { it.inboundAttachmentRef() }.asReversed() + archivedAttachments.asReversed())
        .distinctBy { it.path }
        .sortedByDescending { it.receivedAt }

internal data class ChannelAttachmentSelection(
    val channelId: String,
    val replyScope: String,
    val from: String,
    val path: String,
    val generation: Long,
) {
    fun matchesConversation(channelId: String, replyScope: String, from: String): Boolean =
        this.channelId == channelId && this.replyScope == replyScope && this.from == from

    fun hasSource(conversation: ChannelConversationStore.Conversation?, currentGeneration: Long): Boolean =
        generation == currentGeneration && path.isNotBlank() && conversation != null &&
            (conversation.turns.any { it.role == "user" && it.mediaPath == path } ||
                conversation.archivedAttachments.any { it.path == path })
}
