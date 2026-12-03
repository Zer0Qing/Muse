package io.zer0.muse.ui.agentbot

import io.zer0.muse.ui.common.form.MuseTextAction
import android.content.ClipData
import android.content.ClipboardManager
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import io.zer0.ai.core.MessageRole
import io.zer0.common.Logger
import io.zer0.muse.R
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.zer0.muse.data.ChatPreferences
import io.zer0.muse.data.SettingsRepository
import io.zer0.muse.data.agentbot.toAgentTranscriptMessage
import io.zer0.muse.data.session.AgentChatHistoryCursor
import io.zer0.muse.data.session.AgentChatHistoryEntry
import io.zer0.muse.data.session.AgentChatHistoryPage
import io.zer0.muse.data.session.SessionRepository
import io.zer0.muse.transformer.InternalMarkupSanitizer
import io.zer0.muse.ui.common.media.FullScreenMediaViewer
import io.zer0.muse.ui.common.state.MuseSpinner
import io.zer0.muse.ui.common.surface.CardGroup
import io.zer0.muse.ui.common.surface.navigationItem
import io.zer0.muse.ui.settings.SettingsSubPageScaffold
import io.zer0.muse.ui.theme.MuseDateFormats
import io.zer0.muse.ui.theme.MuseSpacing
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.collect
import org.koin.compose.koinInject
import java.util.Date

private sealed interface HistoryLoad<out T> {
    data object Loading : HistoryLoad<Nothing>
    data object Failed : HistoryLoad<Nothing>
    data object Unavailable : HistoryLoad<Nothing>
    data class Ready<T>(val value: T) : HistoryLoad<T>
}

