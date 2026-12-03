package io.zer0.muse.ui.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.zer0.ai.core.UIMessage
import io.zer0.common.Logger
import io.zer0.common.resultOf
import io.zer0.muse.R
import io.zer0.muse.data.knowledge.KnowledgeDocEntity
import io.zer0.muse.data.prompttemplate.PromptTemplate
import io.zer0.muse.ui.assistant.ModelSwitchSheet
import io.zer0.muse.ui.common.feedback.MuseDialog
import io.zer0.muse.ui.common.feedback.MuseToast
import io.zer0.muse.ui.common.form.IosCapsuleButtonVariant
import io.zer0.muse.ui.common.form.MuseBottomSheet
import io.zer0.muse.ui.common.form.MuseCapsuleButton
import io.zer0.muse.ui.common.form.MuseTextField
import io.zer0.muse.ui.common.formatToolDuration
import io.zer0.muse.ui.common.icons.MuseIcons
import io.zer0.muse.ui.common.media.AssistantAvatar
import io.zer0.muse.ui.common.state.MuseEmptyState
import io.zer0.muse.ui.common.state.MuseSpinner
import io.zer0.muse.ui.common.surface.MuseDivider
import io.zer0.muse.ui.common.surface.MuseListItem
import io.zer0.muse.ui.taskcard.AgentPlan
import io.zer0.muse.ui.taskcard.AgentPlanStepStatus
import io.zer0.muse.ui.theme.MuseDateFormats
import io.zer0.muse.ui.theme.MusePaddings
import io.zer0.muse.ui.theme.MuseShapes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val TEMPLATE_VARIABLE = Regex("\\{\\{[^}]{1,40}\\}\\}")
private val WHITESPACE = Regex("\\s+")

/** v1.25: 委托给助手 Sheet 的两种触发模式。 */
internal sealed class DelegateSheetMode {
    /** 把提示前置到当前输入框,然后自动发送。 */
    data object Input : DelegateSheetMode()

    /** 引用某条消息,新建一条委托消息并自动发送。 */
    data class Message(val msg: UIMessage) : DelegateSheetMode()
}

/** B2-03: ChatScreen 的 sheet/弹窗状态集中管理。 */
internal class ChatSheetState {
    var showModelSheet by androidx.compose.runtime.mutableStateOf(false)
    var showKnowledgeSheet by androidx.compose.runtime.mutableStateOf(false)
    var showPromptTemplateSheet by androidx.compose.runtime.mutableStateOf(false)
    var selectedTemplate by mutableStateOf<ChatTemplateSelection?>(null)
    var showSessionSheet by androidx.compose.runtime.mutableStateOf(false)
    var showAssistantSwitchSheet by androidx.compose.runtime.mutableStateOf(false)
    var showDelegateSheet by androidx.compose.runtime.mutableStateOf<DelegateSheetMode?>(null)
    var showToolCallSheet by androidx.compose.runtime.mutableStateOf(false)
    var editingMessage by androidx.compose.runtime.mutableStateOf<io.zer0.ai.core.UIMessage?>(null)
    var editingUserMessage by androidx.compose.runtime.mutableStateOf<io.zer0.ai.core.UIMessage?>(null)
    var showExportSheet by androidx.compose.runtime.mutableStateOf(false)
    var asrTipDialogShown by androidx.compose.runtime.mutableStateOf(false)
}

internal data class ChatTemplateSelection(
    val template: PromptTemplate,
    val sessionId: String?,
    val isAgentMode: Boolean,
)

/**
 * B2-03: ChatScreen 的 sheet/弹窗宿主。状态由 [ChatSheetState] 持有,
 * ChatScreen 只负责触发,展示逻辑全部下沉到这里。
 */
