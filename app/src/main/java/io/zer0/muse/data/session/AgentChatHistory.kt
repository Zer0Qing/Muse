package io.zer0.muse.data.session

import io.zer0.ai.core.UIMessage

data class AgentChatHistoryEntry(
    val id: String,
    val title: String,
    val updatedAt: Long,
    val lastMessagePreview: String,
)

internal data class AgentChatHistoryCursor(val sequence: Long, val createdAt: Long, val messageId: String)

internal data class AgentChatHistoryPage(val messages: List<UIMessage>, val older: AgentChatHistoryCursor?)
