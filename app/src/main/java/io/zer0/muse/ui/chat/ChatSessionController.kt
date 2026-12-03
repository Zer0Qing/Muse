package io.zer0.muse.ui.chat

import io.zer0.ai.core.MessageRole
import io.zer0.common.Logger
import io.zer0.common.resultOf
import io.zer0.muse.R
import io.zer0.muse.chat.PendingToolCallStore
import io.zer0.muse.data.session.SessionRepository
import io.zer0.muse.tools.BrowserManagerRegistry
import io.zer0.muse.tools.WeakToolUseDetector
import io.zer0.muse.ui.common.feedback.MuseToast
import io.zer0.muse.ui.memory.SessionMemoryCache
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import org.koin.core.context.GlobalContext
import kotlin.uuid.Uuid

/**
 * v1.x: 从 ChatViewModel 抽离的会话 CRUD Controller。
 *
 * 职责(会话列表副作用 + 会话生命周期维护,不含消息加载/生成):
 *  - renameSession / setSessionArchived / deleteSession / setSessionIgnoreMemory / forkSessionFromMessage
 *  - 会话删除/归档时:清理浏览器实例、内存消息缓存,并在删除/归档当前会话时切换到剩余首个会话
 *  - 记忆开关变更后经 [SessionFlowBridge.refreshContext] 刷新上下文
 *
 * 跨职责调用(消息加载、上下文刷新、断开流式、分叉失败上报)经 [SessionFlowBridge] 注入,
 * 不反向依赖 ChatViewModel。共享 state 走 [ChatStateAccessor],不复制 StateFlow。
 */