@androidx.compose.runtime.Composable
internal fun ChatSheetHost(
    sheetState: ChatSheetState,
    viewModel: ChatViewModel,
    knowledgeDocs: List<io.zer0.muse.data.knowledge.KnowledgeDocEntity>,
    onLaunchSystemSpeech: () -> Unit,
    ioScope: kotlinx.coroutines.CoroutineScope,
    onOpenPromptTemplateManager: () -> Unit,
) {
    val uiState by viewModel.state.collectAsStateWithLifecycle()
    val messages by viewModel.messages.collectAsStateWithLifecycle()
    val context = androidx.compose.ui.platform.LocalContext.current

    // 阶段 5: 模型切换底部面板
    if (sheetState.showModelSheet) {
        ModelSwitchSheet(
            providers = uiState.providers,
            activeProviderId = uiState.activeProviderId,
            selectedModelId = uiState.selectedModelId,
            onPickProvider = viewModel::setActiveProvider,
            onPickModel = viewModel::setSelectedModel,
            onRefreshModels = viewModel::refreshModels,
            isFetchingModels = uiState.isFetchingModels,
            fetchModelsError = uiState.fetchModelsError,
            onDismiss = { sheetState.showModelSheet = false },
        )
    }
    // v1.58: Prompt 模板库选择
    if (sheetState.showPromptTemplateSheet) {
        MuseBottomSheet(
            onDismissRequest = { sheetState.showPromptTemplateSheet = false },
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = MusePaddings.contentGap),
            ) {
                Text(
                    text = stringResource(R.string.chat_prompt_templates_title),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.padding(MusePaddings.bubbleInner),
                )
                val templates = uiState.promptTemplates
                val categories = templates.map { it.category }.distinct()
                androidx.compose.foundation.lazy.LazyColumn(
                    modifier = Modifier.fillMaxWidth().heightIn(max = 480.dp),
                ) {
                    categories.forEach { category ->
                        item(key = "cat_$category") {
                            Text(
                                text = category,
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.outline,
                                modifier = Modifier.padding(horizontal = MusePaddings.screen, vertical = 6.dp),
                            )
                        }
                        items(
                            items = templates.filter { it.category == category },
                            key = { it.id },
                            contentType = { "prompt_template" },
                        ) { template ->
                            Surface(
                                onClick = {
                                    val current = viewModel.snapshot
                                    sheetState.selectedTemplate = ChatTemplateSelection(
                                        template, effectiveChatSessionId(current), current.isAgentMode,
                                    )
                                    sheetState.showPromptTemplateSheet = false
                                },
                                color = MaterialTheme.colorScheme.surface,
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Column(
                                    modifier = Modifier.padding(horizontal = MusePaddings.screen, vertical = 10.dp),
                                ) {
                                    Text(
                                        text = template.name,
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontWeight = FontWeight.Medium,
                                        color = MaterialTheme.colorScheme.onSurface,
                                    )
                                    Text(
                                        text = template.content.take(60).replace("\n", " "),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.padding(top = 2.dp),
                                    )
                                }
                            }
                        }
                    }
                }
            }
            MuseCapsuleButton(
                text = stringResource(R.string.prompt_template_manage_entry),
                onClick = {
                    sheetState.showPromptTemplateSheet = false
                    onOpenPromptTemplateManager()
                },
                variant = IosCapsuleButtonVariant.Text,
            )
        }
    }
    sheetState.selectedTemplate?.let { selection ->
        if (selection.isAgentMode == uiState.isAgentMode && selection.sessionId == effectiveChatSessionId(uiState)) {
            PromptTemplateDraftDialog(
                template = selection.template,
                currentInput = uiState.input,
                onApply = { content, replaceInput ->
                    sheetState.selectedTemplate = null
                    if (!viewModel.applyChatDraft(content, selection.sessionId, selection.isAgentMode, replaceInput)) {
                        MuseToast.show(context.getString(R.string.prompt_template_draft_changed))
                    }
                },
                onDismiss = { sheetState.selectedTemplate = null },
            )
        } else {
            androidx.compose.runtime.LaunchedEffect(selection) { sheetState.selectedTemplate = null }
        }
    }
    // v1.94: 工具调用历史 sheet(InputBar 动态胶囊点击展开)
    // v1.97: 合并展示任务待办 + 工具调用历史,可滑动查看
    if (sheetState.showToolCallSheet) {
        val latestPlan = uiState.agentPlans.values.maxByOrNull { it.createdAt }
        val effectiveSessionId = if (uiState.isAgentMode) uiState.agentSessionId else uiState.currentSessionId
        MuseBottomSheet(
            onDismissRequest = { sheetState.showToolCallSheet = false },
        ) {
            ToolCallHistorySheet(
                records = mergeToolCallRecords(
                    records = uiState.toolCallHistory,
                    messages = messages,
                    sessionId = effectiveSessionId.orEmpty(),
                ),
                agentPlan = latestPlan,
            )
        }
    }
    // v1.95: 系统语音识别首次使用提示(用户确认后调起系统 Intent)
    if (sheetState.asrTipDialogShown) {
        MuseDialog(
            onDismissRequest = { sheetState.asrTipDialogShown = false },
            title = stringResource(R.string.chat_asr_tip_title),
            content = {
                Text(
                    text = stringResource(R.string.chat_asr_tip_message),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            },
            confirmText = stringResource(R.string.chat_asr_tip_confirm),
            onConfirm = {
                sheetState.asrTipDialogShown = false
                onLaunchSystemSpeech()
            },
            onDismiss = { sheetState.asrTipDialogShown = false },
        )
    }
    // v0.29 P1-6: 知识库文档选择(MuseDialog 替代原 ModalBottomSheet,避免真机 scrim 卡死)
    if (sheetState.showKnowledgeSheet) {
        MuseDialog(
            onDismissRequest = { sheetState.showKnowledgeSheet = false },
            title = stringResource(R.string.chat_knowledge_dialog_title),
            content = {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    // 仅展示用户可见文档(isInternal=true 的内部开发文档供 LLM 通过
                    // knowledge_search 查询,不在「引用知识库」选择器中暴露给用户)
                    val visibleDocs = knowledgeDocs.filterNot { it.isInternal }
                    if (visibleDocs.isEmpty()) {
                        Text(
                            text = stringResource(R.string.chat_knowledge_empty),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(vertical = MusePaddings.largeGap),
                        )
                    } else {
                        visibleDocs.forEach { doc ->
                            MuseListItem(
                                headlineContent = { Text(doc.title, style = MaterialTheme.typography.bodyLarge) },
                                supportingContent = {
                                    Text(
                                        stringResource(R.string.chat_knowledge_doc_meta, doc.fileType, doc.content.length),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.outline,
                                    )
                                },
                                modifier = Modifier.clickable {
                                    // v0.29 P1-6: 选中后在输入框插入 @文档名 标记
                                    val mention = "@${doc.title} "
                                    val current = viewModel.state.value.input
                                    viewModel.updateInput(if (current.isBlank()) mention else "$current\n$mention")
                                    sheetState.showKnowledgeSheet = false
                                },
                            )
                        }
                    }
                }
            },
            onConfirm = null,
            dismissText = stringResource(R.string.common_close),
            onDismiss = { sheetState.showKnowledgeSheet = false },
        )
    }
    // v0.29 P3-17: 会话快速切换(MuseDialog 替代原 ModalBottomSheet,避免真机 scrim 卡死)
    if (sheetState.showSessionSheet) {
        MuseDialog(
            onDismissRequest = { sheetState.showSessionSheet = false },
            title = stringResource(R.string.chat_switch_session_title),
            content = {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    if (uiState.sessions.isEmpty()) {
                        Text(
                            text = stringResource(R.string.chat_no_sessions),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(vertical = MusePaddings.largeGap),
                        )
                    } else {
                        uiState.sessions.take(20).forEach { session ->
                            val isCurrent = session.id == uiState.currentSessionId
                            MuseListItem(
                                headlineContent = {
                                    Text(
                                        text = io.zer0.muse.data.session.displaySessionTitle(
                                            session.title,
                                            stringResource(R.string.chat_new_session),
                                        ),
                                        style = MaterialTheme.typography.bodyLarge,
                                        color = if (isCurrent) {
                                            MaterialTheme.colorScheme.primary
                                        } else {
                                            MaterialTheme.colorScheme.onSurface
                                        },
                                        fontWeight = if (isCurrent) FontWeight.SemiBold else FontWeight.Normal,
                                    )
                                },
                                supportingContent = session.lastMessagePreview.takeIf { it.isNotBlank() }?.let {
                                    {
                                        Text(
                                            text = it,
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.outline,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                },
                                modifier = Modifier.clickable {
                                    viewModel.switchSession(session.id)
                                    sheetState.showSessionSheet = false
                                },
                            )
                        }
                    }
                }
            },
            onConfirm = null,
            dismissText = stringResource(R.string.common_close),
            onDismiss = { sheetState.showSessionSheet = false },
        )
    }
    // v1.136 T1: 对话内更换助手(标题长按触发)
    if (sheetState.showAssistantSwitchSheet) {
        val currentAssistantId = uiState.currentAssistant?.id
        MuseDialog(
            onDismissRequest = { sheetState.showAssistantSwitchSheet = false },
            title = stringResource(R.string.chat_switch_assistant_title),
            content = {
                Column(modifier = Modifier.fillMaxWidth()) {
                    // P2-6: 停用的助手不出现在切换候选列表
                    val switchCandidates = uiState.assistants.filter { it.enabled }
                    if (switchCandidates.isEmpty()) {
                        Text(
                            text = stringResource(R.string.chat_switch_assistant_empty),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(vertical = MusePaddings.largeGap),
                        )
                    } else {
                        switchCandidates.forEach { assistant ->
                            val isCurrent = assistant.id == currentAssistantId
                            val unnamedAssistant = stringResource(R.string.chat_delegate_unnamed_assistant)
                            MuseListItem(
                                leadingContent = {
                                    AssistantAvatar(
                                        assistant = assistant,
                                        avatarSize = 36.dp,
                                    )
                                },
                                headlineContent = {
                                    Text(
                                        text = assistant.name.takeIf { it.isNotBlank() } ?: unnamedAssistant,
                                        style = MaterialTheme.typography.bodyLarge,
                                        color = if (isCurrent) {
                                            MaterialTheme.colorScheme.primary
                                        } else {
                                            MaterialTheme.colorScheme.onSurface
                                        },
                                        fontWeight = if (isCurrent) FontWeight.SemiBold else FontWeight.Normal,
                                    )
                                },
                                supportingContent = {
                                    // 同上：简介为空就说"没有简介"，不把提示词当介绍
                                    val desc = assistant.summary.ifBlank {
                                        stringResource(R.string.assistant_summary_empty)
                                    }
                                    if (desc.isNotBlank()) {
                                        Text(
                                            text = desc,
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.outline,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                },
                                trailingContent = if (isCurrent) {
                                    {
                                        Icon(
                                            imageVector = MuseIcons.check,
                                            contentDescription = stringResource(R.string.chat_switch_assistant_current),
                                            tint = MaterialTheme.colorScheme.primary,
                                            modifier = Modifier.size(18.dp),
                                        )
                                    }
                                } else {
                                    null
                                },
                                modifier = Modifier.clickable {
                                    if (!isCurrent) {
                                        // v1.0.54: 切换助手分派 — Agent Tab 切对话房间(该助手历史恢复/新建),
                                        //   任务 Tab 只换人(消息/历史绝不动)
                                        if (uiState.isAgentMode) {
                                            viewModel.switchAgentAssistant(assistant.id)
                                        } else {
                                            viewModel.setSessionAssistant(assistant.id)
                                        }
                                        val name = assistant.name.takeIf { it.isNotBlank() } ?: unnamedAssistant
                                        MuseToast.show(
                                            // v1.xxx U-12: 提示切换后将使用该助手的模型与记忆,管理预期
                                            context.getString(R.string.chat_switch_assistant_applied_hint, name),
                                        )
                                    }
                                    sheetState.showAssistantSwitchSheet = false
                                },
                            )
                        }
                    }
                }
            },
            onConfirm = null,
            dismissText = stringResource(R.string.common_close),
            onDismiss = { sheetState.showAssistantSwitchSheet = false },
        )
    }
    // v1.25: 委托给助手/团队选择(MuseDialog 替代原 ModalBottomSheet,避免真机 scrim 卡死)
    val delegateMode = sheetState.showDelegateSheet
    if (delegateMode != null) {
        // P2-6: 停用的助手不出现在委托候选列表
        val assistants = uiState.assistants.filter { it.enabled }
        val teams = uiState.multiAgentConfig.teams
        MuseDialog(
            onDismissRequest = { sheetState.showDelegateSheet = null },
            title = stringResource(R.string.chat_delegate_title),
            content = {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    if (assistants.isEmpty() && teams.isEmpty()) {
                        Text(
                            text = stringResource(R.string.chat_delegate_empty),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(vertical = MusePaddings.largeGap),
                        )
                    } else {
                        if (assistants.isNotEmpty()) {
                            Text(
                                text = stringResource(R.string.chat_delegate_assistants),
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.outline,
                                modifier = Modifier.padding(bottom = MusePaddings.contentGap),
                            )
                            assistants.forEach { assistant ->
                                val unnamedAssistant = stringResource(R.string.chat_delegate_unnamed_assistant)
                                MuseListItem(
                                    headlineContent = {
                                        Text(
                                            assistant.name.takeIf { it.isNotBlank() } ?: unnamedAssistant,
                                            style = MaterialTheme.typography.bodyLarge,
                                        )
                                    },
                                    supportingContent = {
                                        // 2026-11-20(P2-9):这里显示的是助手 systemPrompt 的前 60 字,
                                        // 未替换的 {{char}} / {{user_name}} 会原样漏到界面上。
                                        // 委托列表只是让人认人,没必要渲染变量 —— 直接剥掉占位符。
                                        val desc = assistant.systemPrompt
                                            .replace(TEMPLATE_VARIABLE, " ")
                                            .replace(WHITESPACE, " ")
                                            .trim()
                                            .take(60)
                                        if (desc.isNotBlank()) {
                                            Text(
                                                text = desc,
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.outline,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                    },
                                    modifier = Modifier.clickable {
                                        val name = assistant.name.takeIf { it.isNotBlank() } ?: unnamedAssistant
                                        when (delegateMode) {
                                            is DelegateSheetMode.Input -> {
                                                val current = viewModel.state.value.input
                                                val prompt = context.getString(
                                                    R.string.chat_delegate_assistant_prompt_input,
                                                    name,
                                                    current,
                                                )
                                                // 委托不再"点击即发送":拼装好的 prompt 先落进输入框停留,
                                                // 用户看得见将要发什么,可改可删再由自己按下发送。
                                                if (prompt.isNotBlank()) {
                                                    viewModel.updateInput(prompt)
                                                    sheetState.showDelegateSheet = null
                                                }
                                            }
                                            is DelegateSheetMode.Message -> {
                                                // M-S9: 委托空内容校验（v2.6.8: 按展示口径判断，卡片状态尾巴不算正文）
                                                val delegateBody =
                                                    io.zer0.muse.transformer.InternalMarkupSanitizer.displayContent(
                                                        delegateMode.msg.content,
                                                    )
                                                if (delegateBody.isBlank()) {
                                                    MuseToast.show(context.getString(R.string.chat_delegate_no_text))
                                                    return@clickable
                                                }
                                                val summary = delegateBody.take(200)
                                                val prompt = context.getString(R.string.chat_delegate_assistant_prompt_message, name)
                                                val content = buildQuotedContent(summary, prompt)
                                                if (content.isNotBlank()) {
                                                    viewModel.updateInput(content)
                                                    sheetState.showDelegateSheet = null
                                                }
                                            }
                                        }
                                    },
                                )
                            }
                        }
                        if (teams.isNotEmpty()) {
                            Text(
                                text = stringResource(R.string.chat_delegate_teams),
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.outline,
                                modifier = Modifier.padding(top = MusePaddings.itemGap, bottom = MusePaddings.contentGap),
                            )
                            teams.forEach { team ->
                                val unnamedTeam = stringResource(R.string.chat_delegate_unnamed_team)
                                MuseListItem(
                                    headlineContent = {
                                        Text(
                                            team.name.takeIf { it.isNotBlank() } ?: unnamedTeam,
                                            style = MaterialTheme.typography.bodyLarge,
                                        )
                                    },
                                    supportingContent = {
                                        val desc = team.description.takeIf { it.isNotBlank() }
                                        if (desc != null && desc.isNotBlank()) {
                                            Text(
                                                text = desc,
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.outline,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                    },
                                    modifier = Modifier.clickable {
                                        val name = team.name.takeIf { it.isNotBlank() } ?: unnamedTeam
                                        when (delegateMode) {
                                            is DelegateSheetMode.Input -> {
                                                val current = viewModel.state.value.input
                                                val prompt = context.getString(R.string.chat_delegate_team_prompt_input, name, current)
                                                // 委托不再"点击即发送":拼装好的 prompt 先落进输入框停留,
                                                // 用户看得见将要发什么,可改可删再由自己按下发送。
                                                if (prompt.isNotBlank()) {
                                                    viewModel.updateInput(prompt)
                                                    sheetState.showDelegateSheet = null
                                                }
                                            }
                                            is DelegateSheetMode.Message -> {
                                                // M-S9: 委托空内容校验（v2.6.8: 按展示口径判断，卡片状态尾巴不算正文）
                                                val delegateBody =
                                                    io.zer0.muse.transformer.InternalMarkupSanitizer.displayContent(
                                                        delegateMode.msg.content,
                                                    )
                                                if (delegateBody.isBlank()) {
                                                    MuseToast.show(context.getString(R.string.chat_delegate_no_text))
                                                    return@clickable
                                                }
                                                val summary = delegateBody.take(200)
                                                val prompt = context.getString(R.string.chat_delegate_team_prompt_message, name)
                                                val content = buildQuotedContent(summary, prompt)
                                                if (content.isNotBlank()) {
                                                    viewModel.updateInput(content)
                                                    sheetState.showDelegateSheet = null
                                                }
                                            }
                                        }
                                    },
                                )
                            }
                        }
                    }
                }
            },
            onConfirm = null,
            dismissText = stringResource(R.string.common_close),
            onDismiss = { sheetState.showDelegateSheet = null },
        )
    }
    // 功能4: 导出格式选择(Markdown / HTML / PDF 三选一,分段选择器)
    if (sheetState.showExportSheet) {
        io.zer0.muse.ui.chat.ExportFormatPickerDialog(
            onDismiss = { sheetState.showExportSheet = false },
            onFormatSelected = { format ->
                sheetState.showExportSheet = false
                ioScope.launch {
                    when (format) {
                        io.zer0.muse.data.export.ExportFormat.MARKDOWN -> {
                            // Markdown:沿用原有逻辑,通过 ACTION_SEND 分享纯文本
                            val (mime, content) = viewModel.exportSession(
                                io.zer0.muse.ui.chat.ExportFormat.MARKDOWN,
                            )
                            shareText(context, mime, content)
                        }
                        io.zer0.muse.data.export.ExportFormat.HTML -> {
                            // HTML:导出为单文件,写入 cacheDir 后通过 FileProvider 分享
                            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                                val html = viewModel.exportSessionAsHtml()
                                val file = writeExportFile(context, "muse-export", "html", html.toByteArray())
                                shareFile(context, file, "text/html")
                            }
                        }
                        io.zer0.muse.data.export.ExportFormat.PDF -> {
                            // PDF:用 PdfDocument 渲染分页文档,通过 FileProvider 分享
                            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                                val file = viewModel.exportSessionAsPdf(context)
                                shareFile(context, file, "application/pdf")
                            }
                        }
                    }
                }
            },
        )
    }
    // 编辑用户消息：独立弹窗编辑，不占用主输入栏
    sheetState.editingUserMessage?.let { msg ->
        // 前端修复 (持久化-8): 编辑草稿改 rememberSaveable,key 保持 msg.id
        // v2.6.8: 草稿用展示口径 —— 卡片状态尾巴是机器字段，不能进编辑框（否则用户
        // 一保存就把不可见的 JSON 变成可见文本，或把整段尾巴再拼回去）。
        var draft by rememberSaveable(msg.id) {
            mutableStateOf(io.zer0.muse.transformer.InternalMarkupSanitizer.displayContent(msg.content))
        }
        MuseDialog(
            onDismissRequest = { sheetState.editingUserMessage = null },
            title = stringResource(R.string.edit_message_title),
            content = {
                Column(modifier = Modifier.fillMaxWidth()) {
                    MuseTextField(
                        value = draft,
                        onValueChange = { draft = it },
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 120.dp, max = 320.dp),
                        label = { Text(stringResource(R.string.edit_message_content_label)) },
                        maxLines = 10,
                    )
                }
            },
            confirmText = stringResource(R.string.common_save),
            onConfirm = {
                viewModel.applyUserEdit(msg.id.toString(), draft.trim())
                sheetState.editingUserMessage = null
            },
            dismissText = stringResource(R.string.common_cancel),
            onDismiss = { sheetState.editingUserMessage = null },
        )
    }
    // 编辑助手消息(MuseDialog 替代原 ModalBottomSheet,避免真机 scrim 卡死)
    sheetState.editingMessage?.let { msg ->
        // 前端修复 (持久化-8): 编辑草稿改 rememberSaveable,key 保持 msg.id
        // v2.6.8: 同上，草稿一律走展示出口。
        var draft by rememberSaveable(msg.id) {
            mutableStateOf(io.zer0.muse.transformer.InternalMarkupSanitizer.displayContent(msg.content))
        }
        MuseDialog(
            onDismissRequest = { sheetState.editingMessage = null },
            title = stringResource(R.string.edit_message_title),
            content = {
                Column(modifier = Modifier.fillMaxWidth()) {
                    MuseTextField(
                        value = draft,
                        onValueChange = { draft = it },
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 120.dp, max = 320.dp),
                        label = { Text(stringResource(R.string.edit_message_content_label)) },
                        maxLines = 10,
                    )
                }
            },
            confirmText = stringResource(R.string.common_save),
            onConfirm = {
                viewModel.editAssistantMessage(msg.id, draft.trim())
                sheetState.editingMessage = null
            },
            dismissText = stringResource(R.string.common_cancel),
            onDismiss = { sheetState.editingMessage = null },
        )
    }

    // v1.201: 委派暂停确认弹窗(绑定到 uiState.activePauseRequest)
    io.zer0.muse.ui.taskcard.DelegationConfirmDialog(
        pauseRequest = uiState.activePauseRequest,
        onSubmit = { response ->
            uiState.activePauseRequest?.let { req ->
                viewModel.submitPauseDecision(req.requestId, response)
            }
        },
    )

    // v1.49: Vosk 模型下载弹窗已移除(离线识别能力随之移除)

    // v1.43: 产物卡片查看弹窗
    // v2.0.1: 分流逻辑抽到 ArtifactOpenHost（聊天页与产物中心共用）
    io.zer0.muse.ui.artifact.ArtifactOpenHost(
        artifact = uiState.selectedArtifact,
        onDismiss = { viewModel.dismissArtifactViewer() },
        onOpenChecklistSource = { sessionId, messageId ->
            if (effectiveChatSessionId(viewModel.snapshot) == sessionId) {
                viewModel.dismissArtifactViewer()
                viewModel.setTargetMessage(messageId, query = null)
            }
        },
        onUseChecklistDraft = { markdown ->
            val artifact = uiState.selectedArtifact
            if (artifact != null && viewModel.applyChatDraft(markdown, artifact.sessionId, uiState.isAgentMode, replaceInput = null)) {
                viewModel.dismissArtifactViewer()
            }
        },
    )
}

private const val MAX_VISIBLE_TOOL_TRACE_RECORDS = 50

/**
 * v1.94: 工具调用历史面板(底部 sheet 内容)。
 *
 * 展示当前会话期间所有工具调用记录(工具名 / 参数 / 结果 / 成功与否),
 * 由 InputBar 动态胶囊点击触发。历史面板本身使用 LazyColumn，展开详情也只
 * 组合最近的有限记录，避免复杂任务把整个 UI 一次性撑成巨型 Column。
 */
@Composable
private fun ToolCallHistorySheet(records: List<ToolCallRecord>, agentPlan: AgentPlan? = null, modifier: Modifier = Modifier) {
    val plan = agentPlan
    val summaries = summarizeToolTrace(records)
    // v2.0.1: 任务谱系 — 按轮次（turnId）聚合的步骤链（composable 上下文里预计算）
    val runs = remember(records) { groupToolRecordsIntoRuns(records) }
    val hasPlan = plan != null && plan.steps.isNotEmpty()

    LazyColumn(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(max = 480.dp),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(
            bottom = MusePaddings.contentGap,
        ),
    ) {
        if (hasPlan) {
            item(key = "tool_plan_title") {
                Text(
                    text = stringResource(R.string.chat_task_todo_title),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                Spacer(Modifier.height(MusePaddings.contentGap))
            }
            items(
                items = plan.steps,
                key = { step -> "tool_plan_${step.id}" },
                contentType = { "tool_plan_step" },
            ) { step ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = MusePaddings.labelVerticalGap),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    val statusColor = when (step.status) {
                        AgentPlanStepStatus.DONE -> MaterialTheme.colorScheme.primary
                        AgentPlanStepStatus.FAILED -> MaterialTheme.colorScheme.error
                        AgentPlanStepStatus.IN_PROGRESS -> MaterialTheme.colorScheme.primary
                        AgentPlanStepStatus.SKIPPED -> MaterialTheme.colorScheme.outline
                        AgentPlanStepStatus.PENDING -> MaterialTheme.colorScheme.outline
                        // Phase 3: 新增终态 — 超时按失败色显示,取消用弱化色
                        AgentPlanStepStatus.TIMED_OUT -> MaterialTheme.colorScheme.error
                        AgentPlanStepStatus.CANCELLED -> MaterialTheme.colorScheme.outline
                    }
                    when (step.status) {
                        AgentPlanStepStatus.DONE -> Icon(
                            MuseIcons.circleCheck,
                            null,
                            tint = statusColor,
                            modifier = Modifier.size(MusePaddings.screen),
                        )
                        AgentPlanStepStatus.FAILED -> Icon(
                            MuseIcons.alertCircle,
                            null,
                            tint = statusColor,
                            modifier = Modifier.size(MusePaddings.screen),
                        )
                        else -> Box(
                            modifier = Modifier
                                .size(MusePaddings.contentGap)
                                .clip(CircleShape)
                                .background(statusColor),
                        )
                    }
                    Spacer(Modifier.width(MusePaddings.contentGap))
                    Text(
                        text = step.title,
                        style = MaterialTheme.typography.bodyMedium,
                        color = if (step.status == AgentPlanStepStatus.PENDING ||
                            step.status == AgentPlanStepStatus.SKIPPED
                        ) {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        } else {
                            MaterialTheme.colorScheme.onSurface
                        },
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        text = stringResource(step.status.labelRes),
                        style = MaterialTheme.typography.labelSmall,
                        color = statusColor,
                    )
                }
            }
            item(key = "tool_plan_divider") {
                Spacer(Modifier.height(MusePaddings.screen))
                MuseDivider(
                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
                    thickness = 0.5.dp,
                )
            }
        }

        // v2.0.1: 任务谱系 — 先于按工具的聚合视图
        if (runs.isNotEmpty()) {
            item(key = "tool_runs_title") {
                Text(
                    text = stringResource(R.string.chat_tool_runs_title),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                Spacer(Modifier.height(MusePaddings.contentGap))
            }
            itemsIndexed(
                items = runs,
                key = { idx, run -> "tool_run_${run.firstOrNull()?.turnId?.takeIf { it.isNotEmpty() } ?: idx}" },
                contentType = { _, _ -> "tool_run_trace" },
            ) { idx, run ->
                ToolRunTraceItem(index = idx + 1, records = run)
                Spacer(Modifier.height(MusePaddings.labelVerticalGap))
            }
        }

        if (summaries.isNotEmpty()) {
            item(key = "tool_history_title", contentType = "section_title") {
                Text(
                    text = stringResource(R.string.chat_tool_calls_title),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                Spacer(Modifier.height(MusePaddings.contentGap))
            }
            items(
                items = summaries,
                key = { summary -> "tool_summary_${summary.toolName}" },
                contentType = { "tool_summary" },
            ) { summary ->
                ToolTraceSummaryItem(summary)
                if (summary != summaries.last()) {
                    MuseDivider(
                        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
                        thickness = 0.5.dp,
                    )
                }
            }
        }

        if (!hasPlan && records.isEmpty()) {
            item(key = "tool_history_empty") {
                // Phase 2: 空态统一走 MuseEmptyState(图标 + 文案),替代原裸 Text
                MuseEmptyState(
                    title = stringResource(R.string.chat_tool_calls_empty),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}

/**
 * v2.0.1: 任务谱系分组 — 按 turnId 聚合同一轮的工具调用（turnId 缺失时退化为 10 分钟时间窗）。
 */
private fun groupToolRecordsIntoRuns(records: List<ToolCallRecord>): List<List<ToolCallRecord>> {
    if (records.isEmpty()) return emptyList()
    val sorted = records.sortedBy { it.startedAt ?: it.timestamp }
    val runs = ArrayList<MutableList<ToolCallRecord>>()
    for (record in sorted) {
        val lastRun = runs.lastOrNull()
        val lastRecord = lastRun?.lastOrNull()
        val recordStart = record.startedAt ?: record.timestamp
        val lastEnd = lastRecord?.let { it.finishedAt ?: it.timestamp } ?: 0L
        val sameTurn = lastRecord != null && record.turnId.isNotEmpty() &&
            record.turnId == lastRecord.turnId
        val closeInTime = lastRecord != null && record.turnId.isEmpty() &&
            lastRecord.turnId.isEmpty() && recordStart - lastEnd <= 10 * 60 * 1000L
        if (lastRun != null && (sameTurn || closeInTime)) {
            lastRun.add(record)
        } else {
            runs.add(mutableListOf(record))
        }
    }
    return runs
}

/**
 * v2.0.1: 任务谱系条目 — 一轮任务的步骤链（折叠预览 + 展开逐条详情）。
 */
@Composable
private fun ToolRunTraceItem(index: Int, records: List<ToolCallRecord>) {
    var expanded by rememberSaveable(index, records.size) { mutableStateOf(records.size <= 3) }
    val successCount = records.count { it.isSuccess }
    val failedCount = records.size - successCount
    val firstMs = records.firstOrNull()?.let { it.startedAt ?: it.timestamp }
    val timeText = firstMs?.let {
        java.text.SimpleDateFormat(MuseDateFormats.TIME_SHORT, java.util.Locale.getDefault()).format(java.util.Date(it))
    }
    val accent = if (failedCount > 0) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary

    Surface(
        shape = MuseShapes.medium,
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp)) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { expanded = !expanded },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    imageVector = if (failedCount > 0) MuseIcons.alertCircle else MuseIcons.circleCheck,
                    contentDescription = null,
                    tint = accent,
                    modifier = Modifier.size(MusePaddings.screen),
                )
                Spacer(Modifier.width(MusePaddings.contentGap))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.chat_tool_run_item_title, index),
                        style = MaterialTheme.typography.bodyLarge,
                        fontWeight = FontWeight.Medium,
                    )
                    Text(
                        text = buildString {
                            if (timeText != null) append("$timeText · ")
                            append(stringResource(R.string.chat_tool_run_steps, records.size))
                            if (failedCount > 0) {
                                append(" · ")
                                append(stringResource(R.string.task_card_summary_failed, failedCount))
                            }
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = if (failedCount > 0) {
                            MaterialTheme.colorScheme.error
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Icon(
                    imageVector = if (expanded) MuseIcons.chevronUp else MuseIcons.chevronDown,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(MusePaddings.screen),
                )
            }
            if (expanded) {
                Column(modifier = Modifier.padding(start = MusePaddings.screen, top = MusePaddings.tightGap)) {
                    records.forEachIndexed { i, record ->
                        ToolCallRecordItem(i + 1, record)
                        if (i < records.lastIndex) {
                            MuseDivider(
                                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
                                thickness = 0.5.dp,
                            )
                        }
                    }
                }
            }
        }
    }
}

/**
 * 按工具名展示任务级摘要；展开后仍渲染该组的全部原始记录。
 */
@Composable
private fun ToolTraceSummaryItem(summary: ToolTraceSummary) {
    var expanded by rememberSaveable(
        summary.toolName,
        summary.totalCount,
        summary.failureCount,
        summary.runningCount,
    ) { mutableStateOf(summary.shouldExpandByDefault) }
    val isRunning = summary.runningCount > 0
    val hasFailure = summary.failureCount > 0
    val accent = when {
        isRunning -> MaterialTheme.colorScheme.primary
        hasFailure -> MaterialTheme.colorScheme.error
        else -> MaterialTheme.colorScheme.primary
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = MusePaddings.contentGap),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable { expanded = !expanded },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (isRunning) {
                MuseSpinner(
                    size = MusePaddings.screen,
                    color = accent,
                )
            } else {
                Icon(
                    imageVector = if (hasFailure) MuseIcons.alertCircle else MuseIcons.circleCheck,
                    contentDescription = null,
                    tint = accent,
                    modifier = Modifier.size(MusePaddings.screen),
                )
            }
            Spacer(Modifier.width(MusePaddings.contentGap))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = io.zer0.muse.ui.chat.ToolCallVisuals.labelFor(summary.toolName, LocalContext.current.resources),
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = if (summary.runningCount > 0) {
                        stringResource(
                            R.string.chat_tool_stats_running,
                            summary.successCount,
                            summary.failureCount,
                            summary.totalCount,
                            summary.runningCount,
                        )
                    } else {
                        stringResource(
                            R.string.chat_tool_stats,
                            summary.successCount,
                            summary.failureCount,
                            summary.totalCount,
                        )
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = if (hasFailure) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                val latestSummaryText = toolTraceRecordSummary(summary.latestRecord, LocalContext.current.resources)
                Text(
                    text = if (latestSummaryText.isEmpty()) {
                        stringResource(R.string.chat_tool_latest_empty)
                    } else {
                        stringResource(R.string.chat_tool_latest, latestSummaryText)
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Icon(
                imageVector = if (expanded) MuseIcons.chevronUp else MuseIcons.chevronDown,
                contentDescription = if (expanded) {
                    stringResource(R.string.action_collapse)
                } else {
                    stringResource(R.string.common_expand)
                },
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(MusePaddings.screen),
            )
        }
        if (expanded) {
            val visibleRecords = summary.records.takeLast(MAX_VISIBLE_TOOL_TRACE_RECORDS)
            Column(modifier = Modifier.padding(start = MusePaddings.screen)) {
                if (visibleRecords.size < summary.records.size) {
                    Text(
                        text = stringResource(
                            R.string.chat_tool_hidden_records,
                            summary.records.size - visibleRecords.size,
                        ),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(vertical = MusePaddings.tightGap),
                    )
                }
                visibleRecords.forEachIndexed { index, record ->
                    ToolCallRecordItem(
                        summary.records.size - visibleRecords.size + index + 1,
                        record,
                    )
                    if (index < visibleRecords.lastIndex) {
                        MuseDivider(
                            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
                            thickness = 0.5.dp,
                        )
                    }
                }
            }
        }
    }
}

/**
 * v1.94: 单条工具调用记录展示。
 */
@Composable
private fun ToolCallRecordItem(index: Int, record: ToolCallRecord) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = MusePaddings.contentGap),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = "#$index ${record.toolName}",
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.Medium,
            )
            Spacer(Modifier.width(MusePaddings.contentGap))
            Icon(
                imageVector = if (record.isSuccess) MuseIcons.circleCheck else MuseIcons.alertCircle,
                contentDescription = null,
                tint = if (record.isSuccess) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
                modifier = Modifier.size(MusePaddings.screen),
            )
            // Terminal state and duration come from the record's execution identity fields.
            record.finishedAt?.let { finished ->
                val started = record.startedAt
                if (started != null && finished >= started) {
                    Spacer(Modifier.width(MusePaddings.contentGap))
                    Text(
                        text = formatToolDuration(finished - started),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.outline,
                    )
                }
            }
            if (!record.status.isBlank() && record.status != "SUCCESS") {
                Spacer(Modifier.width(MusePaddings.contentGap))
                Text(
                    text = record.status,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }
        if (record.arguments.isNotBlank()) {
            Text(
                text = stringResource(R.string.chat_tool_call_arguments, record.arguments.take(200)),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (record.result.isNotBlank()) {
            Text(
                text = stringResource(R.string.chat_tool_call_result, record.result.take(300)),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/**
 * 通过 ACTION_SEND 分享纯文本(Markdown / JSON / 纯文本导出复用)。
 *
 * @param context Android Context
 * @param mime MIME 类型(如 "text/markdown")
 * @param content 要分享的文本内容
 */
private fun shareText(context: android.content.Context, mime: String, content: String) {
    val fileExt = when {
        mime.contains("json", ignoreCase = true) -> "json"
        mime.contains("markdown", ignoreCase = true) -> "md"
        else -> "txt"
    }
    io.zer0.muse.util.ShareIntentHelper.shareTextOrFileSafely(
        context = context,
        mime = mime,
        content = content,
        subject = context.getString(R.string.chat_share_subject),
        chooserTitle = context.getString(R.string.chat_share_chooser_title),
        filePrefix = "muse-chat",
        fileExtension = fileExt,
    )
}

/**
 * 把导出内容写入 cacheDir/export/ 下的文件(用于 HTML 导出)。
 *
 * cacheDir 已在 file_paths.xml 中通过 cache-path 暴露给 FileProvider,可直接分享。
 *
 * @param context Android Context
 * @param prefix 文件名前缀(如 "muse-export")
 * @param extension 文件扩展名(如 "html")
 * @param bytes 文件内容字节数组
 * @return 已写入的文件
 */
private fun writeExportFile(context: android.content.Context, prefix: String, extension: String, bytes: ByteArray): java.io.File {
    val exportDir = java.io.File(context.cacheDir, "export").apply { mkdirs() }
    val timestamp = java.text.SimpleDateFormat(
        io.zer0.muse.ui.theme.MuseDateFormats.FILE_TIMESTAMP,
        java.util.Locale.US,
    ).format(java.util.Date())
    val file = java.io.File(exportDir, "$prefix-$timestamp.$extension")
    file.outputStream().use { it.write(bytes) }
    return file
}

/**
 * 通过 ACTION_SEND + FileProvider 分享文件(用于 HTML / PDF 导出)。
 *
 * 文件须位于 file_paths.xml 已声明的路径下(cacheDir / filesDir / external-files 等)。
 *
 * @param context Android Context
 * @param file 要分享的文件
 * @param mime MIME 类型(如 "application/pdf")
 */
private fun shareFile(context: android.content.Context, file: java.io.File, mime: String) {
    runCatching {
        val uri = androidx.core.content.FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            file,
        )
        val shareIntent = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
            type = mime
            putExtra(android.content.Intent.EXTRA_STREAM, uri)
            putExtra(android.content.Intent.EXTRA_SUBJECT, context.getString(R.string.chat_share_subject))
            addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        io.zer0.muse.util.ShareIntentHelper.startChooserSafely(
            context = context,
            shareIntent = shareIntent,
            chooserTitle = context.getString(R.string.chat_share_chooser_title),
        )
    }.onFailure {
        MuseToast.show(context.getString(R.string.chat_share_failed_no_uri))
    }
}