@Composable
internal fun AgentChatHistoryDialog(assistantId: String, currentSessionId: String?, onDismiss: () -> Unit) {
    val repository = koinInject<SessionRepository>()
    key(assistantId) {
        var selectedId by remember { mutableStateOf<String?>(null) }
        var retry by remember { mutableStateOf(0) }
        val load by produceState<HistoryLoad<List<AgentChatHistoryEntry>>>(HistoryLoad.Loading, repository, retry) {
            value = HistoryLoad.Loading
            try {
                repository.observeAgentChatHistory(assistantId).collect { value = HistoryLoad.Ready(it) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Logger.w("AgentChatHistory", "Unable to load the chat list: ${error.javaClass.simpleName}")
                value = HistoryLoad.Failed
            }
        }
        val selected = when (val state = load) {
            is HistoryLoad.Ready -> state.value.firstOrNull { it.id == selectedId }
            HistoryLoad.Loading, HistoryLoad.Failed, HistoryLoad.Unavailable -> null
        }
        val back: () -> Unit = { if (selected == null) onDismiss() else selectedId = null }
        Dialog(
            onDismissRequest = back,
            properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
        ) {
            if (selected != null) {
                key(selected.id) { AgentChatHistoryConversation(repository, assistantId, selected, back) }
            } else {
                SettingsSubPageScaffold(title = stringResource(R.string.agent_chat_history_title), onBack = back) {
                    when (val state = load) {
                        HistoryLoad.Loading -> item { MuseSpinner() }
                        HistoryLoad.Failed, HistoryLoad.Unavailable -> item { AgentChatHistoryFailure { retry++ } }
                        is HistoryLoad.Ready -> {
                            if (state.value.isEmpty()) item { Text(stringResource(R.string.agent_chat_history_empty)) }
                            items(state.value, key = AgentChatHistoryEntry::id) { entry ->
                                val date = MuseDateFormats.dateTimeShort().format(Date(entry.updatedAt))
                                val preview = InternalMarkupSanitizer.displayContent(entry.lastMessagePreview).take(160)
                                val title = entry.title.ifBlank { stringResource(R.string.agent_chat_history_title) }
                                val current = if (entry.id == currentSessionId) stringResource(R.string.agent_chat_history_current) else ""
                                CardGroup {
                                    navigationItem(
                                        key = entry.id,
                                        title = title,
                                        subtitle = listOf(current, date, preview).filter(String::isNotBlank).joinToString(" · "),
                                        onClick = { selectedId = entry.id },
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun AgentChatHistoryConversation(
    repository: SessionRepository,
    assistantId: String,
    entry: AgentChatHistoryEntry,
    onBack: () -> Unit,
) {
    val settings = koinInject<SettingsRepository>()
    val preferences by settings.chatPreferencesFlow.collectAsStateWithLifecycle(initialValue = ChatPreferences())
    var cursors by remember { mutableStateOf(listOf<AgentChatHistoryCursor?>(null)) }
    var retry by remember { mutableStateOf(0) }
    var media by remember { mutableStateOf<Pair<List<String>, Int>?>(null) }
    val before = cursors.last()
    val load by key(before, retry) {
        produceState<HistoryLoad<AgentChatHistoryPage>>(HistoryLoad.Loading) {
            try {
                val page = repository.readAgentChatHistory(assistantId, entry.id, before)
                value = if (page == null) HistoryLoad.Unavailable else HistoryLoad.Ready(page)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Logger.w("AgentChatHistory", "Unable to load messages: ${error.javaClass.simpleName}")
                value = HistoryLoad.Failed
            }
        }
    }
    val context = LocalContext.current
    val clipboard = remember(context) { context.getSystemService(ClipboardManager::class.java) }
    val title = entry.title.ifBlank { stringResource(R.string.agent_chat_history_title) }
    key(before) {
        SettingsSubPageScaffold(title = title, onBack = onBack) {
            when (val state = load) {
                HistoryLoad.Loading -> item { MuseSpinner() }
                HistoryLoad.Failed -> item { AgentChatHistoryFailure { retry++ } }
                HistoryLoad.Unavailable -> item { Text(stringResource(R.string.agent_chat_history_unavailable)) }
                is HistoryLoad.Ready -> {
                    val older = state.value.older
                    if (older != null || cursors.size > 1) {
                        item(key = "page_actions") {
                            Row(horizontalArrangement = Arrangement.spacedBy(MuseSpacing.sm)) {
                                if (older != null) {
                                    MuseTextAction(
                                        text = stringResource(R.string.agent_chat_history_older),
                                        onClick = { if (cursors.last() == before) cursors = cursors + older },
                                    )
                                }
                                if (cursors.size > 1) {
                                    MuseTextAction(
                                        text = stringResource(R.string.agent_chat_history_newer),
                                        onClick = { if (cursors.last() == before) cursors = cursors.dropLast(1) },
                                    )
                                }
                            }
                        }
                    }
                    val messages = state.value.messages.filter { it.role == MessageRole.USER || it.role == MessageRole.ASSISTANT }
                    if (messages.isEmpty()) item { Text(stringResource(R.string.agent_chat_history_no_messages)) }
                    items(messages, key = { it.id.toString() }) { message ->
                        AgentMessageBubble(
                            message = message.toAgentTranscriptMessage(),
                            reactions = emptyList(),
                            chatPreferences = preferences.copy(showTimestamp = true),
                            onCopy = {
                                val text = InternalMarkupSanitizer.displayContent(message.content)
                                clipboard?.setPrimaryClip(ClipData.newPlainText(null, text))
                            },
                            onRetry = {},
                            onDelete = {},
                            onReact = {},
                            onRemoveReaction = {},
                            onOpenMediaViewer = { images, index -> media = images to index },
                            readOnly = true,
                        )
                    }
                }
            }
        }
    }
    media?.let { (images, index) ->
        FullScreenMediaViewer(images = images, initialIndex = index, onDismiss = { media = null })
    }
}

@Composable
private fun AgentChatHistoryFailure(onRetry: () -> Unit) {
    Text(stringResource(R.string.agent_chat_history_failed), color = MaterialTheme.colorScheme.error)
    MuseTextAction(text = stringResource(R.string.common_retry), onClick = onRetry)
}