@Suppress("LongParameterList", "TooManyFunctions", "LargeClass")
internal class ChatSessionController(
    private val accessor: ChatStateAccessor,
    private val sessionRepository: SessionRepository,
    private val sessionMemoryCache: SessionMemoryCache,
    private val browserManagerRegistry: BrowserManagerRegistry?,
    private val bridge: SessionFlowBridge,
    private val sessionDeps: SessionDeps,
    /** 切换序号守卫。与调用方共用同一个实例，才能把“同一界面上的连续切换”排成一个序。 */
    private val switchGuard: SessionSwitchGuard = SessionSwitchGuard(),
) {
    private var pendingAgentEntryToken: Int? = null

    private fun transferSessionReference(previous: String?, next: String?) {
        if (previous == next) return
        previous?.let(sessionDeps.sessionManager::release)
        next?.let(sessionDeps.sessionManager::acquire)
    }

    fun renameSession(sessionId: String, title: String) {
        accessor.coroutineScope.launch {
            sessionRepository.renameSession(sessionId, title)
        }
    }

    /** v0.45: 切换会话归档状态。归档当前会话时切换到剩余首个会话;无剩余会话时清空状态,不创建新会话。 */
    fun setSessionArchived(sessionId: String, archived: Boolean) {
        accessor.coroutineScope.launch {
            if (archived) {
                // P0-5: 归档即停 — 停止该会话在途生成 + 写抑制,防止流式回调写入已归档
                // 会话并在恢复后"复活"(与 B-1 删除单条消息同机制)
                bridge.stopGenerationForSession(sessionId)
                bridge.suppressSessionWrites(sessionId)
            }
            sessionRepository.setArchived(sessionId, archived)
            if (accessor.snapshot.currentSessionId == sessionId && archived) {
                val remaining = sessionRepository.observeSessions().first()
                val target = remaining.firstOrNull()
                if (target != null) {
                    switchSession(target.id)
                } else {
                    accessor.updateMessages { emptyList() }
                    accessor.update { it.copy(currentSessionId = null) }
                }
            }
        }
    }

    fun deleteSession(sessionId: String) {
        accessor.coroutineScope.launch {
            // P0-5: 删除即停 — 先停止该会话在途生成 + 写抑制,再软删,防止流式回调
            // 继续向已软删会话 upsert("复活" + 恢复后残留生成)
            bridge.stopGenerationForSession(sessionId)
            bridge.suppressSessionWrites(sessionId)
            sessionRepository.softDeleteSession(sessionId)
            // v1.x: 会话删除时释放该会话的浏览器实例
            browserManagerRegistry?.let { registry ->
                resultOf { registry.closeSession(sessionId) }
                    .onError { msg, _ -> Logger.w("ChatVM", "closeSession browser 失败: $msg") }
            }
            // v1.93+: 从内存 LRU 缓存移除,避免持有已删除会话的消息副本(防止内存泄漏与脏读)
            sessionMemoryCache.remove(sessionId)
            // 其余会话级残留（附件索引、待办的内存与库、工具可见集与装载记录、对话树快照）
            // 统一走 SessionArtifactCleanup：**清单只有一处定义**，
            // 这样"清除全部聊天"和单条删除不会再各自维护一份、然后其中一份漏项。
            SessionArtifactCleanup.purge(
                sessionIds = listOf(sessionId),
                snapshotStore = sessionDeps.treeSnapshotStore,
                reason = "删除会话",
            )
            if (accessor.snapshot.currentSessionId == sessionId) {
                val remaining = sessionRepository.observeSessions().first()
                val target = remaining.firstOrNull()
                if (target != null) {
                    switchSession(target.id)
                } else {
                    accessor.updateMessages { emptyList() }
                    accessor.update { it.copy(currentSessionId = null) }
                }
            }
        }
    }

    fun setSessionIgnoreMemory(ignore: Boolean) {
        val st = accessor.snapshot
        val sessionId = (if (st.isAgentMode) st.agentSessionId else st.currentSessionId) ?: return
        accessor.coroutineScope.launch {
            sessionRepository.setSessionIgnoreMemory(sessionId, ignore)
            // 更新本地会话状态(驱动 EmptyChatGuide 开关 + system prompt 缓存键)
            accessor.update { state ->
                state.copy(
                    sessions =
                    state.sessions.map {
                        if (it.id == sessionId) it.copy(ignoreMemory = ignore) else it
                    },
                )
            }
            // 记忆开关影响静态快照,刷新上下文
            bridge.refreshContext()
        }
    }

    /**
     * v1.58: 从指定消息处分叉对话 — 在 repository 创建分叉会话,成功后切换到新会话。
     */
    @Suppress("TooGenericExceptionCaught")
    fun forkSessionFromMessage(messageId: Uuid) {
        val snapshot = accessor.snapshot
        val sourceSessionId =
            (if (snapshot.isAgentMode) snapshot.agentSessionId else snapshot.currentSessionId) ?: return
        if (accessor.snapshot.isStreaming) bridge.detachStreaming()
        accessor.coroutineScope.launch {
            try {
                val newId = sessionRepository.forkSession(sourceSessionId, messageId.toString())
                if (newId != null) {
                    switchSession(newId)
                    // U-23: fork 成功后给出明确反馈,避免静默切换让用户困惑
                    MuseToast.show(sessionDeps.appContext.getString(R.string.chat_fork_success))
                }
            } catch (e: Exception) {
                Logger.w("ChatViewModel", "forkSession failed: ${e.message}")
                bridge.onForkError(e)
            }
        }
    }

    /** 新建会话:释放旧会话 → 按默认助手创建 → 重置 UI 状态 → 刷新上下文。
     *  v2.x: [assistantIdOverride] 非空时以指定助手创建(伙伴横排快捷开聊用)。 */
    @Suppress("CyclomaticComplexMethod")
    fun createNewSession(
        onReady: (() -> Unit)? = null,
        assistantIdOverride: String? = null,
        folderId: String? = null,
        initialDraft: ChatInputDraft? = null,
        initialImages: List<String> = emptyList(),
        pendingDraftWrite: kotlinx.coroutines.Job? = null,
    ) {
        val switchToken = switchGuard.begin()
        if (accessor.snapshot.isStreaming) bridge.detachStreaming()
        // Phase 8.7: 切换会话时停止 TTS(避免跨会话继续朗读)
        sessionDeps.onStopTts()
        // v1.91: 释放流式 ASR(避免跨会话继续占用麦克风)
        sessionDeps.onDisposeAsr()
        // 通知 ticker: 旧 session 结束
        sessionDeps.onNotifySessionEnd()
        // v1.x: 清理旧会话的"本会话允许"临时缓存
        sessionDeps.currentSessionIdForApproval()?.let { sessionDeps.sessionPermissionStore.clearSession(it) }
        val currentSession = accessor.snapshot.currentSessionId
        accessor.coroutineScope.launch {
            pendingDraftWrite?.join()
            if (switchGuard.isStale(switchToken)) return@launch
            // v1.0.63: 新任务使用设置里的默认助手
            // v2.x: assistantIdOverride 非空时以指定助手创建(伙伴横排快捷入口)
            val currentAssistantId =
                assistantIdOverride
                    ?: sessionDeps.settings.defaultAssistantIdFlow.first().ifBlank { "default" }
            // 2026-11-20(P2-3):先进已有空会话,没有再新建。
            // 真机反馈「每次进对话页首页就多一条新会话」—— 新建即落库,而空会话用户往往
            // 一句话都没发。只有在「新建到指定文件夹」时才强制新建(那是明确的一次创建意图)。
            val reusableId =
                if (folderId == null && initialDraft == null) sessionRepository.findReusableEmptySession(currentAssistantId) else null
            val id = reusableId ?: sessionRepository.createSession(assistantId = currentAssistantId)
            if (initialDraft != null) sessionRepository.saveInputDraft(id, initialDraft.encode())
            // 文件夹详情页「新建到此文件夹」：新会话直接落进指定文件夹（null 时维持原行为）。
            if (folderId != null) sessionRepository.setSessionFolder(id, folderId)
            // v1.x: 新会话权限模式跟随全局默认
            val permissionMode =
                sessionDeps.sessionPermissionStore.getMode(
                    id,
                    sessionDeps.settings.defaultSessionPermissionModeFlow.first(),
                )
            val assistant =
                sessionDeps.assistantRepository.getById(currentAssistantId)
                    ?: sessionDeps.assistantRepository.getById("default")
            if (switchGuard.isStale(switchToken)) {
                Logger.i("ChatVM", "createNewSession 结果过期,丢弃: $id")
                return@launch
            }
            transferSessionReference(currentSession, id)
            sessionDeps.stateStore.messages.value = emptyList()
            accessor.update {
                it.copy(
                    currentSessionId = id,
                    isAgentMode = if (initialDraft != null) false else it.isAgentMode,
                    activeProviderId = sessionDeps.globalActiveProviderId(),
                    selectedModelId = sessionDeps.globalSelectedModelId(),
                    input = initialDraft?.text.orEmpty(),
                    hasDraft = initialDraft?.hasContent == true,
                    pendingImages = if (initialDraft != null) initialImages else it.pendingImages,
                    pendingDocuments = initialDraft?.documents ?: it.pendingDocuments.filterNot(PendingDocument::persistWithDraft),
                    replyingTo = if (initialDraft != null) null else it.replyingTo,
                    replyQuoteOverride = if (initialDraft != null) null else it.replyQuoteOverride,
                    errors = emptyList(),
                    isDrawerOpen = false,
                    currentAssistant = assistant,
                    deepThinkingEnabled = it.chatPreferences.defaultDeepThinking,
                    taskCards = emptyMap(),
                    toolCallHistory = emptyList(),
                    agentPlans = emptyMap(),
                    inputHistory = emptyList(),
                    inputHistoryIndex = null,
                    visionAssistedMessageIds = emptySet(),
                    visionProgress = null,
                    sessionPermissionMode = permissionMode,
                )
            }
            onReady?.invoke()
            // v0.45: 刷新上下文 token 占用(新会话 messages 为空,只加载 contextWindow)
            bridge.refreshContext()
            if (switchGuard.isStale(switchToken)) return@launch
            // R-UI-02: 新建会话后同步持久化查看焦点。
            resultOf { sessionDeps.settings.saveViewedSessionId(id) }
                .onError { msg, _ -> Logger.w("ChatVM", "saveViewedSessionId 失败: $msg") }
        }
    }

    /** 重启上下文:释放旧会话 → 新建任务/Agent 会话 → 重置 UI 状态。 */
    fun restartContext() {
        val switchToken = switchGuard.begin()
        if (accessor.snapshot.isStreaming) bridge.detachStreaming()
        sessionDeps.onStopTts()
        sessionDeps.onNotifySessionEnd()
        // v1.x: 清理旧会话的"本会话允许"临时缓存
        sessionDeps.currentSessionIdForApproval()?.let { sessionDeps.sessionPermissionStore.clearSession(it) }
        val currentSession = sessionDeps.currentSessionIdForApproval()
        accessor.coroutineScope.launch {
            val currentAssistantId = accessor.snapshot.currentAssistant?.id ?: "default"
            // v1.28: Agent 模式下创建 Agent 会话,不污染任务列表
            val id =
                if (accessor.snapshot.isAgentMode) {
                    sessionRepository.createAgentSession(assistantId = currentAssistantId)
                } else {
                    sessionRepository.createSession(assistantId = currentAssistantId)
                }
            val assistant =
                sessionDeps.assistantRepository.getById(currentAssistantId)
                    ?: sessionDeps.assistantRepository.getById("default")
            if (switchGuard.isStale(switchToken)) {
                Logger.i("ChatVM", "restartContext 结果过期,丢弃: $id")
                return@launch
            }
            transferSessionReference(currentSession, id)
            accessor.update {
                if (it.isAgentMode) {
                    sessionDeps.stateStore.messages.value = emptyList()
                    it.copy(
                        agentSessionId = id,
                        input = "",
                        errors = emptyList(),
                        isDrawerOpen = false,
                        currentAssistant = assistant,
                        taskCards = emptyMap(),
                        toolCallHistory = emptyList(),
                        agentPlans = emptyMap(),
                        visionAssistedMessageIds = emptySet(),
                        visionProgress = null,
                    )
                } else {
                    sessionDeps.stateStore.messages.value = emptyList()
                    it.copy(
                        currentSessionId = id,
                        input = "",
                        errors = emptyList(),
                        isDrawerOpen = false,
                        currentAssistant = assistant,
                        taskCards = emptyMap(),
                        toolCallHistory = emptyList(),
                        agentPlans = emptyMap(),
                        visionAssistedMessageIds = emptySet(),
                        visionProgress = null,
                    )
                }
            }
            bridge.refreshContext()
            if (switchGuard.isStale(switchToken)) return@launch
            accessor.update {
                it.copy(toast = sessionDeps.appContext.getString(R.string.err_chat_context_restarted_toast))
            }
            // R-UI-02: 任务模式下重启上下文后同步持久化查看焦点。
            if (!accessor.snapshot.isAgentMode) {
                resultOf { sessionDeps.settings.saveViewedSessionId(id) }
                    .onError { msg, _ -> Logger.w("ChatVM", "saveViewedSessionId 失败: $msg") }
            }
        }
    }

    /** v1.97 gap8: 将文本发送到新会话(原子创建新会话 + 填充输入 + 触发发送)。 */
    fun sendToNewChat(text: String, onReady: (() -> Unit)? = null) {
        val switchToken = switchGuard.begin()
        if (accessor.snapshot.isStreaming) bridge.detachStreaming()
        sessionDeps.onStopTts()
        sessionDeps.onDisposeAsr()
        sessionDeps.onNotifySessionEnd()
        // v1.x: 清理旧会话的"本会话允许"临时缓存
        sessionDeps.currentSessionIdForApproval()?.let { sessionDeps.sessionPermissionStore.clearSession(it) }
        val currentSession = accessor.snapshot.currentSessionId
        val currentDraft = accessor.snapshot.let { ChatInputDraft.capture(it.input, it.pendingDocuments) }
        accessor.coroutineScope.launch {
            if (currentSession != null && currentDraft.hasContent) {
                // 草稿按会话落库（旧实现写 DataStore 且从不读取，等于只存不恢复）
                resultOf { sessionRepository.saveInputDraft(currentSession, currentDraft.encode()) }
                    .onError { msg, _ ->
                        Logger.w("ChatVM", "saveInputDraft failed: $msg")
                        MuseToast.show(sessionDeps.appContext.getString(R.string.chat_draft_save_failed))
                    }
            }
            // v1.0.63: 新任务使用设置里的默认助手
            val currentAssistantId = sessionDeps.settings.defaultAssistantIdFlow.first().ifBlank { "default" }
            val id = sessionRepository.createSession(assistantId = currentAssistantId)
            val permissionMode =
                sessionDeps.sessionPermissionStore.getMode(
                    id,
                    sessionDeps.settings.defaultSessionPermissionModeFlow.first(),
                )
            val assistant =
                sessionDeps.assistantRepository.getById(currentAssistantId)
                    ?: sessionDeps.assistantRepository.getById("default")
            if (switchGuard.isStale(switchToken)) {
                Logger.i("ChatVM", "sendToNewChat 结果过期,丢弃: $id")
                return@launch
            }
            transferSessionReference(currentSession, id)
            sessionDeps.stateStore.messages.value = emptyList()
            accessor.update {
                it.copy(
                    currentSessionId = id,
                    activeProviderId = sessionDeps.globalActiveProviderId(),
                    selectedModelId = sessionDeps.globalSelectedModelId(),
                    input = text,
                    hasDraft = false,
                    pendingDocuments = it.pendingDocuments.filterNot(PendingDocument::persistWithDraft),
                    errors = emptyList(),
                    isDrawerOpen = false,
                    currentAssistant = assistant,
                    deepThinkingEnabled = it.chatPreferences.defaultDeepThinking,
                    taskCards = emptyMap(),
                    toolCallHistory = emptyList(),
                    agentPlans = emptyMap(),
                    visionAssistedMessageIds = emptySet(),
                    visionProgress = null,
                    sessionPermissionMode = permissionMode,
                )
            }
            bridge.refreshContext()
            if (switchGuard.isStale(switchToken)) return@launch
            onReady?.invoke()
            if (switchGuard.isStale(switchToken)) return@launch
            sessionDeps.onSend()
            // R-UI-02: 新建会话并发送时同步持久化查看焦点。
            resultOf { sessionDeps.settings.saveViewedSessionId(id) }
                .onError { msg, _ -> Logger.w("ChatVM", "saveViewedSessionId 失败: $msg") }
        }
    }

    /** v1.28: 设置 Agent Tab 模式(恢复/创建独立 Agent 会话;退出时恢复任务会话)。 */
    @Suppress("LongMethod", "CyclomaticComplexMethod")
    fun setAgentMode(enabled: Boolean, requestedSessionId: String? = null) {
        // 首页会重复发出当前模式。切换尚未完成时，比较正在加载的目标模式。
        val enteringAgent = pendingAgentEntryToken?.let { !switchGuard.isStale(it) } == true
        if (requestedSessionId.isNullOrBlank() && enabled == (enteringAgent || accessor.snapshot.isAgentMode)) {
            return
        }
        // v2.x: 切换序号 — 过期(被更新的切换取代)的异步加载结果在提交前丢弃,防止串会话
        val switchToken = switchGuard.begin()
        if (!enabled && !accessor.snapshot.isAgentMode) {
            pendingAgentEntryToken = null
            accessor.update { it.copy(isSwitchingSession = false) }
            return
        }
        if (accessor.snapshot.isStreaming) bridge.detachStreaming()
        sessionDeps.onStopTts()
        sessionDeps.onDisposeAsr()
        sessionDeps.onNotifySessionEnd()
        val prevSessionId = sessionDeps.currentSessionIdForApproval()
        if (enabled) {
            pendingAgentEntryToken = switchToken
            accessor.update { it.copy(isSwitchingSession = true) }
            accessor.coroutineScope.launch {
                try {
                    if (switchGuard.isStale(switchToken)) return@launch
                    val preferredAgentId =
                        sessionDeps.settings.proactiveMessageConfigFlow.first()
                            .agentId.ifBlank { "default" }
                    val requestedAgentSession =
                        requestedSessionId
                            ?.takeIf { it.isNotBlank() }
                            ?.let { sessionRepository.getSessionById(it) }
                            ?.takeIf { it.isAgentSession && it.deletedAt == null }
                    val agentSession =
                        requestedAgentSession
                            ?: sessionRepository.getRecentAgentByAssistant(preferredAgentId, 1).firstOrNull()
                            ?: run {
                                // v2.x（用户反馈）: 不再回退到"任意助手的最新会话"（getLatestAgentSession）。
                                // 切助手后若目标助手无历史会话，旧逻辑会拿到 default（或别的助手）的旧房间，
                                // 表现为"Agent 设置里切了助手但不生效"。现在直接按目标助手新建会话。
                                val newId = sessionRepository.createAgentSession(preferredAgentId)
                                Logger.i(
                                    "ChatVM",
                                    "setAgentMode: 目标助手无历史房间，新建 agent 会话(assistant=$preferredAgentId)",
                                )
                                sessionRepository.getSessionById(newId)
                            }
                    val sessionId =
                        agentSession?.id
                            ?: sessionRepository.createAgentSession(preferredAgentId)
                    val permissionMode =
                        sessionDeps.sessionPermissionStore.getMode(
                            sessionId,
                            sessionDeps.settings.defaultSessionPermissionModeFlow.first(),
                        )
                    val (messages, hasMore) = sessionDeps.messageController.loadMessagesPaged(sessionId)
                    val assistantId = sessionRepository.getAssistantId(sessionId)
                    val assistant =
                        sessionDeps.assistantRepository.getById(assistantId)
                            ?: sessionDeps.assistantRepository.getById("default")
                    val agentBackgroundStreaming = sessionDeps.chatGenerationManager.isStreaming(sessionId)
                    // 后台仍在流式时不要收尾活跃计划
                    val restoredAgentPlans =
                        sessionDeps.messageController.restoreAgentPlansForSession(
                            sessionId,
                            messages,
                            settleUnfinished = !agentBackgroundStreaming,
                        )
                    if (switchGuard.isStale(switchToken)) return@launch
                    transferSessionReference(prevSessionId, sessionId)
                    sessionDeps.stateStore.messages.value = messages
                    accessor.update {
                        it.copy(
                            isAgentMode = true,
                            pendingDocuments = it.pendingDocuments.filterNot(PendingDocument::persistWithDraft),
                            agentSessionId = sessionId,
                            isSwitchingSession = false,
                            isStreaming = agentBackgroundStreaming,
                            isWaitingFirstToken =
                            agentBackgroundStreaming && messages
                                .lastOrNull { msg -> msg.role == MessageRole.ASSISTANT }
                                ?.let { msg -> msg.content.isBlank() && msg.toolCalls.isNullOrEmpty() }
                                == true,
                            currentAssistant = assistant,
                            errors = emptyList(),
                            hasMoreHistory = hasMore,
                            isLoadingMore = false,
                            lastHistoryLoadCount = 0,
                            replyingTo = null,
                            replyQuoteOverride = null,
                            taskCards = emptyMap(),
                            toolCallHistory = emptyList(),
                            agentPlans = restoredAgentPlans,
                            visionAssistedMessageIds = emptySet(),
                            visionProgress = null,
                            sessionPermissionMode = permissionMode,
                            // v2.2.1: Agent 页面恢复离开前的位置;新会话(缓存不属于该会话)才回落到列表底部
                            agentListFirstVisibleItemIndex =
                            if (it.agentScrollOwnerSessionId == sessionId &&
                                it.agentListFirstVisibleItemIndex >= 0
                            ) {
                                it.agentListFirstVisibleItemIndex
                            } else {
                                messages.lastIndex.coerceAtLeast(0)
                            },
                            agentListFirstVisibleItemScrollOffset =
                            if (it.agentScrollOwnerSessionId == sessionId) {
                                it.agentListFirstVisibleItemScrollOffset
                            } else {
                                0
                            },
                            agentScrollOwnerSessionId = sessionId,
                            isSessionLocked = true,
                        )
                    }
                    val model = resultOf { sessionDeps.settings.getSelectedModel() }.getOrNull()
                    // v2.6.7 fix (AUDIT F7): Agent Tab 也要预热待办 ——
                    // 旧实现只在 switchSession 做，Agent 会话重启后待办条恒空。
                    accessor.coroutineScope.launch {
                        runCatching {
                            val repo =
                                org.koin.core.context.GlobalContext.get()
                                    .get<io.zer0.muse.data.todo.SessionTodoRepository>()
                            val todoList = repo.load(sessionId)
                            if (!switchGuard.isStale(switchToken)) {
                                io.zer0.muse.tools.TodoTool.syncFromDatabase(sessionId, todoList)
                            }
                        }.onFailure { Logger.w("ChatVM", "预热 Agent 待办失败: ${it.message}") }
                    }
                    val weakHint = WeakToolUseDetector.getWeakToolHint(model)
                    if (switchGuard.isStale(switchToken)) return@launch
                    accessor.update {
                        it.copy(isWeakToolModel = weakHint != null, weakToolHint = weakHint)
                    }
                    bridge.refreshContext()
                } catch (e: kotlin.coroutines.cancellation.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (switchGuard.isStale(switchToken)) {
                        Logger.i("ChatVM", "setAgentMode(true) 过期失败分支,忽略")
                        return@launch
                    }
                    // v2.0 修复: 切换失败时不能静默死掉(否则 Agent Tab 永远转圈)。
                    // 回落安全态: 尽力创建兑底会话,保证界面可用且可切回。
                    Logger.e("ChatVM", "setAgentMode 失败,回落安全状态", e)
                    val fallbackId = resultOf { sessionRepository.createAgentSession("default") }.getOrNull()
                    val fallbackAssistant =
                        runCatching {
                            sessionDeps.assistantRepository.getById("default")
                        }.getOrNull()
                    if (switchGuard.isStale(switchToken)) return@launch
                    transferSessionReference(sessionDeps.currentSessionIdForApproval(), fallbackId)
                    accessor.update {
                        it.copy(
                            isAgentMode = true,
                            pendingDocuments = it.pendingDocuments.filterNot(PendingDocument::persistWithDraft),
                            agentSessionId = fallbackId,
                            isSwitchingSession = false,
                            isSessionLocked = true,
                            currentAssistant = fallbackAssistant,
                        )
                    }
                } finally {
                    if (pendingAgentEntryToken == switchToken) {
                        pendingAgentEntryToken = null
                        accessor.update { it.copy(isSwitchingSession = false) }
                    }
                }
            }
        } else {
            pendingAgentEntryToken = null
            val taskSessionId = accessor.snapshot.currentSessionId
            transferSessionReference(prevSessionId, taskSessionId)
            accessor.update {
                it.copy(
                    isAgentMode = false,
                    agentSessionId = null,
                    isSwitchingSession = false,
                    taskCards = emptyMap(),
                    toolCallHistory = emptyList(),
                    agentPlans = emptyMap(),
                    visionAssistedMessageIds = emptySet(),
                    visionProgress = null,
                    isSessionLocked = false,
                    isWeakToolModel = false,
                    weakToolHint = null,
                    agentModeHint = null,
                )
            }
            taskSessionId?.let { sid ->
                accessor.coroutineScope.launch {
                    val (messages, hasMore) = sessionDeps.messageController.loadMessagesPaged(sid)
                    val permissionMode =
                        sessionDeps.sessionPermissionStore.getMode(
                            sid,
                            sessionDeps.settings.defaultSessionPermissionModeFlow.first(),
                        )
                    val assistantId = sessionRepository.getAssistantId(sid)
                    val assistant =
                        sessionDeps.assistantRepository.getById(assistantId)
                            ?: sessionDeps.assistantRepository.getById("default")
                    val taskBackgroundStreaming = sessionDeps.chatGenerationManager.isStreaming(sid)
                    val taskDraft = if (taskBackgroundStreaming) ChatInputDraft() else restoreInputDraft(sid, messages)
                    val restoredAgentPlans =
                        sessionDeps.messageController.restoreAgentPlansForSession(
                            sid,
                            messages,
                            settleUnfinished = !taskBackgroundStreaming,
                        )
                    // v2.6.7 修复（用户反馈：杀后台 / 划掉后台后回到列表顶部）:
                    // 优先恢复该会话上次停住的位置；只有从未记录过时才落到最新一条。
                    // 旧实现无条件写 lastIndex，于是:
                    //  - 正常切换会话 → 总跳到最底（不是用户离开的位置）；
                    //  - 进程被杀重建时 messages 还没加载完，lastIndex=-1
                    //    coerce 后成 0 → 回到顶部。两种表现都源于这一行。
                    val restoredScroll =
                        resultOf { sessionDeps.settings.getChatScrollPosition(sid) }.getOrNull()
                    val restoredIndex = restoredScroll?.first
                    val restoredOffset = restoredScroll?.second ?: 0
                    if (switchGuard.isStale(switchToken)) return@launch
                    sessionDeps.stateStore.messages.value = messages
                    accessor.update {
                        it.copy(
                            currentAssistant = assistant,
                            pendingDocuments = it.pendingDocuments.filterNot(PendingDocument::persistWithDraft) + taskDraft.documents,
                            isStreaming = taskBackgroundStreaming,
                            isWaitingFirstToken =
                            taskBackgroundStreaming && messages
                                .lastOrNull { msg -> msg.role == MessageRole.ASSISTANT }
                                ?.let { msg -> msg.content.isBlank() && msg.toolCalls.isNullOrEmpty() }
                                == true,
                            hasMoreHistory = hasMore,
                            isLoadingMore = false,
                            lastHistoryLoadCount = 0,
                            agentPlans = restoredAgentPlans,
                            sessionPermissionMode = permissionMode,
                            isSwitchingSession = false,
                            listFirstVisibleItemIndex =
                            if (restoredIndex != null && restoredIndex in 0..messages.lastIndex) {
                                restoredIndex
                            } else {
                                messages.lastIndex.coerceAtLeast(0)
                            },
                            listFirstVisibleItemScrollOffset = if (restoredIndex != null) restoredOffset else 0,
                        )
                    }
                    bridge.refreshContext()
                    if (switchGuard.isStale(switchToken)) return@launch
                    resultOf { sessionDeps.settings.saveViewedSessionId(sid) }
                        .onError { msg, _ -> Logger.w("ChatVM", "saveViewedSessionId 失败: $msg") }
                }
            }
        }
    }

    /** 切换到指定会话：加载最新请求的消息、权限和待执行操作后提交。 */
    @Suppress("LongMethod", "CyclomaticComplexMethod", "NestedBlockDepth", "ComplexCondition")
    fun switchSession(sessionId: String) {
        // v2.x: 切换序号 — 过期(被更新的切换取代)的异步加载结果在提交前丢弃,防止串会话
        val switchToken = switchGuard.begin()
        if (accessor.snapshot.isStreaming) bridge.detachStreaming()
        sessionDeps.onStopTts()
        sessionDeps.onDisposeAsr()
        sessionDeps.onNotifySessionEnd()
        // v1.201: 切换会话清空委派链路 + 暂停状态
        sessionDeps.onClearDelegation()
        // v1.x: 清理旧会话的"本会话允许"临时缓存
        val approvalSession = sessionDeps.currentSessionIdForApproval()
        approvalSession?.let { sessionDeps.sessionPermissionStore.clearSession(it) }
        val currentSession = accessor.snapshot.currentSessionId
        if (currentSession != null && currentSession != sessionId) {
            // Clearing the approval UI alone would leave the old generation suspended forever.
            sessionDeps.onCancelPendingApprovals(currentSession)
        }
        val currentDraft = accessor.snapshot.let { ChatInputDraft.capture(it.input, it.pendingDocuments) }
        // C3: 记录最近浏览历史
        accessor.coroutineScope.launch { sessionDeps.settings.recordSessionViewed(sessionId) }
        // v2.6.7: 从库里预热该会话的待办快照 —— 此前待办只在内存，切走再回来就空了。
        // 用 switchToken 防串会话：加载回来时若已切到别的会话就丢弃。
        // v2.6.7 fix (AUDIT F7): 改用 syncFromDatabase —— 旧实现只在非空时 prime，
        // 于是「库里已经空了」永远覆盖不掉内存里的旧清单（恢复备份后尤其明显）。
        accessor.coroutineScope.launch {
            runCatching {
                val repo =
                    org.koin.core.context.GlobalContext.get()
                        .get<io.zer0.muse.data.todo.SessionTodoRepository>()
                val list = repo.load(sessionId)
                if (!switchGuard.isStale(switchToken)) {
                    io.zer0.muse.tools.TodoTool.syncFromDatabase(sessionId, list)
                }
            }.onFailure { Logger.w("ChatVM", "预热会话待办失败: ${it.message}") }
        }
        // v1.93+: 切换前把当前会话消息快照存入 LRU 缓存(有变体分支则不缓存)
        if (currentSession != null && sessionDeps.stateStore.messages.value.isNotEmpty() &&
            sessionDeps.stateStore.conversationTree.value.userNodes.none {
                it.variants.size > 1 || it.currentVariant?.assistantNodes?.any { a -> a.variants.size > 1 } == true
            }
        ) {
            sessionMemoryCache.put(currentSession, sessionDeps.stateStore.messages.value)
        }
        accessor.coroutineScope.launch {
            if (currentSession != null && currentDraft.hasContent) {
                resultOf { sessionRepository.saveInputDraft(currentSession, currentDraft.encode()) }
                    .onError { msg, _ ->
                        Logger.w("ChatVM", "saveInputDraft failed: $msg")
                        MuseToast.show(sessionDeps.appContext.getString(R.string.chat_draft_save_failed))
                    }
            }
        }
        accessor.coroutineScope.launch {
            // F-15: DeepLink 目标校验 — 会话不存在时回退会话列表。
            // 库查不到时再看一眼内存里的会话列表：列表里存在就继续切，
            // 否则一次瞬时查询失败会把焦点清成 null（用户看到的是「点进去了又弹回来」）。
            val exists = resultOf { sessionRepository.getSessionById(sessionId) }.getOrNull() != null ||
                accessor.snapshot.sessions.any { it.id == sessionId }
            if (switchGuard.isStale(switchToken)) {
                Logger.i("ChatVM", "switchSession 结果过期,丢弃: $sessionId")
                return@launch
            }
            if (!exists) {
                Logger.w("ChatVM", "switchSession 目标会话不存在,回退会话列表: $sessionId")
                transferSessionReference(currentSession, null)
                accessor.update {
                    it.copy(
                        currentSessionId = null,
                        isStreaming = false,
                        isWaitingFirstToken = false,
                        streamState = it.streamState.copy(phase = ChatStreamPhase.IDLE),
                    )
                }
                sessionDeps.stateStore.messages.value = emptyList()
                return@launch
            }
            // 打开会话即「已读」：把该会话最近一条还在等反应的主动消息记为 OPENED。
            // 通知深链、小手机、主聊天最终都收敛到这一条切换路径，所以只在这里接一次。
            // 失败只记日志：阅读这件事比记账重要，不能让旁路拖住页面加载。
            // 取不到调度器（未启用主动消息 / 单测环境没起 Koin）就直接跳过，
            // 不要靠异常来控制流程 —— 这里一旦抛出去会把后面的焦点恢复吞掉。
            runCatching {
                org.koin.core.context.GlobalContext.get().get<io.zer0.muse.proactive.ProactiveScheduler>()
            }.getOrNull()?.let { proactive ->
                resultOf { proactive.onSessionOpened(sessionId) }
                    .onError { msg, _ -> Logger.w("ChatVM", "标记主动消息已读失败: $msg") }
            }
            val isBackgroundStreaming = sessionDeps.chatGenerationManager.isStreaming(sessionId)
            val cached = if (!isBackgroundStreaming) sessionMemoryCache.get(sessionId) else null
            val memoryCacheHit = cached != null
            val (messages, hasMore) =
                if (cached != null) {
                    cached to (cached.size >= MESSAGE_PAGE_SIZE)
                } else {
                    sessionDeps.messageController.loadMessagesPaged(sessionId)
                }
            val backgroundWaitingForOutput =
                isBackgroundStreaming && (
                    messages.lastOrNull { it.role == MessageRole.ASSISTANT }
                        ?.let { it.content.isBlank() && it.toolCalls.isNullOrEmpty() } == true
                    )
            val permissionMode =
                sessionDeps.sessionPermissionStore.getMode(
                    sessionId,
                    sessionDeps.settings.defaultSessionPermissionModeFlow.first(),
                )
            val assistantId = sessionRepository.getAssistantId(sessionId)
            val assistant =
                sessionDeps.assistantRepository.getById(assistantId)
                    ?: sessionDeps.assistantRepository.getById("default")
            // 后台仍在流式时不要收尾活跃计划
            val restoredAgentPlans =
                sessionDeps.messageController.restoreAgentPlansForSession(
                    sessionId,
                    messages,
                    settleUnfinished = !isBackgroundStreaming,
                )
            // 草稿恢复：切回会话时把上次没发出去的内容还回输入框。
            // 后台仍在生成的会话不恢复（避免和正在流式的内容混淆）。
            val restoredDraft = if (isBackgroundStreaming) ChatInputDraft() else restoreInputDraft(sessionId, messages)
            if (switchGuard.isStale(switchToken)) {
                Logger.i("ChatVM", "switchSession 在加载期间被更新的切换取代,丢弃: $sessionId")
                return@launch
            }
            transferSessionReference(currentSession, sessionId)
            accessor.update {
                sessionDeps.stateStore.messages.value = messages
                it.copy(
                    currentSessionId = sessionId,
                    activeProviderId = sessionDeps.activeProviderForSession(sessionId),
                    selectedModelId = sessionDeps.selectedModelForSession(sessionId),
                    // 草稿恢复：旧实现这里直接写死空串，切回来永远丢草稿。
                    // 改为读取该会话自己保存的未发送内容（由上方 restoreInput 注入）。
                    input = restoredDraft.text,
                    hasDraft = restoredDraft.hasContent,
                    errors = emptyList(),
                    isDrawerOpen = false,
                    currentAssistant = assistant,
                    memoryCacheHit = memoryCacheHit,
                    deepThinkingEnabled = it.chatPreferences.defaultDeepThinking,
                    hasMoreHistory = hasMore,
                    isLoadingMore = false,
                    lastHistoryLoadCount = 0,
                    isStreaming = isBackgroundStreaming,
                    isWaitingFirstToken = backgroundWaitingForOutput,
                    taskCards = emptyMap(),
                    pendingToolApprovals = emptyList(),
                    // F-4: 切换会话清空消息级置顶横幅,避免跨会话残留
                    pinnedMessageContent = null,
                    // 2026-11-20(P2-10):多选状态必须随会话切换清掉。
                    // 真机复现两次:在 A 会话勾选几条消息,切到 B 会话后仍处于多选态,
                    // 底部还挂着 A 会话的「已选 N 条」——操作会误落到 B 的消息上。
                    selectionMode = false,
                    selectedMessageIds = emptySet(),
                    toolCallHistory = emptyList(),
                    agentPlans = restoredAgentPlans,
                    sessionsError = null,
                    visionProgress = null,
                    pendingImages = emptyList(),
                    pendingDocuments = restoredDraft.documents,
                    replyingTo = null,
                    replyQuoteOverride = null,
                    inputHistory = emptyList(),
                    inputHistoryIndex = null,
                    sessionPermissionMode = permissionMode,
                    listFirstVisibleItemIndex = messages.lastIndex.coerceAtLeast(0),
                    listFirstVisibleItemScrollOffset = 0,
                )
            }
            if (isBackgroundStreaming) {
                sessionMemoryCache.remove(sessionId)
            }
            resultOf { sessionDeps.settings.saveViewedSessionId(sessionId) }
                .onError { msg, _ -> Logger.w("ChatVM", "saveViewedSessionId 失败: $msg") }
            // v1.0.30: 标记会话切换时间戳,供 onAppForeground 判断是否需强制刷新
            sessionDeps.onSessionSwitched(sessionId)
            // v0.45: 刷新上下文 token 占用
            bridge.refreshContext()
            // P0 对话树: 读取上次分支选择快照,重建时恢复用户/助手变体
            val treeSnapshot = sessionDeps.treeSnapshotStore?.load(sessionId)
            sessionDeps.messageController.rebuildConversationTree(previousOverride = treeSnapshot)
            sessionDeps.restorePendingApprovalsForSession(sessionId)
            // 断点续传:检查本会话是否有未完成的工具调用
            val pendingCount =
                resultOf { PendingToolCallStore.getForChat(sessionId) }
                    .onError { msg, t -> Logger.w("ChatVM", "switchSession getForChat 失败: $msg", t) }
                    .getOrNull()?.size ?: 0
            if (pendingCount > 0) {
                accessor.update { it.copy(pendingToolCallCount = pendingCount) }
                Logger.i("ChatVM", "switchSession 检测到 $pendingCount 个未完成工具调用,会话=$sessionId")
            } else {
                accessor.update { it.copy(pendingToolCallCount = 0) }
            }
            sessionDeps.requeueOutboxForSession(sessionId)
        }
    }

    private suspend fun restoreInputDraft(sessionId: String, messages: List<io.zer0.ai.core.UIMessage>): ChatInputDraft {
        val draft = resultOf { sessionRepository.loadInputDraft(sessionId) }.getOrNull().orEmpty()
        val pendingTexts = resultOf { sessionRepository.getPendingOutbox(sessionId) }.getOrNull()?.map { it.text }.orEmpty()
        // 发送可能先落库，随后才清空草稿。恢复时同时检查待发队列和最近已写入的消息。
        val lastSent = messages.takeLast(RECENT_SENT_SCAN).lastOrNull { it.role == MessageRole.USER }?.content
        return ChatInputDraft.decode(draft).forRestore(pendingTexts, lastSent)
    }

    companion object {
        private const val MESSAGE_PAGE_SIZE = 50

        /** 找回「刚发出去却没清掉的草稿」时往回看几条；再多就可能在用户重打同样一句话时误删。 */
        private const val RECENT_SENT_SCAN = 4
    }
}

/**
 * 崩溃正好落在「outbox 已落库」与「草稿已清空」之间时，库里那条草稿就是已经发出去的那句话；
 * 恢复回去等于邀请用户再发一次，所以按 outbox 里待发的原文认出来并丢弃。
 */
internal fun dropAlreadySentDraft(draft: String, pendingOutboxTexts: List<String>, lastSentUserText: String? = null): String {
    if (draft.isBlank()) return ""
    if (draft in pendingOutboxTexts) return ""
    if (lastSentUserText != null && lastSentUserText == draft) return ""
    return draft
}
