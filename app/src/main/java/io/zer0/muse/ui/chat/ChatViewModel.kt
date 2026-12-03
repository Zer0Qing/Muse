package io.zer0.muse.ui.chat

import android.content.Context
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.zer0.ai.ChatService
import io.zer0.ai.core.MessageRole
import io.zer0.ai.core.Model
import io.zer0.ai.core.ModelContextWindowRegistry
import io.zer0.ai.core.ProviderConfig
import io.zer0.ai.core.ProviderError
import io.zer0.ai.core.ProviderException
import io.zer0.ai.core.ReasoningLevel
import io.zer0.ai.core.UIMessage
import io.zer0.ai.core.inferFromMessage
import io.zer0.ai.image.ImageService
import io.zer0.common.AppDispatchers
import io.zer0.common.Logger
import io.zer0.common.ProcessWriteGate
import io.zer0.common.resultOf
import io.zer0.memory.summary.SessionSummaryManager
import io.zer0.memory.ticker.MemoryTicker
import io.zer0.muse.R
import io.zer0.muse.asr.ASRState
import io.zer0.muse.automation.core.AutonomousAccessibilityRuntime
import io.zer0.muse.automation.core.PersistentAutonomousAccessibilityRuntime
import io.zer0.muse.chat.PendingToolCallStore
import io.zer0.muse.data.AutomationSettingsStore
import io.zer0.muse.data.MultiAgentConfig
import io.zer0.muse.data.SettingsRepository
import io.zer0.muse.data.SpeechProviderResolver
import io.zer0.muse.data.artifact.ArtifactEntity
import io.zer0.muse.data.artifact.ArtifactRepository
import io.zer0.muse.data.assistant.AssistantEntity
import io.zer0.muse.data.assistant.AssistantRepository
import io.zer0.muse.data.audit.AuditLogger
import io.zer0.muse.data.chat.ConversationTree
import io.zer0.muse.data.chat.ConversationTreeSnapshotStore
import io.zer0.muse.data.chat.rewrite.ConversationEventDraft
import io.zer0.muse.data.chat.rewrite.ConversationService
import io.zer0.muse.data.chat.rewrite.MessageCommit
import io.zer0.muse.data.lorebook.LorebookEntity
import io.zer0.muse.data.lorebook.LorebookRepository
import io.zer0.muse.data.milestone.MilestoneChecker
import io.zer0.muse.data.promptinjection.PromptInjectionEntity
import io.zer0.muse.data.promptinjection.PromptInjectionRepository
import io.zer0.muse.data.quickmsg.QuickMessageEntity
import io.zer0.muse.data.quickmsg.QuickMessageRepository
import io.zer0.muse.data.session.SearchResult
import io.zer0.muse.data.session.SessionEntity
import io.zer0.muse.data.session.SessionRepository
import io.zer0.muse.data.withResolvedEndpoint
import io.zer0.muse.doc.DocumentParser
import io.zer0.muse.network.NetworkMonitor
import io.zer0.muse.notification.MuseNotificationManager
import io.zer0.muse.schedule.ChatGenerationManager
import io.zer0.muse.schedule.ChatGenerationService
import io.zer0.muse.schedule.UserActivityProfile
import io.zer0.muse.tools.AgentRouter
import io.zer0.muse.tools.DelegationContextBuilder
import io.zer0.muse.tools.DelegationContract
import io.zer0.muse.tools.DenySource
import io.zer0.muse.tools.SessionPermissionMode
import io.zer0.muse.tools.SessionPermissionStore
import io.zer0.muse.tools.ToolApprovalPolicy
import io.zer0.muse.tools.ToolApprovalState
import io.zer0.muse.tools.ToolConfigStore
import io.zer0.muse.tools.ToolPermissionResolver
import io.zer0.muse.tools.ToolRegistry
import io.zer0.muse.tools.ToolRiskLevel
import io.zer0.muse.transformer.CompressionDiagnostics
import io.zer0.muse.transformer.ContextCompressTransformer
import io.zer0.muse.transformer.ConversationMemoryInjectionTransformer
import io.zer0.muse.transformer.LorebookTransformer
import io.zer0.muse.transformer.PromptInjectionTransformer
import io.zer0.muse.transformer.TemplateTransformer
import io.zer0.muse.transformer.ThinkTagTransformer
import io.zer0.muse.transformer.TransformContext
import io.zer0.muse.transformer.TransformerPipeline
import io.zer0.muse.transformer.splitThinkTagsForStreaming
import io.zer0.muse.ui.common.ManualCompressionPhase
import io.zer0.muse.ui.assist.AssistDraftInput
import io.zer0.muse.ui.assist.AssistInbox
import io.zer0.muse.ui.assist.AssistTaskDraft
import io.zer0.muse.ui.assist.AssistTaskInsertResult
import io.zer0.muse.ui.common.feedback.MuseToast
import io.zer0.muse.ui.memory.SessionMemoryCache
import io.zer0.muse.ui.speech.PlaybackState
import io.zer0.muse.ui.speech.TtsManager
import io.zer0.muse.ui.speech.VoiceConversationOrigin
import io.zer0.muse.ui.speech.VoiceConversationState
import io.zer0.muse.ui.taskcard.AgentPlan
import io.zer0.muse.ui.theme.MuseDateFormats
import io.zer0.muse.util.ErrorMessages
import io.zer0.muse.util.TokenEstimator
import io.zer0.muse.util.retryOnNetworkError
import io.zer0.muse.web.WebSearchConfig
import io.zer0.muse.web.WebSearchService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlin.uuid.Uuid

/**
 * v0.49: 聊天错误信息(支持多错误并存)。
 *
 * @param id 错误唯一 id(用于 dismiss)
 * @param type 错误类型
 * @param message 错误消息
 * @param timestamp 发生时间
 * @param isRecoverable 是否可恢复(如网络错误可重试,API key 错误需用户处理)
 */
data class ChatError(
    val id: String = java.util.UUID.randomUUID().toString(),
    val type: ChatErrorType,
    val message: String,
    val timestamp: Long = System.currentTimeMillis(),
    val isRecoverable: Boolean = true,
    val mcpServerId: String? = null,
)

/** v0.49: 错误类型枚举,用于分类展示与处理策略。 */
enum class ChatErrorType {
    NETWORK, // 网络错误
    API_KEY, // API key 无效
    RateLimit, // 限流
    MODEL_ERROR, // 模型返回错误
    TOOL_ERROR, // 工具执行错误
    MCP_UNAVAILABLE,
    UNKNOWN, // 未知错误
}

/**
 * 聊天页状态。
 *
 * # v1.0.20: 字段分组说明(渐进式拆分,控制风险)
 *
 * 当前 [ChatUiState] 含数十个字段,任一变化都触发 state 新值,引发意外重组。
 * 完整拆分(把字段挪到子状态 data class)改动面极大,所有访问点都要改,风险高。
 * 故采用渐进式:保持顶层结构不变,按变化频率分组注释,UI 层用 derivedStateOf 收窄重组范围。
 *
 * ## 高频变化字段(UI 重组敏感,建议用 derivedStateOf 包裹读取)
 *  - [input]:用户每次按键都变化
 *  - [isStreaming]:流式开始/结束变化
 *  - [isWaitingFirstToken]:首 token 到达前后变化
 *  - [visionProgress]:视觉分析每完成一张图变化
 *  - [isOcrProcessing] / [toolProgressMessage]:短暂等待阶段变化
 *  - [isSpeaking] / [speakingMessageId]:TTS 朗读状态变化
 *  - [asrState]:ASR 流式状态变化
 *  - [messages]:流式过程中每个 delta 都更新(已被 StreamController 节流)
 *
 * ## 低频变化字段(配置/会话/列表等,重组影响小)
 *  - [sessions] / [archivedSessions] / [folders]:会话列表变化
 *  - [assistants] / [currentAssistant]:助手配置变化
 *  - [providers] / [activeProviderId] / [selectedModelId]:Provider 配置变化
 *  - [chatPreferences] / [mediaConfig] / [webSearchConfig]:设置变化
 *  - [favoriteMessages] / [quickMessages] / [lorebooks]:列表数据变化
 *
 * ## 派生/瞬态字段(由其他字段推导,不直接驱动重组)
 *  - [isConfigured]:由 providers 派生
 *  - [error]:由 errors.firstOrNull() 派生
 *  - [toast]:一次性 Toast,UI 消费后清空
 *
 * 后续完整拆分路线图(本次不做,标注 TODO):
 *  - TODO(state-split): 把高频字段抽到 `ChatUIState`(input/isStreaming/isWaitingFirstToken/visionProgress)
 *  - TODO(state-split): 把工具相关抽到 `ToolsState`(toolCallHistory/pendingToolApprovals/taskCards)
 *  - TODO(state-split): 把 Agent 相关抽到 `ChatAgentState`(isAgentMode/agentSessionId/delegationChain)
 *
 * @param messages 完整消息列表(含占位的 assistant 流式消息)
 * @param input 当前输入框文本
 * @param isStreaming 是否正在流式输出
 * @param errors v0.49: 错误信息列表(支持多错误并存),空表示无错误
 * @param isConfigured 是否已配置 Provider(决定显示"去设置"引导)
 * @param currentSessionId 当前会话 id(null 表示未初始化)
 * @param sessions 全部会话列表(侧栏用,按 updatedAt 降序)
 * @param isDrawerOpen 侧栏是否展开
 * @param searchQuery 搜索框文本
 * @param searchResults 搜索结果列表(空列表表示无搜索或无结果)
 * @param isSearching 是否正在搜索
 * @param isDrawMode 绘图模式(P5-G):开启后 send 调用 ImageService 而非 ChatService
 * @param isGeneratingImage 是否正在生成图片(P5-G)
 * @param isTranslating 是否正在翻译(P5-F)
 * @param translatingMessageId 正在翻译的消息 id(null 表示无)
 * @param assistants 全部 Assistant 列表(Phase 8.2 侧栏选择器用)
 * @param currentAssistant 当前会话绑定的 Assistant(Phase 8.2,影响 systemPrompt/模型/工具/记忆)
 * @param favoriteMessages 跨会话收藏的消息列表(Phase 8.3,收藏面板用)
 */

/**
 * F-10: 流式生成阶段状态机(单一状态源)。
 *
 *  - [IDLE]: 无生成;
 *  - [CONNECTING]: 已发送,等待首个 token;
 *  - [STREAMING]: 正文流式输出中;
 *  - [TOOLING]: 工具调用执行阶段;
 *  - [INTERRUPTED]: 被用户停止/会话切换中断,内容保留;
 *  - [FINISHED]: 正常完成;
 *  - [FAILED]: 出错终止。
 *
 * UI/通知/统计统一从 [ChatStreamState.phase] 派生, 不各自判断分散布尔。
 */
enum class ChatStreamPhase { IDLE, CONNECTING, STREAMING, TOOLING, INTERRUPTED, FINISHED, FAILED }

data class ChatStreamState(
    /** F-10: 生成阶段(单一状态源;isStreaming 等布尔保持兼容派生)。 */
    val phase: ChatStreamPhase = ChatStreamPhase.IDLE,
    val isStreaming: Boolean = false,
    /**
     * v1.0.3: 流式启动后是否仍在等待首个 token(含 ContentDelta / ReasoningDelta)。
     *
     * - true: 处于"思考中"阶段,UI 显示 ThinkingBubble 骨架屏 + "思考中"文字
     * - false: 已收到首 token,进入"正在写"阶段,UI 显示 StreamingCursor 光标 + 流式文本
     *
     * 与 [isStreaming] 的关系:
     *  - 发送时:isStreaming=true, isWaitingFirstToken=true
     *  - 首 token 到达:isStreaming=true, isWaitingFirstToken=false
     *  - 流式结束/出错/停止:isStreaming=false, isWaitingFirstToken=false
     *
     * 区分两阶段的好处:
     *  1. 首 token 到达后立即让 ThinkingBubble 消失,避免"loading → 突然大量文字"的视觉断层
     *  2. UI 可以分别给两阶段不同的视觉反馈(骨架屏 vs 流式光标)
     *  3. reasoning-only 阶段(模型只输出思考链,content 仍空)不会被误判为"还在等待"
     */
    val isWaitingFirstToken: Boolean = false,
    /** 当前是否处于思考流式阶段（首个 ReasoningDelta 至首个正文/工具调用/结束）。 */
    val isThinkingActive: Boolean = false,
    /** 当前思考阶段开始时间戳（epoch ms），用于实时秒表。 */
    val reasoningStartedAtMs: Long? = null,
    /** 本轮已冻结的思考阶段耗时（ms），在正文或工具调用到来时锁定。 */
    val reasoningDurationMs: Long? = null,
    /**
     * v1.0.4: 视觉辅助分析进度(null=未在分析)。
     *
     * 当纯文本模型需要通过视觉辅助分析图片时,UI 可据此显示"正在分析图片 2/4…"。
     * 与 [isWaitingFirstToken] 配合:视觉分析期间 ThinkingBubble 显示视觉进度文字。
     */
    val visionProgress: io.zer0.muse.vision.VisionProgress? = null,
    /**
     * v1.138: 已视觉辅助处理过的用户消息 ID 集合。
     *
     * 当主模型不支持视觉、通过 VisionBridge 分析图片后,将用户消息 ID 加入此集合。
     * UI 层据此在图片下方显示"辅助视觉 · 已分析"标签,让用户知道图片经过了视觉辅助处理。
     */
    val visionAssistedMessageIds: Set<String> = emptySet(),
    /**
     * v1.0.4 (P0): OCR 识别进度标志。
     *
     * 用户从相册选图并以 OCR 模式识别文字时,识别期间(1-3s)设置 true,
     * ThinkingBubble 显示"正在识别图片文字…"。
     */
    val isOcrProcessing: Boolean = false,
    /**
     * v1.0.4 (P0): 工具调用恢复时的进度文本(断点续传路径用)。
     *
     * 当用户进入有未完成工具调用的会话并点击恢复时,ThinkingBubble 显示此文本。
     * 流式工具调用路径已通过 TaskCard 显示进度,无需此字段。
     */
    val toolProgressMessage: String? = null,
    /**
     * 断点续传:当前会话未完成的工具调用数量。
     *
     * 大于 0 时 ChatScreen 顶部展示恢复 Banner(恢复执行 / 丢弃)。
     * 由 [ChatViewModel.switchSession] / [ChatViewModel.resumePendingToolCalls] /
     * [ChatViewModel.discardPendingToolCalls] 维护。
     */
    val pendingToolCallCount: Int = 0,
)

data class ChatToolsState(
    val isCompressing: Boolean = false,
    val compressionPhase: ManualCompressionPhase = ManualCompressionPhase.IDLE,
    val taskCards: Map<String, io.zer0.muse.ui.taskcard.TaskCardData> = emptyMap(),
    val toolCallHistory: List<ToolCallRecord> = emptyList(),
    val pendingToolApprovals: List<PendingToolApproval> = emptyList(),
)

/** v1.205 B2: 待发送队列条目(入队时快照文本与图片,单独发送时恢复)。 */
data class PendingMessage(
    val text: String,
    val images: List<String> = emptyList(),
    /**
     * 入队时所在的会话 id。
     *
     * 插话通道靠它判定「这条排队消息属于哪一段对话」:取走一条属于别的会话的消息,
     * 就是在那段对话里塞进用户没说过的话,而它会成为模型后续推理的依据。
     * null 表示入队时拿不到会话(旧数据/无会话),按最保守方式处理 —— 不参与插话。
     */
    val sessionId: String? = null,
)

/**
 * 从待发送队列里挑出可以作为插话注入下一轮的条目。
 *
 * 只认「本轮会话 + 纯文本」的条目:
 *  - [PendingMessage.sessionId] 与本轮会话不一致 → 属于别的会话,取走就是跨会话污染;
 *  - [PendingMessage.sessionId] 为 null(旧数据/入队时无会话) → 无法确认归属,留在队列里走原有发送路径;
 *  - 带图片 → 要过发送管道的媒体落盘与挂载链路,这里二次实现会丢附件。
 *
 * 宁可漏取:漏取的后果是消息晚一步发出,错取的后果是对话里出现用户没说过的话。
 */
internal fun selectSteeringMessages(queue: List<PendingMessage>, sessionId: String): List<PendingMessage> =
    queue.filter { it.sessionId == sessionId && it.images.isEmpty() && it.text.isNotBlank() }

data class ChatInputState(
    val input: String = "",
    /** Phase 8.6: 待发送的本地图片 base64 列表(无 data: 前缀)。 */
    val pendingImages: List<String> = emptyList(),
    /** v1.136 T10: 待发送的文档列表(已解析为纯文本,发送时合并到消息内容)。 */
    val pendingDocuments: List<io.zer0.muse.ui.chat.PendingDocument> = emptyList(),
    /** v1.91: ASR 状态机(流式模式)。 */
    val asrState: ASRState = ASRState(),
    /** 引用回复:当前正在回复的目标消息(仅 UI 层,发送后清空)。 */
    val replyingTo: UIMessage? = null,
    /** v1.57: 引用回复的自定义引用文本(用户可在引用卡片编辑裁剪,null 时用 replyingTo.content)。 */
    val replyQuoteOverride: String? = null,
    /**
     * v1.0.47 P5: 输入历史(本会话内已发送的消息文本,用于输入框上箭头回调)。
     *
     * 最近 N 条(默认 50),上箭头按时间倒序遍历,下箭头正向遍历。
     * 仅存内存,不持久化(会话结束清空)。
     */
    val inputHistory: List<String> = emptyList(),
    /** v1.0.47 P5: 输入历史导航索引(null=不在历史导航中,0=最近一条)。 */
    val inputHistoryIndex: Int? = null,
    /** 功能2: 当前输入是否为从 DataStore 恢复的草稿。 */
    val hasDraft: Boolean = false,
    /** v1.205 B2: 待发送消息队列(生成期间排队,逐条预览/编辑/删除/单独发送)。 */
    val sendQueue: List<PendingMessage> = emptyList(),
)

data class ChatSessionState(
    val currentSessionId: String? = null,
    val sessions: List<SessionEntity> = emptyList(),
    /** v1.72: 会话列表首次加载标志(避免闪空状态,DB 首次 emit 前显示 loading) */
    val isSessionsLoading: Boolean = true,
    /** v1.0.62: 会话列表加载失败信息(null=正常)。 */
    val sessionsError: String? = null,
    /** v0.45: 已归档会话列表(归档 FilterCard 用)。 */
    val archivedSessions: List<SessionEntity> = emptyList(),
    /** ST-01: 归档会话列表加载失败信息(null=正常)。 */
    val archivedSessionsError: String? = null,
    /** Phase 9.1 (M13): 全部文件夹(Drawer 按 folderId 分组渲染会话)。 */
    val folders: List<io.zer0.muse.data.session.FolderEntity> = emptyList(),
)

data class ChatAgentState(
    /** v1.28: 是否为 Agent Tab 模式(决定 send 用 agentSessionId 还是 currentSessionId)。 */
    val isAgentMode: Boolean = false,
    /** v1.28: Agent Tab 专用会话 id(独立于任务的 currentSessionId)。 */
    val agentSessionId: String? = null,
    val assistants: List<AssistantEntity> = emptyList(),
    /** v1.72: 助手列表首次加载标志(避免闪空状态) */
    val isAssistantsLoading: Boolean = true,
    val currentAssistant: AssistantEntity? = null,
    /** v1.201: 委派链路根节点(空列表表示无委派)。 */
    val delegationChain: List<io.zer0.muse.tools.DelegationChainTracker.ChainNode> = emptyList(),
    /** v1.201: 当前活跃的委派暂停请求(null 表示无待确认)。 */
    val activePauseRequest: io.zer0.muse.tools.DelegationPauseManager.PauseRequest? = null,
    /** v1.202: 当前会话活跃的后台子 agent 线程(SubagentTaskListCard 渲染用,空列表表示无)。 */
    val activeSubagentThreads: List<io.zer0.muse.data.subagent.SubagentThreadStore.ThreadEntry> = emptyList(),
    /** v1.202: 当前会话待处理(PENDING)的后台子 agent 任务(SubagentTaskListCard 渲染用)。 */
    val pendingSubagentTasks: List<io.zer0.muse.tools.DeferredResultStore.DeferredTask> = emptyList(),
    // ── P6: Agent Mode 增强 ──────────────────────────────────────────
    /** v1.0.47 P6-2: 当前模型是否为弱工具调用模型(Agent Mode 下显示降级提示)。 */
    val isWeakToolModel: Boolean = false,
    /** v1.0.47 P6-2: 弱工具模型降级提示文案(null = 非弱工具模型,不显示)。 */
    val weakToolHint: String? = null,
    /** v1.0.47 P6-3: 会话锁定(Agent Mode ON 时锁定,禁止切换助手/清空消息)。 */
    val isSessionLocked: Boolean = false,
    /** v1.0.47 P6-4: Agent Mode 提示卡片文案(null = 不显示卡片)。 */
    val agentModeHint: String? = null,
)

/**
 * 聊天页 UI 状态。
 *
 * ⚠️ [asrConfig] 可能已被供应商配置覆盖:开启「跟随供应商配置」时,baseUrl / apiKey / model
 * 来自 [io.zer0.muse.data.SpeechProviderResolver] 的解析结果(见本类订阅 combine 的收集块)。
 * **禁止把它直接传给 `saveAsrConfig` 落盘**;落盘必须取 `settings.asrConfigFlow` 的原始值。
 */
class ChatUiState(
    val streamState: ChatStreamState = ChatStreamState(),
    val inputState: ChatInputState = ChatInputState(),
    val sessionState: ChatSessionState = ChatSessionState(),
    val agentState: ChatAgentState = ChatAgentState(),
    val toolsState: ChatToolsState = ChatToolsState(),
    /** B7-01: 消息多选模式。 */
    val selectionMode: Boolean = false,
    /** B7-01: 已选消息 id 集合。 */
    val selectedMessageIds: Set<String> = emptySet(),
    /** v1.137 B2: 会话切换中标志 — true 时 UI 保持上一帧消息(不显示空列表),消除切换闪烁。 */
    val isSwitchingSession: Boolean = false,
    val errors: List<ChatError> = emptyList(),
    val isConfigured: Boolean = false,
    /** 是否正在拉取上游模型列表(底部模型切换面板用)。 */
    val isFetchingModels: Boolean = false,
    /** 拉取上游模型错误信息。 */
    val fetchModelsError: String? = null,
    /**
     * v1.93+: 本次 switchSession 是否命中内存 LRU 缓存(调试用)。
     *
     * - true: 命中 [SessionMemoryCache],跳过了 DB 查询,直接复用内存消息快照
     * - false: 未命中(或后台正在生成需走 DB),从 DB 分页加载
     *
     * 仅用于性能追踪与调试,不影响业务逻辑。
     */
    val memoryCacheHit: Boolean = false,
    val isDrawerOpen: Boolean = false,
    val searchQuery: String = "",
    val searchResults: List<SearchResult> = emptyList(),
    val isSearching: Boolean = false,
    /**
     * v2.x: 搜索页 Tab 当前选中索引(0=会话, 1=消息内容)。
     *
     * Tab=0 沿用原有"会话标题/预览匹配 + 设置项匹配"逻辑(展示 [searchResults] + matchedSessions);
     * Tab=1 展示 [messageResults](消息内容搜索,FTS4 snippet + 点击跳转传 messageId)。
     * U-19: 默认进入消息内容 Tab(全文搜索会话+消息),会话 Tab 仍可手动切换。
     */
    val searchTab: Int = 1,
    /** v2.x: 消息内容搜索结果(仅在 searchTab=1 时展示,由 FTS4 + snippet 生成)。 */
    val messageResults: List<SearchResult> = emptyList(),
    /** v2.x: 是否正在执行消息内容搜索(独立于 [isSearching],避免两个 Tab 互相干扰)。 */
    val isSearchingMessages: Boolean = false,
    /** v1.0.62: 搜索失败信息(null=正常),会话/消息内容 Tab 共用。 */
    val searchError: String? = null,
    /**
     * v2.x: 从搜索结果点击消息跳转时,目标消息 id。
     *
     * ChatScreen 进入会话后会读取此字段滚动到该消息并触发高亮,完成后由
     * [ChatViewModel.consumeTargetMessage] 清空(避免重复触发)。
     */
    val targetMessageId: String? = null,
    /**
     * v2.x: 搜索高亮关键词(从搜索结果跳转时携带,用于 MessageBubble 内文本高亮)。
     *
     * 仅当 [highlightedMessageId] 非空时有效;高亮结束后清空。
     */
    val searchHighlightQuery: String? = null,
    /**
     * v2.x: 当前正在短暂高亮的消息 id(从搜索结果跳转滚动定位后设置,几秒后清空)。
     *
     * ChatScreen 据此为对应 MessageBubble 传 highlightText,实现"进入会话高亮目标消息"。
     */
    val highlightedMessageId: String? = null,
    val isDrawMode: Boolean = false,
    /** v0.34: 当前绘图参数(可临时覆盖设置中的默认值)。 */
    val imageGenParams: io.zer0.ai.image.ImageGenParams = io.zer0.ai.image.ImageGenParams(),
    val isGeneratingImage: Boolean = false,
    /**
     * v1.0.4 (P1): 视频生成中标志。
     *
     * LLM 调用 generate_video 工具时设为 true,完成/失败/取消时设为 false。
     * ChatScreen 显示 VideoGenerationPlaceholder 占位卡片,与 ImageGenerationPlaceholder 对称。
     * 注:execGenerateVideo 还会通过 updateAssistant(content="正在生成视频...") 在助手消息气泡
     * 内同步进度,本字段是补充占位卡片反馈,不是替代。
     */
    val isGeneratingVideo: Boolean = false,
    val isGeneratingVoice: Boolean = false,
    val synthesizingVoiceMessageIds: Set<Uuid> = emptySet(),
    val isTranslating: Boolean = false,
    val translatingMessageId: Uuid? = null,
    val favoriteMessages: List<UIMessage> = emptyList(),
    /** v1.77: 收藏列表首次加载标志(避免闪空状态) */
    val isFavoritesLoading: Boolean = true,
    /** ST-01: 收藏列表加载失败信息(null=正常)。 */
    val favoritesError: String? = null,
    /**
     * v1.104 U7: 已命名的收藏分组标签列表(去重升序,不含 NULL 未分组)。
     *
     * 由 DAO observeAllFavoriteTags 聚合,UI 据此渲染顶部 FilterChip 行。
     */
    val favoriteTags: List<String> = emptyList(),
    /**
     * v1.104 U7: 当前选中的分组筛选条件。
     *
     *  - null = 显示全部收藏
     *  - 非空字符串 = 仅显示该 tag 下的收藏
     *  - 特殊值 [FAVORITE_TAG_UNGROUPED] = 仅显示未分组(favoriteTag=null)的收藏
     *
     * FavoritesScreen 在本地对 favoriteMessages 做过滤,不在 ViewModel 预过滤,
     * 保证 favoriteMessages 始终是全量(便于"全部"chip 显示总数)。
     */
    val favoriteTagFilter: String? = null,
    /** Phase 8.4: 是否启用联网搜索(InputBar 上的开关,运行时切换)。 */
    val webSearchEnabled: Boolean = false,
    /**
     * v0.45: 当前上下文 token 占用估算(含 system prompt + 全部消息文本)。
     *
     * 由 [ChatViewModel.updateContextTokenCount] 实时更新,UI 据此渲染占用圆环。
     * 流式过程中每 50 字符更新一次(避免过于频繁),非流式时立即更新。
     */
    val contextTokenCount: Int = 0,
    /**
     * v0.45: 当前模型的上下文窗口大小(token 数)。
     *
     * 0 表示未知(模型未声明 contextWindow),UI 不显示占用圆环。
     * 切换会话 / 选择模型时由 [ChatViewModel.refreshContextMaxTokens] 刷新。
     */
    val contextMaxTokens: Int = 0,
    /**
     * v2.x: 上下文检查点的边界消息 id（null = 本会话还没有检查点）。
     *
     * 界面据此在对话流里画一条"上下文已压缩"分隔线，并把该消息及更早的老消息默认收起。
     * 这是**仅界面**的展示锚点：发给模型的历史由 [io.zer0.muse.transformer.ContextCheckpointMerge]
     * 在组装阶段过滤，两者不共用同一份数据，避免互相污染。
     */
    val contextCheckpointBoundaryId: String? = null,
    /** v2.x: 累计并入摘要的消息条数（0 = 未知/旧检查点，分隔线不显示条数）。 */
    val contextCheckpointTotalCovered: Int = 0,
    /**
     * v1.0.47: Token 估算开关(默认关闭)。
     *
     * 用户在设置页显式开启后,输入框显示当前输入 token 估算,
     * AI 消息底部显示 completionTokens,顶部栏显示上下文占用。
     * 关闭时不做任何 token 计算,避免 BPE 编码性能开销。
     */
    val tokenEstimateEnabled: Boolean = false,
    /** v1.0.47 P5-2: 长文本粘贴转文件开关(默认开启)。 */
    val pasteAsFileEnabled: Boolean = true,
    /** v1.0.47 P5-2: 长文本粘贴转文件阈值(字符数)。 */
    val pasteAsFileThreshold: Int = 2000,
    /** v1.0.47 P5-3: Token 计数菜单是否展开。仅 tokenEstimateEnabled=true 时可触发。 */
    val tokenCountVisible: Boolean = false,
    /** v1.0.47 P5-3: Token 计数快照(打开菜单时计算一次,避免每次按键重算 BPE)。 */
    val tokenSnapshot: TokenCountSnapshot? = null,
    // v0.45: 是否正在执行"更新记忆并压缩"。
    // 手动压缩按钮点击后置 true,完成后置 false。UI 据此显示转圈 + 禁用按钮。
    /** v0.39: 深度思考开关(聊天时临时启用 HIGH 推理,覆盖助手默认 reasoningLevel)。 */
    val deepThinkingEnabled: Boolean = false,
    /**
     * v1.0.47 P5-6: 深度思考级别(仅在 [deepThinkingEnabled]=true 时生效)。
     *
     * 默认 HIGH(向后兼容 v0.39 行为)。用户可点击输入栏级别胶囊在
     * LOW → MEDIUM → HIGH → XHIGH 之间循环。
     * 不支持推理的模型在 [ChatStreamCoordinator] 内自动降级为 AUTO,不会报错。
     */
    val deepThinkingLevel: ReasoningLevel = ReasoningLevel.HIGH,
    /** Phase 8.4: Web 搜索配置(用于 Settings 页编辑)。 */
    val webSearchConfig: WebSearchConfig = WebSearchConfig(),
    /** Phase 8.5: 当前会话绑定的快捷消息列表(InputBar 上方 chip 行用)。 */
    val quickMessages: List<QuickMessageEntity> = emptyList(),
    /** Phase 8.5: 当前激活的模式(用于 PromptInjection,default 表示无注入)。 */
    val currentMode: String = "default",
    /** Phase 8.5: 全部 Lorebook 条目(管理页用)。 */
    val lorebooks: List<LorebookEntity> = emptyList(),
    /** ST-01: 世界书列表加载失败信息(null=正常)。 */
    val lorebooksError: String? = null,
    /** Phase 8.5: 全部 PromptInjection 条目(管理页用)。 */
    val promptInjections: List<PromptInjectionEntity> = emptyList(),
    /** Phase 8.5: 全部 QuickMessage 条目(管理页用,含 global + 各 Assistant 绑定的)。 */
    val allQuickMessages: List<QuickMessageEntity> = emptyList(),
    /** v1.58: Prompt 模板列表(预置场景提示词,从 plus 菜单进入模板库选择)。 */
    val promptTemplates: List<io.zer0.muse.data.prompttemplate.PromptTemplate> = emptyList(),
    /** Phase 8.7: TTS 是否正在朗读(用于 InputBar 禁用/MessageBubble 高亮)。 */
    val isSpeaking: Boolean = false,
    /** Phase 8.7: 正在朗读的消息 id(null 表示无)。 */
    val speakingMessageId: Uuid? = null,
    // Phase 8.8: 任务卡映射(assistant 消息 id → TaskCardData),工具调用计划展示。
    /** v1.55: Agent 工作流计划映射(planId → AgentPlan),结构化任务规划展示。 */
    val agentPlans: Map<String, io.zer0.muse.ui.taskcard.AgentPlan> = emptyMap(),
    /** Phase 9.3 (M2): ASR 配置(provider/apiKey/model)。 */
    val asrConfig: io.zer0.muse.asr.AsrConfig = io.zer0.muse.asr.AsrConfig(),
    /** 阶段 5: 全部已配置 Provider(底部模型切换面板用)。 */
    val providers: List<io.zer0.ai.core.ProviderConfig> = emptyList(),
    /** 阶段 5: 当前激活 Provider id。 */
    val activeProviderId: String? = null,
    /** 阶段 5: 当前选中模型 id(null 表示回退到激活 Provider 的首个模型)。 */
    val selectedModelId: String? = null,
    /** v1.60-A: 工具模型 id(工具调用轮次使用,null 表示沿用主对话模型)。 */
    val toolModelId: String? = null,
    /** v0.31: 聊天行为偏好(从设置读取,UI 据此控制渲染与交互)。 */
    val chatPreferences: io.zer0.muse.data.ChatPreferences = io.zer0.muse.data.ChatPreferences(),
    /** v0.32: 分享模板(从设置读取,exportSessionAsMarkdown 据此过滤内容)。 */
    val shareTemplate: io.zer0.muse.data.ShareTemplateConfig = io.zer0.muse.data.ShareTemplateConfig(),
    /** v0.33: 媒体配置(从设置读取,录音/TTS 据此控制采样率/语速/音高/语言/输出方式)。 */
    val mediaConfig: io.zer0.muse.data.MediaConfig = io.zer0.muse.data.MediaConfig(),
    /**
     * v2.3: 流式结束后填充的本次回复性能摘要,UI 可以在 MessageBubble 底部显示。
     *
     * 格式:"模型:xxx | 耗时:xxms | TTFT:xxms | 速率:xx tok/s | 字符:xx | 工具调用:N | 轮次:N"。
     * 仅 debugMode=true 时填充,否则为 null。每次 launchStream 启动时重置。
     */
    val debugInfo: String? = null,
    /**
     * v0.51: 一次性 Toast 提示(模型切换等场景)。
     *
     * 用 Toast 而非 Snackbar:Snackbar 通道已被 [errors] 占用,模型切换提示不应被错误
     * 消息挤掉,所以走独立 Toast 通道。UI 用 LaunchedEffect 观察本字段,非空时弹 Toast
     * 并立即调 [ChatViewModel.clearToast] 清空(避免重组时重复弹)。
     */
    val toast: String? = null,
    /** v1.25: 多 Agent 协作配置(团队列表与总开关)。 */
    val multiAgentConfig: MultiAgentConfig = MultiAgentConfig(),
    /** v1.43: 当前选中的产物卡片(用于 ArtifactViewerDialog 弹窗)。 */
    val selectedArtifact: io.zer0.muse.data.artifact.ArtifactEntity? = null,
    /** v1.45: 列表滚动位置缓存(切页/后台后恢复,避免回到顶端)。 */
    val listFirstVisibleItemIndex: Int = 0,
    val listFirstVisibleItemScrollOffset: Int = 0,
    /**
     * v2.2.1: Agent 页面(agent 模式)独立的滚动位置缓存。
     *
     * 普通会话维持"跟随最后一条消息";Agent 页面返回时恢复用户离开前停留的位置。
     * agentListFirstVisibleItemIndex < 0 表示"未记录",进入时回落到列表底部。
     */
    val agentListFirstVisibleItemIndex: Int = -1,
    val agentListFirstVisibleItemScrollOffset: Int = 0,
    /** v2.2.1: agent 滚动缓存归属的会话 id(会话变化时缓存失效,回落到列表底部)。 */
    val agentScrollOwnerSessionId: String? = null,
    /** v1.45: 消息级展开状态缓存(mood/reasoning 折叠状态不因切页丢失)。 */
    val messageExpandedStates: Map<String, MessageExpandedState> = emptyMap(),
    /** v1.53-A1: 是否还有更早的历史消息可加载(上滑加载更多用)。 */
    val hasMoreHistory: Boolean = false,
    /** v1.53-A1: 是否正在加载更多历史消息(防止重复触发)。 */
    val isLoadingMore: Boolean = false,
    /**
     * v1.53-A1: 最近一次"加载更多"插入的历史条数。
     *
     * UI 监听该字段变化(>0)后,通过 [listState.scrollToItem] 跳过新插入的条数,
     * 保持用户视觉位置不跳动(原来在顶部的消息现在在该 index),然后调
     * [ChatViewModel.clearHistoryLoadCount] 清空。
     */
    val lastHistoryLoadCount: Int = 0,
    // v1.94: 当前会话的工具调用记录(用于 InputBar 动态胶囊展示)。
    /** v2.3: 任务模型路由开关(开启后根据输入内容自动推荐模型)。 */
    val taskRoutingEnabled: Boolean = false,
    // 待审批的工具调用列表(ToolApprovalCard 用)。
    /** P3: 当前会话的工具权限模式(TRUSTED/ASK/STRICT),默认 ASK。 */
    val sessionPermissionMode: SessionPermissionMode = SessionPermissionMode.ASK,
    /**
     * v1.0.16: 本次应用开启期间批准全部工具调用(内存态,不持久化)。
     *
     * 用户在 ToolApprovalCard 勾选"本次开启期间批准全部工具"后置 true,
     * 之后所有工具调用直接 Auto 执行,不再弹审批卡片。
     * 应用冷启动后 ChatUiState 重建,自动回到 false。
     */
    val appRunAllowAllTools: Boolean = false,
    /**
     * F-4: /pin 置顶的消息文本(内存态,不持久化)。
     *
     * null = 未置顶。值为最后一条用户消息的正文,渲染为消息列表顶部的置顶横幅;
     * /pin 再次置顶同一条消息时清空(取消置顶)。切换会话后由 switchSession 清空。
     */
    val pinnedMessageContent: String? = null,
) {
    val isStreaming: Boolean get() = streamState.isStreaming
    val isWaitingFirstToken: Boolean get() = streamState.isWaitingFirstToken
    val visionProgress: io.zer0.muse.vision.VisionProgress? get() = streamState.visionProgress
    val visionAssistedMessageIds: Set<String> get() = streamState.visionAssistedMessageIds
    val isOcrProcessing: Boolean get() = streamState.isOcrProcessing
    val toolProgressMessage: String? get() = streamState.toolProgressMessage
    val pendingToolCallCount: Int get() = streamState.pendingToolCallCount
    val isCompressing: Boolean get() = toolsState.isCompressing
    val compressionPhase: ManualCompressionPhase get() = toolsState.compressionPhase
    val taskCards: Map<String, io.zer0.muse.ui.taskcard.TaskCardData> get() = toolsState.taskCards
    val toolCallHistory: List<ToolCallRecord> get() = toolsState.toolCallHistory
    val pendingToolApprovals: List<PendingToolApproval> get() = toolsState.pendingToolApprovals
    val input: String get() = inputState.input
    val hasDraft: Boolean get() = inputState.hasDraft
    val inputHistory: List<String> get() = inputState.inputHistory
    val inputHistoryIndex: Int? get() = inputState.inputHistoryIndex
    val pendingImages: List<String> get() = inputState.pendingImages
    val pendingDocuments: List<io.zer0.muse.ui.chat.PendingDocument> get() = inputState.pendingDocuments
    val replyingTo: UIMessage? get() = inputState.replyingTo
    val replyQuoteOverride: String? get() = inputState.replyQuoteOverride
    val asrState: ASRState get() = inputState.asrState
    val sendQueue: List<PendingMessage> get() = inputState.sendQueue
    val sessions: List<SessionEntity> get() = sessionState.sessions
    val currentSessionId: String? get() = sessionState.currentSessionId
    val archivedSessions: List<SessionEntity> get() = sessionState.archivedSessions
    val folders: List<io.zer0.muse.data.session.FolderEntity> get() = sessionState.folders
    val isSessionsLoading: Boolean get() = sessionState.isSessionsLoading
    val sessionsError: String? get() = sessionState.sessionsError
    val archivedSessionsError: String? get() = sessionState.archivedSessionsError
    val isAgentMode: Boolean get() = agentState.isAgentMode
    val agentSessionId: String? get() = agentState.agentSessionId
    val assistants: List<AssistantEntity> get() = agentState.assistants
    val isAssistantsLoading: Boolean get() = agentState.isAssistantsLoading
    val currentAssistant: AssistantEntity? get() = agentState.currentAssistant
    val delegationChain: List<io.zer0.muse.tools.DelegationChainTracker.ChainNode> get() = agentState.delegationChain
    val activePauseRequest: io.zer0.muse.tools.DelegationPauseManager.PauseRequest? get() = agentState.activePauseRequest
    val activeSubagentThreads: List<io.zer0.muse.data.subagent.SubagentThreadStore.ThreadEntry> get() = agentState.activeSubagentThreads
    val pendingSubagentTasks: List<io.zer0.muse.tools.DeferredResultStore.DeferredTask> get() = agentState.pendingSubagentTasks
    val isWeakToolModel: Boolean get() = agentState.isWeakToolModel
    val weakToolHint: String? get() = agentState.weakToolHint
    val isSessionLocked: Boolean get() = agentState.isSessionLocked
    val agentModeHint: String? get() = agentState.agentModeHint

    /** v0.49: 向后兼容 — 现有读 state.error 的地方取第一条错误消息。 */
    val error: String? get() = errors.firstOrNull()?.message

    fun copy(
        streamState: ChatStreamState = this.streamState,
        inputState: ChatInputState = this.inputState,
        sessionState: ChatSessionState = this.sessionState,
        agentState: ChatAgentState = this.agentState,
        toolsState: ChatToolsState = this.toolsState,
        isSwitchingSession: Boolean = this.isSwitchingSession,
        selectionMode: Boolean = this.selectionMode,
        selectedMessageIds: Set<String> = this.selectedMessageIds,
        errors: List<ChatError> = this.errors,
        isConfigured: Boolean = this.isConfigured,
        isFetchingModels: Boolean = this.isFetchingModels,
        fetchModelsError: String? = this.fetchModelsError,
        memoryCacheHit: Boolean = this.memoryCacheHit,
        isDrawerOpen: Boolean = this.isDrawerOpen,
        searchQuery: String = this.searchQuery,
        searchResults: List<SearchResult> = this.searchResults,
        isSearching: Boolean = this.isSearching,
        searchTab: Int = this.searchTab,
        messageResults: List<SearchResult> = this.messageResults,
        isSearchingMessages: Boolean = this.isSearchingMessages,
        searchError: String? = this.searchError,
        targetMessageId: String? = this.targetMessageId,
        searchHighlightQuery: String? = this.searchHighlightQuery,
        highlightedMessageId: String? = this.highlightedMessageId,
        isDrawMode: Boolean = this.isDrawMode,
        imageGenParams: io.zer0.ai.image.ImageGenParams = this.imageGenParams,
        isGeneratingImage: Boolean = this.isGeneratingImage,
        isGeneratingVideo: Boolean = this.isGeneratingVideo,
        isGeneratingVoice: Boolean = this.isGeneratingVoice,
        synthesizingVoiceMessageIds: Set<Uuid> = this.synthesizingVoiceMessageIds,
        isTranslating: Boolean = this.isTranslating,
        translatingMessageId: Uuid? = this.translatingMessageId,
        favoriteMessages: List<UIMessage> = this.favoriteMessages,
        isFavoritesLoading: Boolean = this.isFavoritesLoading,
        favoritesError: String? = this.favoritesError,
        favoriteTags: List<String> = this.favoriteTags,
        favoriteTagFilter: String? = this.favoriteTagFilter,
        webSearchEnabled: Boolean = this.webSearchEnabled,
        contextTokenCount: Int = this.contextTokenCount,
        contextMaxTokens: Int = this.contextMaxTokens,
        contextCheckpointBoundaryId: String? = this.contextCheckpointBoundaryId,
        contextCheckpointTotalCovered: Int = this.contextCheckpointTotalCovered,
        tokenEstimateEnabled: Boolean = this.tokenEstimateEnabled,
        pasteAsFileEnabled: Boolean = this.pasteAsFileEnabled,
        pasteAsFileThreshold: Int = this.pasteAsFileThreshold,
        tokenCountVisible: Boolean = this.tokenCountVisible,
        tokenSnapshot: TokenCountSnapshot? = this.tokenSnapshot,
        deepThinkingEnabled: Boolean = this.deepThinkingEnabled,
        deepThinkingLevel: ReasoningLevel = this.deepThinkingLevel,
        webSearchConfig: WebSearchConfig = this.webSearchConfig,
        quickMessages: List<QuickMessageEntity> = this.quickMessages,
        currentMode: String = this.currentMode,
        lorebooks: List<LorebookEntity> = this.lorebooks,
        lorebooksError: String? = this.lorebooksError,
        promptInjections: List<PromptInjectionEntity> = this.promptInjections,
        allQuickMessages: List<QuickMessageEntity> = this.allQuickMessages,
        promptTemplates: List<io.zer0.muse.data.prompttemplate.PromptTemplate> = this.promptTemplates,
        isSpeaking: Boolean = this.isSpeaking,
        speakingMessageId: Uuid? = this.speakingMessageId,
        taskCards: Map<String, io.zer0.muse.ui.taskcard.TaskCardData> = this.taskCards,
        agentPlans: Map<String, io.zer0.muse.ui.taskcard.AgentPlan> = this.agentPlans,
        asrConfig: io.zer0.muse.asr.AsrConfig = this.asrConfig,
        providers: List<io.zer0.ai.core.ProviderConfig> = this.providers,
        activeProviderId: String? = this.activeProviderId,
        selectedModelId: String? = this.selectedModelId,
        toolModelId: String? = this.toolModelId,
        chatPreferences: io.zer0.muse.data.ChatPreferences = this.chatPreferences,
        shareTemplate: io.zer0.muse.data.ShareTemplateConfig = this.shareTemplate,
        mediaConfig: io.zer0.muse.data.MediaConfig = this.mediaConfig,
        debugInfo: String? = this.debugInfo,
        toast: String? = this.toast,
        multiAgentConfig: MultiAgentConfig = this.multiAgentConfig,
        selectedArtifact: io.zer0.muse.data.artifact.ArtifactEntity? = this.selectedArtifact,
        listFirstVisibleItemIndex: Int = this.listFirstVisibleItemIndex,
        listFirstVisibleItemScrollOffset: Int = this.listFirstVisibleItemScrollOffset,
        agentListFirstVisibleItemIndex: Int = this.agentListFirstVisibleItemIndex,
        agentListFirstVisibleItemScrollOffset: Int = this.agentListFirstVisibleItemScrollOffset,
        agentScrollOwnerSessionId: String? = this.agentScrollOwnerSessionId,
        messageExpandedStates: Map<String, MessageExpandedState> = this.messageExpandedStates,
        hasMoreHistory: Boolean = this.hasMoreHistory,
        isLoadingMore: Boolean = this.isLoadingMore,
        lastHistoryLoadCount: Int = this.lastHistoryLoadCount,
        toolCallHistory: List<ToolCallRecord> = this.toolCallHistory,
        taskRoutingEnabled: Boolean = this.taskRoutingEnabled,
        pendingToolApprovals: List<PendingToolApproval> = this.pendingToolApprovals,
        sessionPermissionMode: SessionPermissionMode = this.sessionPermissionMode,
        appRunAllowAllTools: Boolean = this.appRunAllowAllTools,
        pinnedMessageContent: String? = this.pinnedMessageContent,
        isStreaming: Boolean = this.isStreaming,
        isWaitingFirstToken: Boolean = this.isWaitingFirstToken,
        visionProgress: io.zer0.muse.vision.VisionProgress? = this.visionProgress,
        visionAssistedMessageIds: Set<String> = this.visionAssistedMessageIds,
        isOcrProcessing: Boolean = this.isOcrProcessing,
        toolProgressMessage: String? = this.toolProgressMessage,
        pendingToolCallCount: Int = this.pendingToolCallCount,
        input: String = this.input,
        hasDraft: Boolean = this.hasDraft,
        inputHistory: List<String> = this.inputHistory,
        inputHistoryIndex: Int? = this.inputHistoryIndex,
        pendingImages: List<String> = this.pendingImages,
        pendingDocuments: List<io.zer0.muse.ui.chat.PendingDocument> = this.pendingDocuments,
        replyingTo: UIMessage? = this.replyingTo,
        replyQuoteOverride: String? = this.replyQuoteOverride,
        sendQueue: List<PendingMessage> = this.sendQueue,
        asrState: ASRState = this.asrState,
        sessions: List<SessionEntity> = this.sessions,
        currentSessionId: String? = this.currentSessionId,
        archivedSessions: List<SessionEntity> = this.archivedSessions,
        archivedSessionsError: String? = this.archivedSessionsError,
        folders: List<io.zer0.muse.data.session.FolderEntity> = this.folders,
        isSessionsLoading: Boolean = this.isSessionsLoading,
        sessionsError: String? = this.sessionsError,
        isAgentMode: Boolean = this.isAgentMode,
        agentSessionId: String? = this.agentSessionId,
        assistants: List<AssistantEntity> = this.assistants,
        isAssistantsLoading: Boolean = this.isAssistantsLoading,
        currentAssistant: AssistantEntity? = this.currentAssistant,
        delegationChain: List<io.zer0.muse.tools.DelegationChainTracker.ChainNode> = this.delegationChain,
        activePauseRequest: io.zer0.muse.tools.DelegationPauseManager.PauseRequest? = this.activePauseRequest,
        activeSubagentThreads: List<io.zer0.muse.data.subagent.SubagentThreadStore.ThreadEntry> = this.activeSubagentThreads,
        pendingSubagentTasks: List<io.zer0.muse.tools.DeferredResultStore.DeferredTask> = this.pendingSubagentTasks,
        isWeakToolModel: Boolean = this.isWeakToolModel,
        weakToolHint: String? = this.weakToolHint,
        isSessionLocked: Boolean = this.isSessionLocked,
        agentModeHint: String? = this.agentModeHint,
    ): ChatUiState {
        val newStreamState =
            if (isStreaming == streamState.isStreaming &&
                isWaitingFirstToken == streamState.isWaitingFirstToken &&
                visionProgress == streamState.visionProgress &&
                visionAssistedMessageIds == streamState.visionAssistedMessageIds &&
                isOcrProcessing == streamState.isOcrProcessing &&
                toolProgressMessage == streamState.toolProgressMessage &&
                pendingToolCallCount == streamState.pendingToolCallCount
            ) {
                streamState
            } else {
                streamState.copy(
                    isStreaming = isStreaming,
                    isWaitingFirstToken = isWaitingFirstToken,
                    visionProgress = visionProgress,
                    visionAssistedMessageIds = visionAssistedMessageIds,
                    isOcrProcessing = isOcrProcessing,
                    toolProgressMessage = toolProgressMessage,
                    pendingToolCallCount = pendingToolCallCount,
                )
            }
        val newInputState =
            if (input == inputState.input &&
                hasDraft == inputState.hasDraft &&
                inputHistory == inputState.inputHistory &&
                inputHistoryIndex == inputState.inputHistoryIndex &&
                pendingImages == inputState.pendingImages &&
                pendingDocuments == inputState.pendingDocuments &&
                replyingTo == inputState.replyingTo &&
                replyQuoteOverride == inputState.replyQuoteOverride &&
                asrState == inputState.asrState &&
                sendQueue == inputState.sendQueue
            ) {
                inputState
            } else {
                inputState.copy(
                    input = input,
                    hasDraft = hasDraft,
                    inputHistory = inputHistory,
                    inputHistoryIndex = inputHistoryIndex,
                    pendingImages = pendingImages,
                    pendingDocuments = pendingDocuments,
                    replyingTo = replyingTo,
                    replyQuoteOverride = replyQuoteOverride,
                    asrState = asrState,
                    sendQueue = sendQueue,
                )
            }
        val newSessionState =
            if (sessions == sessionState.sessions &&
                currentSessionId == sessionState.currentSessionId &&
                archivedSessions == sessionState.archivedSessions &&
                archivedSessionsError == sessionState.archivedSessionsError &&
                folders == sessionState.folders &&
                isSessionsLoading == sessionState.isSessionsLoading &&
                sessionsError == sessionState.sessionsError
            ) {
                sessionState
            } else {
                sessionState.copy(
                    sessions = sessions,
                    currentSessionId = currentSessionId,
                    archivedSessions = archivedSessions,
                    archivedSessionsError = archivedSessionsError,
                    folders = folders,
                    isSessionsLoading = isSessionsLoading,
                    sessionsError = sessionsError,
                )
            }
        val newAgentState =
            if (isAgentMode == agentState.isAgentMode &&
                agentSessionId == agentState.agentSessionId &&
                assistants == agentState.assistants &&
                isAssistantsLoading == agentState.isAssistantsLoading &&
                currentAssistant == agentState.currentAssistant &&
                delegationChain == agentState.delegationChain &&
                activePauseRequest == agentState.activePauseRequest &&
                activeSubagentThreads == agentState.activeSubagentThreads &&
                pendingSubagentTasks == agentState.pendingSubagentTasks &&
                isWeakToolModel == agentState.isWeakToolModel &&
                weakToolHint == agentState.weakToolHint &&
                isSessionLocked == agentState.isSessionLocked &&
                agentModeHint == agentState.agentModeHint
            ) {
                agentState
            } else {
                agentState.copy(
                    isAgentMode = isAgentMode,
                    agentSessionId = agentSessionId,
                    assistants = assistants,
                    isAssistantsLoading = isAssistantsLoading,
                    currentAssistant = currentAssistant,
                    delegationChain = delegationChain,
                    activePauseRequest = activePauseRequest,
                    activeSubagentThreads = activeSubagentThreads,
                    pendingSubagentTasks = pendingSubagentTasks,
                    isWeakToolModel = isWeakToolModel,
                    weakToolHint = weakToolHint,
                    isSessionLocked = isSessionLocked,
                    agentModeHint = agentModeHint,
                )
            }
        val newToolsState =
            if (taskCards == toolsState.taskCards &&
                toolCallHistory == toolsState.toolCallHistory &&
                pendingToolApprovals == toolsState.pendingToolApprovals
            ) {
                toolsState
            } else {
                toolsState.copy(
                    taskCards = taskCards,
                    toolCallHistory = toolCallHistory,
                    pendingToolApprovals = pendingToolApprovals,
                )
            }
        return ChatUiState(
            streamState = newStreamState,
            inputState = newInputState,
            sessionState = newSessionState,
            agentState = newAgentState,
            isSwitchingSession = isSwitchingSession,
            selectionMode = selectionMode,
            selectedMessageIds = selectedMessageIds,
            errors = errors,
            isConfigured = isConfigured,
            isFetchingModels = isFetchingModels,
            fetchModelsError = fetchModelsError,
            memoryCacheHit = memoryCacheHit,
            isDrawerOpen = isDrawerOpen,
            searchQuery = searchQuery,
            searchResults = searchResults,
            isSearching = isSearching,
            searchTab = searchTab,
            messageResults = messageResults,
            isSearchingMessages = isSearchingMessages,
            searchError = searchError,
            targetMessageId = targetMessageId,
            searchHighlightQuery = searchHighlightQuery,
            highlightedMessageId = highlightedMessageId,
            isDrawMode = isDrawMode,
            imageGenParams = imageGenParams,
            isGeneratingImage = isGeneratingImage,
            isGeneratingVideo = isGeneratingVideo,
            isGeneratingVoice = isGeneratingVoice,
            synthesizingVoiceMessageIds = synthesizingVoiceMessageIds,
            isTranslating = isTranslating,
            translatingMessageId = translatingMessageId,
            favoriteMessages = favoriteMessages,
            isFavoritesLoading = isFavoritesLoading,
            favoritesError = favoritesError,
            favoriteTags = favoriteTags,
            favoriteTagFilter = favoriteTagFilter,
            webSearchEnabled = webSearchEnabled,
            contextTokenCount = contextTokenCount,
            contextMaxTokens = contextMaxTokens,
            contextCheckpointBoundaryId = contextCheckpointBoundaryId,
            contextCheckpointTotalCovered = contextCheckpointTotalCovered,
            tokenEstimateEnabled = tokenEstimateEnabled,
            pasteAsFileEnabled = pasteAsFileEnabled,
            pasteAsFileThreshold = pasteAsFileThreshold,
            tokenCountVisible = tokenCountVisible,
            tokenSnapshot = tokenSnapshot,
            toolsState = newToolsState,
            deepThinkingEnabled = deepThinkingEnabled,
            deepThinkingLevel = deepThinkingLevel,
            webSearchConfig = webSearchConfig,
            quickMessages = quickMessages,
            currentMode = currentMode,
            lorebooks = lorebooks,
            lorebooksError = lorebooksError,
            promptInjections = promptInjections,
            allQuickMessages = allQuickMessages,
            promptTemplates = promptTemplates,
            isSpeaking = isSpeaking,
            speakingMessageId = speakingMessageId,
            agentPlans = agentPlans,
            asrConfig = asrConfig,
            providers = providers,
            activeProviderId = activeProviderId,
            selectedModelId = selectedModelId,
            toolModelId = toolModelId,
            chatPreferences = chatPreferences,
            shareTemplate = shareTemplate,
            mediaConfig = mediaConfig,
            debugInfo = debugInfo,
            toast = toast,
            multiAgentConfig = multiAgentConfig,
            selectedArtifact = selectedArtifact,
            listFirstVisibleItemIndex = listFirstVisibleItemIndex,
            listFirstVisibleItemScrollOffset = listFirstVisibleItemScrollOffset,
            agentListFirstVisibleItemIndex = agentListFirstVisibleItemIndex,
            agentListFirstVisibleItemScrollOffset = agentListFirstVisibleItemScrollOffset,
            agentScrollOwnerSessionId = agentScrollOwnerSessionId,
            messageExpandedStates = messageExpandedStates,
            hasMoreHistory = hasMoreHistory,
            isLoadingMore = isLoadingMore,
            lastHistoryLoadCount = lastHistoryLoadCount,
            taskRoutingEnabled = taskRoutingEnabled,
            sessionPermissionMode = sessionPermissionMode,
            appRunAllowAllTools = appRunAllowAllTools,
            pinnedMessageContent = pinnedMessageContent,
        )
    }

    /** Compares all state except typed text and input-history index so keystrokes stay scoped to the input bar. */
    fun equalsExcludingInput(other: ChatUiState): Boolean {
        if (this === other) return true
        val inputMinusTextEqual =
            inputState.pendingImages == other.inputState.pendingImages &&
                inputState.pendingDocuments == other.inputState.pendingDocuments &&
                inputState.asrState == other.inputState.asrState &&
                inputState.replyingTo == other.inputState.replyingTo &&
                inputState.replyQuoteOverride == other.inputState.replyQuoteOverride &&
                inputState.inputHistory == other.inputState.inputHistory &&
                inputState.hasDraft == other.inputState.hasDraft &&
                inputState.sendQueue == other.inputState.sendQueue
        return inputMinusTextEqual && equalsNonInputFields(other)
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is ChatUiState) return false
        return inputState == other.inputState && equalsNonInputFields(other)
    }

    private fun equalsNonInputFields(other: ChatUiState): Boolean =
        streamState == other.streamState &&
            sessionState == other.sessionState &&
            agentState == other.agentState &&
            toolsState == other.toolsState &&
            equalsSessionViewState(other) &&
            equalsSearchState(other) &&
            equalsMediaState(other) &&
            equalsPromptState(other) &&
            equalsUiState(other)

    private fun equalsSessionViewState(other: ChatUiState): Boolean =
        selectionMode == other.selectionMode &&
            selectedMessageIds == other.selectedMessageIds &&
            isSwitchingSession == other.isSwitchingSession &&
            errors == other.errors &&
            isConfigured == other.isConfigured &&
            isFetchingModels == other.isFetchingModels &&
            fetchModelsError == other.fetchModelsError &&
            memoryCacheHit == other.memoryCacheHit &&
            isDrawerOpen == other.isDrawerOpen

    private fun equalsSearchState(other: ChatUiState): Boolean =
        searchQuery == other.searchQuery &&
            searchResults == other.searchResults &&
            isSearching == other.isSearching &&
            searchTab == other.searchTab &&
            messageResults == other.messageResults &&
            isSearchingMessages == other.isSearchingMessages &&
            searchError == other.searchError &&
            targetMessageId == other.targetMessageId &&
            searchHighlightQuery == other.searchHighlightQuery &&
            highlightedMessageId == other.highlightedMessageId

    private fun equalsMediaState(other: ChatUiState): Boolean =
        isDrawMode == other.isDrawMode &&
            imageGenParams == other.imageGenParams &&
            isGeneratingImage == other.isGeneratingImage &&
            isGeneratingVideo == other.isGeneratingVideo &&
            isGeneratingVoice == other.isGeneratingVoice &&
            synthesizingVoiceMessageIds == other.synthesizingVoiceMessageIds &&
            isTranslating == other.isTranslating &&
            translatingMessageId == other.translatingMessageId &&
            favoriteMessages == other.favoriteMessages &&
            isFavoritesLoading == other.isFavoritesLoading &&
            favoritesError == other.favoritesError &&
            favoriteTags == other.favoriteTags &&
            favoriteTagFilter == other.favoriteTagFilter

    private fun equalsPromptState(other: ChatUiState): Boolean =
        webSearchEnabled == other.webSearchEnabled &&
            contextTokenCount == other.contextTokenCount &&
            contextMaxTokens == other.contextMaxTokens &&
            contextCheckpointBoundaryId == other.contextCheckpointBoundaryId &&
            contextCheckpointTotalCovered == other.contextCheckpointTotalCovered &&
            tokenEstimateEnabled == other.tokenEstimateEnabled &&
            pasteAsFileEnabled == other.pasteAsFileEnabled &&
            pasteAsFileThreshold == other.pasteAsFileThreshold &&
            tokenCountVisible == other.tokenCountVisible &&
            tokenSnapshot == other.tokenSnapshot &&
            deepThinkingEnabled == other.deepThinkingEnabled &&
            deepThinkingLevel == other.deepThinkingLevel &&
            webSearchConfig == other.webSearchConfig &&
            quickMessages == other.quickMessages &&
            currentMode == other.currentMode &&
            lorebooks == other.lorebooks &&
            lorebooksError == other.lorebooksError &&
            promptInjections == other.promptInjections &&
            allQuickMessages == other.allQuickMessages &&
            promptTemplates == other.promptTemplates

    private fun equalsUiState(other: ChatUiState): Boolean =
        isSpeaking == other.isSpeaking &&
            speakingMessageId == other.speakingMessageId &&
            agentPlans == other.agentPlans &&
            asrConfig == other.asrConfig &&
            providers == other.providers &&
            activeProviderId == other.activeProviderId &&
            selectedModelId == other.selectedModelId &&
            toolModelId == other.toolModelId &&
            chatPreferences == other.chatPreferences &&
            shareTemplate == other.shareTemplate &&
            mediaConfig == other.mediaConfig &&
            debugInfo == other.debugInfo &&
            toast == other.toast &&
            multiAgentConfig == other.multiAgentConfig &&
            selectedArtifact == other.selectedArtifact &&
            listFirstVisibleItemIndex == other.listFirstVisibleItemIndex &&
            listFirstVisibleItemScrollOffset == other.listFirstVisibleItemScrollOffset &&
            agentListFirstVisibleItemIndex == other.agentListFirstVisibleItemIndex &&
            agentListFirstVisibleItemScrollOffset == other.agentListFirstVisibleItemScrollOffset &&
            agentScrollOwnerSessionId == other.agentScrollOwnerSessionId &&
            messageExpandedStates == other.messageExpandedStates &&
            hasMoreHistory == other.hasMoreHistory &&
            isLoadingMore == other.isLoadingMore &&
            lastHistoryLoadCount == other.lastHistoryLoadCount &&
            taskRoutingEnabled == other.taskRoutingEnabled &&
            sessionPermissionMode == other.sessionPermissionMode &&
            appRunAllowAllTools == other.appRunAllowAllTools &&
            pinnedMessageContent == other.pinnedMessageContent

    override fun hashCode(): Int {
        var result = streamState.hashCode()
        result = 31 * result + inputState.hashCode()
        result = 31 * result + sessionState.hashCode()
        result = 31 * result + agentState.hashCode()
        result = 31 * result + toolsState.hashCode()
        result = 31 * result + selectionMode.hashCode()
        result = 31 * result + selectedMessageIds.hashCode()
        result = 31 * result + isSwitchingSession.hashCode()
        result = 31 * result + errors.hashCode()
        result = 31 * result + isConfigured.hashCode()
        result = 31 * result + isFetchingModels.hashCode()
        result = 31 * result + fetchModelsError.hashCode()
        result = 31 * result + memoryCacheHit.hashCode()
        result = 31 * result + isDrawerOpen.hashCode()
        result = 31 * result + searchQuery.hashCode()
        result = 31 * result + searchResults.hashCode()
        result = 31 * result + isSearching.hashCode()
        result = 31 * result + searchTab
        result = 31 * result + messageResults.hashCode()
        result = 31 * result + isSearchingMessages.hashCode()
        result = 31 * result + searchError.hashCode()
        result = 31 * result + targetMessageId.hashCode()
        result = 31 * result + searchHighlightQuery.hashCode()
        result = 31 * result + highlightedMessageId.hashCode()
        result = 31 * result + isDrawMode.hashCode()
        result = 31 * result + imageGenParams.hashCode()
        result = 31 * result + isGeneratingImage.hashCode()
        result = 31 * result + isGeneratingVideo.hashCode()
        result = 31 * result + isGeneratingVoice.hashCode()
        result = 31 * result + synthesizingVoiceMessageIds.hashCode()
        result = 31 * result + isTranslating.hashCode()
        result = 31 * result + translatingMessageId.hashCode()
        result = 31 * result + favoriteMessages.hashCode()
        result = 31 * result + isFavoritesLoading.hashCode()
        result = 31 * result + favoritesError.hashCode()
        result = 31 * result + favoriteTags.hashCode()
        result = 31 * result + favoriteTagFilter.hashCode()
        result = 31 * result + webSearchEnabled.hashCode()
        result = 31 * result + contextTokenCount
        result = 31 * result + contextMaxTokens
        result = 31 * result + contextCheckpointBoundaryId.hashCode()
        result = 31 * result + contextCheckpointTotalCovered
        result = 31 * result + tokenEstimateEnabled.hashCode()
        result = 31 * result + pasteAsFileEnabled.hashCode()
        result = 31 * result + pasteAsFileThreshold
        result = 31 * result + tokenCountVisible.hashCode()
        result = 31 * result + tokenSnapshot.hashCode()
        result = 31 * result + deepThinkingEnabled.hashCode()
        result = 31 * result + deepThinkingLevel.hashCode()
        result = 31 * result + webSearchConfig.hashCode()
        result = 31 * result + quickMessages.hashCode()
        result = 31 * result + currentMode.hashCode()
        result = 31 * result + lorebooks.hashCode()
        result = 31 * result + (lorebooksError?.hashCode() ?: 0)
        result = 31 * result + promptInjections.hashCode()
        result = 31 * result + allQuickMessages.hashCode()
        result = 31 * result + promptTemplates.hashCode()
        result = 31 * result + isSpeaking.hashCode()
        result = 31 * result + speakingMessageId.hashCode()
        result = 31 * result + agentPlans.hashCode()
        result = 31 * result + asrConfig.hashCode()
        result = 31 * result + providers.hashCode()
        result = 31 * result + activeProviderId.hashCode()
        result = 31 * result + selectedModelId.hashCode()
        result = 31 * result + toolModelId.hashCode()
        result = 31 * result + chatPreferences.hashCode()
        result = 31 * result + shareTemplate.hashCode()
        result = 31 * result + mediaConfig.hashCode()
        result = 31 * result + debugInfo.hashCode()
        result = 31 * result + toast.hashCode()
        result = 31 * result + multiAgentConfig.hashCode()
        result = 31 * result + selectedArtifact.hashCode()
        result = 31 * result + listFirstVisibleItemIndex
        result = 31 * result + listFirstVisibleItemScrollOffset
        result = 31 * result + agentListFirstVisibleItemIndex
        result = 31 * result + agentListFirstVisibleItemScrollOffset
        result = 31 * result + agentScrollOwnerSessionId.hashCode()
        result = 31 * result + messageExpandedStates.hashCode()
        result = 31 * result + hasMoreHistory.hashCode()
        result = 31 * result + isLoadingMore.hashCode()
        result = 31 * result + lastHistoryLoadCount
        result = 31 * result + taskRoutingEnabled.hashCode()
        result = 31 * result + sessionPermissionMode.hashCode()
        result = 31 * result + appRunAllowAllTools.hashCode()
        result = 31 * result + pinnedMessageContent.hashCode()
        return result
    }
}
data class ToolCallRecord(
    val toolName: String,
    val arguments: String,
    val result: String,
    val isSuccess: Boolean,
    val timestamp: Long,
    /** Stable execution identity; legacy records default to empty. */
    val traceId: String = "",
    val sessionId: String = "",
    val turnId: String = "",
    val generationId: String = "",
    val roundIndex: Int = -1,
    val toolCallId: String = "",
    val executionId: String = "",
    val startedAt: Long? = null,
    val finishedAt: Long? = null,
    val status: String = if (isSuccess) "COMPLETED" else "FAILED",
    val terminationReason: String? = null,
)

/** 待审批的工具调用(ToolApprovalCard 用)。 */

data class PendingToolApproval(
    val toolCallId: String,
    val toolName: String,
    val argumentsPreview: String,
    /** 完整参数（已解析），供审批卡片展开查看，不截断。 */
    val argumentsFull: Map<String, Any?> = emptyMap(),
    val alwaysAllow: Boolean = false,
    /** v1.0.16: 本次开启期间批准全部工具(内存态,不持久化) */
    val appRunAllowAll: Boolean = false,
    /**
     * v1.x: 用户在审批卡片中选择的参考图(data URI 格式,如 "data:image/jpeg;base64,...")。
     *
     * 仅对 generate_image 等支持参考图的工具有效;批准后通过
     * [ToolApprovalState.Approved.argOverrides] 注入工具执行参数(reference_image 键)。
     * LLM 自身无法访问用户本地相册,故本字段是图生图参考图的主要来源。
     */
    val referenceImageOverride: String? = null,
    val pluginInstallPreview: io.zer0.muse.data.plugin.PluginSecurityGate.InstallPreview? = null,
)

/**
 * v1.45: 单条消息的 UI 展开状态缓存。
 *
 * 用 null 表示"尚未被用户手动切换过,使用 chatPreferences 中的默认值"。
 */
data class MessageExpandedState(
    val isMoodExpanded: Boolean? = null,
    val isReasoningExpanded: Boolean? = null,
    val isReflectionExpanded: Boolean? = null,
    /** v2.4.6: 译文块展开状态。 */
    val isTranslationExpanded: Boolean? = null,
)

@OptIn(ExperimentalCoroutinesApi::class)
/**
 * 聊天页 ViewModel — 整个 App 的核心业务中枢。
 *
 * 职责:
 *  - 会话/消息的加载、发送、流式接收、停止、重试、编辑、删除
 *  - 多模态:文本 + 图片(用户拍照/相册 + AI 生成图)+ 附件(文档 OCR 解析)
 *  - 工具调用:Skill 系统(9 个内置实现 + 用户导入 .skill.json)+ MCP 动态工具
 *  - 上下文管道:6 步 Transformer 顺序处理(Memory → Time → Lorebook → PromptInjection → Template → ThinkTag/MoodTag → 压缩)
 *  - 系统提示组装:SystemPromptAssembler 把 Assistant 配置 + 用户画像 + 记忆组合成最终 system prompt
 *  - Web 搜索:深思考开关开启时,LLM 自主决定何时调用 web_search/web_fetch
 *  - 深思考:开关切换 ReasoningLevel.HIGH(8000 tokens 预算)
 *  - TTS:流式生成完成后可触发系统 TTS 播报
 *  - 通知:流式启动/进度/完成/错误/停止处调用 MuseNotificationManager
 *
 * 状态管理:单一 [state] StateFlow,UI 通过 collectAsStateWithLifecycle 订阅。
 * 协程:所有网络/DB 操作用 viewModelScope,工具调用有 2 分钟超时([TOOL_TIMEOUT_MS])。
 */
// i18n 后续提取路线图(整体迁移时统一处理,本处暂缓)— 本 ViewModel 已注入
// appContext(见下方构造函数),后续可用 appContext.getString(R.string.xxx) 或
// ErrorMessage.toLocalizedString(appContext) 替换以下区域的中文字符串:
// MuseToast.show / reportError / addError / errors.emit / toast /
// fetchModelsError / 各 ChatError.message / 通知文本 / 步骤进度文案 / 导出 markdown 标签等。
// Logger 日志/TAG/LLM 提示词不提取。
// @REFACTOR: 建议拆分的子组件
//   - ChatSessionManager: 会话创建/切换/归档逻辑
//   - ChatStreamOrchestrator: 流式请求/重连/超时
//   - ChatToolDispatcher: ToolCall 路由与执行
//   - ChatContextController: 上下文管理与压缩
//   - ChatAudioController: TTS/ASR 状态管理
//   - ChatErrorHandler: 错误分类与用户提示

// 渐进式拆分阶段仍需平铺注入依赖；保持 Koin 参数顺序稳定，避免大范围行为变更。
@Suppress("LongParameterList")
class ChatViewModel(
    private val chatService: ChatService,
    private val settings: SettingsRepository,
    private val memoryTicker: MemoryTicker,
    private val sessionRepository: SessionRepository,
    // v2.x: 会话检查点读取器 —— 上下文组装时据此把"已压缩边界之前"的内容换成摘要
    private val checkpointReader: io.zer0.memory.summary.ContextCheckpointReader,
    private val imageService: ImageService,
    private val videoGenerationService: io.zer0.ai.video.VideoGenerationService,
    private val documentParser: DocumentParser,
    private val toolRegistry: ToolRegistry,
    private val assistantRepository: AssistantRepository,
    private val webSearchService: WebSearchService,
    private val lorebookRepository: LorebookRepository,
    private val quickMessageRepository: QuickMessageRepository,
    private val promptInjectionRepository: PromptInjectionRepository,
    private val ocrManager: io.zer0.muse.doc.OcrManager,
    private val ttsManager: TtsManager,
    private val skillRepository: io.zer0.muse.data.skill.SkillRepository,
    private val skillExecutor: io.zer0.muse.tools.SkillExecutor,
    // v1.201: 委派暂停管理器 + 链路追踪器(与 SkillExecutor 共享同一 Koin single 实例)
    private val delegationPauseManager: io.zer0.muse.tools.DelegationPauseManager,
    private val delegationChainTracker: io.zer0.muse.tools.DelegationChainTracker,
    private val agentRouter: AgentRouter,
    private val folderRepository: io.zer0.muse.data.session.FolderRepository,
    private val notificationManager: MuseNotificationManager,
    // v0.30-a: 系统提示组装器(6 步工作流第 1 步)
    private val systemPromptAssembler: io.zer0.muse.transformer.SystemPromptAssembler,
    // v1.43: 应用级生成管理器(切页/后台保持生成)
    private val chatGenerationManager: ChatGenerationManager,
    // v1.43: 产物仓库(会话内嵌产物卡片)
    private val artifactRepository: ArtifactRepository,
    // v1.43: 应用 Context,用于启动前台服务
    private val appContext: Context,
    // v1.54: RAG 服务(知识库自动注入)
    private val ragService: io.zer0.muse.rag.RagService,
    // v1.25: 视觉辅助桥接器(让纯文本模型通过视觉模型"看到"图片)
    private val visionBridge: io.zer0.muse.vision.VisionBridge,
    // P2-4: 审计日志记录器(在消息发送入口记录用户发消息事件)
    private val auditLogger: AuditLogger,
    // P3: 会话级工具权限模式持久化
    private val sessionPermissionStore: SessionPermissionStore,
    // v1.0.15: 网络状态监听器(StreamInterrupted 后等待网络恢复自动重连)
    private val networkMonitor: NetworkMonitor,
    // v2.1: 用户活跃度画像,用户发消息时记录活动 + 更新对话结束类型,驱动自适应主动消息调度
    private val activityProfile: UserActivityProfile,
    // v1.202: 异步委派结果回灌(订阅 completedTasks,把后台完成的子 agent 结果作为 interlude 注入主对话)
    private val deferredResultStore: io.zer0.muse.tools.DeferredResultStore,
    // v1.202: 子 agent 线程管理器(暴露活跃子 agent 线程给 UI 展示)
    private val subagentThreadStore: io.zer0.muse.data.subagent.SubagentThreadStore,
    // v1.x: 会话级资源管理器(引用计数 + idle 清理)
    private val sessionManager: io.zer0.muse.session.ConversationSessionManager,
    // P1-1: Hook 注册表(注入 ToolOrchestrator + 消息处理 Hook)
    private val hookRegistry: io.zer0.muse.hook.HookRegistry? = null,
    // v1.0.52 P2-3: AI 记忆自动保存(对话中实时提取实体/关系/合并/分类)
    private val memoryAutoSaveScheduler: io.zer0.memory.ai.MemoryAutoSaveScheduler? = null,
    // B0-08: 里程碑检查器(生成结束后检查是否触发里程碑)
    private val milestoneChecker: MilestoneChecker? = null,
    // B2-04: 统一由 Koin 注入 ToolOrchestrator(主会话/子代理共享审批链路)
    private val toolOrchestrator: io.zer0.muse.tools.ToolOrchestrator,
    // B2-04: 子代理审批路由(注册本实例为 delegate,子代理需审批时弹主会话审批卡)
    private val toolApprovalRouter: io.zer0.muse.tools.ToolApprovalRouter,
    /** P0 对话树选择快照存储(可为 null,测试环境不注入)。 */
    private val treeSnapshotStore: ConversationTreeSnapshotStore? = null,
    // v1.x: 会话级浏览器实例注册表(每个会话独立 WebView,删除会话时释放)
    private val browserManagerRegistry: io.zer0.muse.tools.BrowserManagerRegistry? = null,
    // v1.x: 工具配置存储(审批策略持久化) — Koin 注入单例,
    // 消除直接 new 导致的 DataStore 同文件多实例崩溃
    private val toolConfigStore: io.zer0.muse.tools.ToolConfigStore? = null,
    /** MCP 注册表,用于在首条消息前等待助手绑定的 server 完成 tools/list。 */
    private val mcpRegistry: io.zer0.muse.mcp.McpRegistry? = null,
    /** 统一生成/工具执行资源注册表,用于按 session 取消和 late-result 诊断。 */
    private val executionRegistry: io.zer0.muse.session.SessionExecutionRegistry? = null,
    /**
     * P2-23: 媒体生成工具实现(Koin single,与 ToolRegistrarBootstrapper 注册工具的是同一实例)。
     *
     * 工具本体已在 App 启动时注册进 [ToolRegistry],本类只负责在初始化时安装会话投递宿主
     * ([ChatMediaGenHost]),让 generate_image / generate_video / generate_qr_code 的结果
     * 能写回"当前正在生成的助手消息"。测试环境不注入时为 null(宿主不安装,工具退化为
     * 返回文件路径/URL)。
     */
    private val mediaGenTools: io.zer0.muse.tools.MediaGenToolsImpl? = null,
    // v2.x: 委员会 — 从主对话随时召唤临时群聊讨论并把结论回灌(与群聊页共享同一调度器实例)
    private val groupChatScheduler: io.zer0.muse.schedule.GroupChatScheduler? = null,
    private val groupChatRepository: io.zer0.muse.data.groupchat.GroupChatRepository? = null,
    private val conversationSummaryManager: SessionSummaryManager? = null,
    private val memoryRuntime: io.zer0.memory.runtime.MemoryRuntime? = null,
    /**
     * v2.6.7: 关系仓库 —— 用户发消息时记录一次真实互动。
     *
     * 之前 recordInteraction 只在小手机“AI 主动发私信”时调用一次，
     * 用户在正常聊天里说的每句话都不更新亲密度与最后互动时间，
     * 导致关系系统只在朋友圈那条路上活着。
     *
     * 放在参数表末尾（而非 activityProfile 旁边）：Koin 装配用位置传参，
     * 中间插参数会让后续几十个 get() 整体错位。
     */
    private val relationshipRepository: io.zer0.muse.data.relationship.AssistantRelationshipRepository? = null,
    /**
     * Existing user text is the only task-level confirmation source. A settings
     * window alone never grants accessibility execution.
     */
    private val autonomousAccessibilityRuntime: AutonomousAccessibilityRuntime? =
        PersistentAutonomousAccessibilityRuntime(
            store = AutomationSettingsStore(appContext),
            foregroundPackage = {
                runCatching {
                    org.koin.core.context.GlobalContext.get()
                        .get<io.zer0.muse.tools.system.AccessibilityClient>()
                        .currentActivityName()
                        .substringBefore('/')
                        .takeIf { it.isNotBlank() && it != io.zer0.muse.tools.system.AccessibilityClient.SERVICE_CLASS_NAME }
                }.getOrNull()
            },
            latestUserMessage = { sessionId ->
                sessionRepository
                    .getRecentMessages(sessionId, 40)
                    .lastOrNull { it.role == io.zer0.ai.core.MessageRole.USER }
                    ?.content
            },
            auditLogger = auditLogger,
        ),
    private val voiceMessageStore: io.zer0.muse.ui.speech.VoiceMessageStore? = null,
    private val voicePlaybackController: io.zer0.muse.ui.speech.VoicePlaybackController? = null,
    private val proactiveThoughtRepository: io.zer0.muse.data.proactive.ProactiveThoughtRepository? = null,
    private val mediaGenerationManager: io.zer0.muse.data.media.MediaGenerationManager? = null,
) : ViewModel(), ChatStateAccessor, io.zer0.muse.tools.ToolApprovalBridge {
    // v1.0.54: autoSave 去重状态(30 秒内同会话只跑一次,防堆积)
    // v1.0.54: autoSave 去重状态(30 秒内同会话只跑一次,防堆积)
    private var lastAutoSaveSessionId: String? = null
    private var lastAutoSaveAt: Long = 0L

    /** 新旧链路适配层；默认仅在显式打开 shadow 开关时写入事件。 */
    private val conversationService = ConversationService(sessionRepository)
    private val messageCommit = MessageCommit(sessionRepository)

    /**
     * 记录不影响用户行为的 shadow 事件。
     * CancellationException 必须继续上抛，避免诊断写入吞掉用户停止生成。
     */
    private suspend fun recordConversationShadow(event: ConversationEventDraft) = generationController.recordConversationShadow(event)

    companion object {
        /** 输入草稿落盘防抖窗口：太短会频繁写库，太长则杀进程前可能来不及写。 */
        private const val DRAFT_PERSIST_DEBOUNCE_MS = 500L

        /**
         * v2.5.7: 模型未声明上下文窗口时的兜底值（token）。
         *
         * 原为 32768，但对中转/随机路由模型（contextWindow=null）太小，
         * 而真实历史 + system + 工具定义常远超 32K，导致误判超限。提到 128K（现代模型常见下限）。
         */
        private const val DEFAULT_CONTEXT_WINDOW_FALLBACK = 131_072

        /** v0.47: 工具调用超时阈值(2 分钟),超时则终止,避免阻塞流式输出。 */

        /** 审批卡不能无限期阻塞后台生成；超时按拒绝处理。 */

        /** v2.x 工具瘦身阶段1:粘性工具扫描的历史消息上限(从后往前)。 */
        private const val STICKY_HISTORY_SCAN_MESSAGES = 50

        /** v1.53-A1: 消息分页页大小(初始加载 + 上滑加载更多的窗口大小)。 */
        private const val MESSAGE_PAGE_SIZE = 50

        /**
         * v2.5.3 (P3-3): 流式期间落盘节流阀值。
         *
         * 每个生成流对应一个会话，因此这两项即“按 session 批量 flush”的粒度：
         * 累计新增内容少于 [PERSIST_CHAR_THRESHOLD] 字符、且距上次落盘不足
         * [PERSIST_TIME_THRESHOLD_MS] 时跳过写盘，避免逐 chunk 放大写盘量。
         */

        /** 自动压缩安全尾部：系统保留最近少量消息和完整工具轮次,用户无需选择条数。 */

        /** v1.79 (L-CV1): 工具轮次上限读取失败时的回退值(正常路径由设置决定,0=无限制)。 */

        /**
         * v1.134 P1-1: 流式自动重试最大次数(NETWORK/RateLimit 错误)。
         * v1.0.16: 从 2 提到 3,退避 3s/10s/30s,覆盖典型切后台时长(5-15s)。
         */

        /**
         * v1.0.17: StreamInterrupted 智能续传等待网络恢复的超时时间(毫秒)。
         *
         * 网络中断后轮询 [NetworkMonitor.isOnline],最多等待 30s;
         * 超时未恢复则降级为手动重试(保留部分内容 + isRecoverable)。
         * 30s 覆盖典型切后台 / 网络切换时长(5-15s),避免无限等待。
         */

        /** v1.0.17: 等待网络恢复时的轮询间隔(毫秒)。 */
        private const val NETWORK_POLL_INTERVAL_MS = 2_000L

        /** v1.200: 自动路由置信度阈值，低于此值仍走当前助手。 */
        private const val AUTO_ROUTE_CONFIDENCE_THRESHOLD = 0.55f
        // v1.80 (L-CV1): 流式/绘图/压缩相关魔法数字提取为常量
        /**
         * 自动压缩的兜底触发比例（窗口未知或极小时的退化口径）。
         *
         * v2.x: 主口径改为"按窗口比例预留"（见 [shouldAutoCompress]，与
         * [AUTO_COMPRESS_MIN_RESERVE_TOKENS] / [AUTO_COMPRESS_RESERVE_RATIO] 配套）。
         * 固定 80% 对 200K 以上窗口的模型触发过晚：等占用到 80% 时，一轮工具循环
         * 就可能在生成中途把窗口撞爆。
         */
        private const val AUTO_COMPRESS_TOKEN_RATIO = 0.8f

        /** 自动压缩预留量的下限：窗口再小也要留出这么多 token 给输出与后续工具结果。 */
        private const val AUTO_COMPRESS_MIN_RESERVE_TOKENS = 16_384

        /** 自动压缩预留量占窗口的比例（大窗口下按比例留，避免固定值相对窗口太小）。 */
        private const val AUTO_COMPRESS_RESERVE_RATIO = 0.1

        /**
         * 是否需要触发自动压缩（纯函数，便于单测锁定口径）。
         *
         * 口径 = "占用越过 窗口 − 预留量"，预留量取 `max(16K, 10% 窗口)`：
         *  - 窗口 ≤ 0（未知）或占用 ≤ 0（还没算出来）→ 不触发；
         *  - 窗口小到连预留量都装不下（≤ 预留量）→ 退回固定 80% 比例，避免永远触发或永不触发。
         *
         * 为什么不用固定 80%：200K 窗口下 80% 意味着已经塞进 160K，留给"本轮输出 + 后续工具结果"
         * 的空间只剩 40K，一轮工具循环就可能在中途撞爆窗口 —— 而中途没有压缩机会。
         */
        internal fun shouldAutoCompress(currentTokens: Int, maxTokens: Int): Boolean {
            if (maxTokens <= 0 || currentTokens <= 0) return false
            val reserve = maxOf(AUTO_COMPRESS_MIN_RESERVE_TOKENS, (maxTokens * AUTO_COMPRESS_RESERVE_RATIO).toInt())
            return if (maxTokens > reserve) {
                currentTokens > maxTokens - reserve
            } else {
                currentTokens.toFloat() / maxTokens > AUTO_COMPRESS_TOKEN_RATIO
            }
        }

        /**
         * v0.49 错误分类（纯函数，B4 补测提为 internal）。
         * 优先走类型路径 (Provider 已抛 ProviderException)，否则字符串推断
         * （inferFromMessage，Deprecated 兼容路径），都不命中 → UNKNOWN。
         */
        internal fun classifyErrorTypeStatic(message: String, throwable: Throwable? = null): ChatErrorType {
            val providerError =
                (throwable as? ProviderException)?.providerError
                    ?: inferFromMessage(message, throwable)
            return when (providerError) {
                is ProviderError.Network -> ChatErrorType.NETWORK
                is ProviderError.RateLimit -> ChatErrorType.RateLimit
                // v1.0.1 (P4): 5xx 纳入 NETWORK(可重试),原落入 UNKNOWN 不重试
                is ProviderError.ServerError -> ChatErrorType.NETWORK
                is ProviderError.AuthError -> ChatErrorType.API_KEY
                // v2.6.8: 余额不足归到 API_KEY（凭证层面的问题，不是参数），
                // 避免被当成 InvalidRequest 引导用户去调参数。
                is ProviderError.InsufficientQuota -> ChatErrorType.API_KEY
                is ProviderError.InvalidRequest -> ChatErrorType.UNKNOWN
                is ProviderError.Cancelled -> ChatErrorType.UNKNOWN
                is ProviderError.Unknown -> ChatErrorType.UNKNOWN
                null -> ChatErrorType.UNKNOWN
            }
        }

        /**
         * v2.x: 数出"本次新并入摘要"的消息条数（纯函数，B3 补测提为 internal）。
         *
         * 用**有序的消息列表**来数（而不是对覆盖 id 集合排序）：消息 id 是随机 UUID，
         * 集合本身无序，任何基于 id 比较的推断都会在真实数据上算错。
         */
        internal fun newlyCoveredCountStatic(messages: List<UIMessage>, coveredIds: Set<String>, previousBoundaryId: String?): Int {
            if (coveredIds.isEmpty()) return 0
            val startIndex =
                if (previousBoundaryId == null) {
                    0
                } else {
                    messages.indexOfFirst { it.id.toString() == previousBoundaryId }
                        .let { if (it < 0) 0 else it + 1 }
                }
            return messages.drop(startIndex).count { it.id.toString() in coveredIds }
        }
        // v1.105 阶段 4: IMAGE_SCALE_TARGET / IMAGE_JPEG_QUALITY / DOC_MAX_CHARS 已下沉到对应 Coordinator
        /**
         * v1.0.3: 流式 UI 更新字符阈值(节流)。
         *
         * 从 40 降到 12,让内容更平滑地流入,避免"一段一段"的视觉断层。
         * 首 token 会绕过此阈值立即刷新(见 [launchStream] 内 isFirstToken 分支)。
         */

        /**
         * v1.0.3: 流式 UI 更新时间阈值(毫秒,节流)。
         *
         * 从 80ms 降到 50ms,配合更小的字符阈值让流式更连贯。
         * 50ms ≈ 20fps,人眼感知为"连续流动"而非"一段一段"。
         */
        // v1.0.4: 流式 UI 自适应切片(50ms 节流 + 自适应切片)。
        // 把"字符数 OR 时间"双条件改为"固定 50ms 节流 + 自适应切片大小":
        // - delta 先累积到 pendingBuilder,50ms 定时器触发时按切片大小取前 N 个字符输出
        // - 切片大小根据流式速率(最近 10 个 chunk 间隔滑动平均)动态调整:
        //   慢速流(Reasoning)间隔大 → rate 小 → 切片小(细粒度,2-40)
        //   快速流(纯文本)间隔小 → rate 大 → 切片大(批量,40-240)
        /** 固定节流间隔(毫秒),时间到就触发一次切片输出。 */

        private const val STREAM_THROTTLE_MS = 50L

        /**
         * v2.0: 长正文流式节拍自适应。
         *
         * 文本越长,Markdown 块解析/重排与气泡重组成本越高。短文本保持 50ms 的
         * "打字机"节拍;超过阈值后放宽刷新间隔,配合更大的切片(见 [computeAdaptiveSlice] 的
         * flushScale),减少长回复时的重绘次数,同时保持逐字流入的观感。
         */
        fun streamFlushIntervalMs(builderLength: Int): Long = when {
            builderLength < 2_000 -> STREAM_THROTTLE_MS
            builderLength < 6_000 -> 90L
            else -> 130L
        }

        /** 自适应切片下限:慢速流也至少输出 2 字符,避免空刷新。 */

        /** 自适应切片基准:rate=1.0 时的切片大小,对应 avgInterval≈50ms 的中速流。 */

        /** 自适应切片上限:快速流单次最多输出 420 字符(长文本节拍变慢后同步放大)。 */

        /** chunk 间隔滑动窗口大小(最近 N 个 chunk 的间隔用于计算平均速率)。 */
        // v1.117: 删除 6 个孤儿常量(STREAM_NOTIF_*/STREAM_TOKEN_*/STREAM_PERSIST_*),
        // 实际节流逻辑在 launchStream 内用字面量实现,这些常量从未被引用。

        // v1.116 (C1-2): 工具调用循环内 conversationHistory 的工具链部分最大消息条数。
        // 超过时丢弃较早的工具调用轮次(保留初始上下文 + 最近工具链)。

        // P0-6: 断点恢复时审批卡展示的工具参数预览最大字符数。
        private const val MAX_TOOL_APPROVAL_ARGS_CHARS = 20_000 // v2.0.1: 500→20000，审批卡需完整 JSON 生成人话摘要

        // v1.116: 表情包相关工具 ID 集合,用于概率控制时过滤
        private val STICKER_TOOL_IDS = setOf("list_stickers", "send_sticker")

        /**
         * v1.104 U7: [favoriteTagFilter] 的特殊值,表示"仅显示未分组"。
         *
         * 用一个不会与用户自定义标签冲突的内部字符串。
         * FavoritesScreen 顶部 FilterChip "未分组" 选中时调 setFavoriteTagFilter(FAVORITE_TAG_UNGROUPED)。
         */
        const val FAVORITE_TAG_UNGROUPED = "__ungrouped__"

        // 历史遗留的预设分组内部 token(v2.0 落库的存量值,只读不写)
        const val FAVORITE_GROUP_INSPIRATION = "__group_inspiration__"
        const val FAVORITE_GROUP_CODE = "__group_code__"
        const val FAVORITE_GROUP_LEARNING = "__group_learning__"
        const val FAVORITE_GROUP_CUSTOM = "__group_custom__"
    }

    // ── v2.x 重构 S1: 暴露给 ChatToolLoopRunner 的成员(原 runToolLoop 直接引用)──
    /** 用户在本进程内亲手关掉的子 agent 线程。只影响显示，不改数据。 */
    private val closedSubagentThreads: MutableSet<String> =
        java.util.Collections.synchronizedSet(mutableSetOf())

    private val stateStore = ChatStateStore()
    private val _state get() = stateStore.state

    // v1.100: StateFlow 本身已是 conflated(只保留最新值),流式高频更新时
    // collectAsStateWithLifecycle 只会拿到最新值。实际瓶颈在重组范围(P1-P3 已
    // 通过 @Immutable + derivedStateOf 收窄),无需额外 sample。
    val state: StateFlow<ChatUiState> = _state.asStateFlow()

    /** B2-01: 消息列表独立 StateFlow,不再放进 ChatUiState。 */
    private val _messages get() = stateStore.messages
    val messages: StateFlow<List<UIMessage>> = _messages.asStateFlow()

    /**
     * §11-4: 收藏列表里属于"旧版本"的消息 id 集合。
     *
     * 重新生成只新建变体行,旧行的收藏位不动,所以收藏夹可能留着第 1 版,
     * 而会话里展示的是第 3 版。这里存"比组内最新版旧"的 id,卡片上标一行提示。
     *
     * 单独开一条 Flow 而不放进 [ChatUiState]:那个 data class 已经 124 个参数,
     * 再增一个会把 detekt 的签名基线整条打废(基线按签名全文匹配,不是按行号)。
     * 这个值只被收藏页读,与聊天主链路的任何渲染无关,正好适合独立流。
     */
    private val _staleFavoriteIds = MutableStateFlow<Set<Uuid>>(emptySet())
    val staleFavoriteIds: StateFlow<Set<Uuid>> = _staleFavoriteIds.asStateFlow()

    // v1.93+: 会话消息内存 LRU 缓存。
    // ChatViewModel 改为 Koin single 后会话消息列表永不释放,长时间使用内存累积明显。
    // 此处以 LRU 策略保留最近 SessionMemoryCache.MAX_CACHE_SIZE 个会话的内存副本,
    // 超出后自动驱逐最久未访问的会话,切回时从 DB 重新加载。
    // 注:无外部依赖,直接实例化,不走 Koin(避免改动 single{} 注册的位置参数列表)。
    // v2.x: 上限热读设置(聊天设置→高级,默认 5)
    private val sessionMemoryCache = SessionMemoryCache { settings.sessionCacheSizeCache }

    // ── 语音对话模式(录音 → 识别 → 思考 → 播报循环)──────────
    // 状态机:IDLE → LISTENING → THINKING → SPEAKING → LISTENING(循环)
    // IDLE:等待用户点击主按钮
    // LISTENING:ASR 录音中,实时回调写入 transcript
    // THINKING:用户消息已发送,等待 AI 流式回复完成
    // SPEAKING:TTS 朗读 AI 回复,朗读完恢复 LISTENING(连续对话)
    private val voiceState = ChatVoiceState()
    private val _voiceConversationState get() = voiceState.state
    val voiceConversationState: StateFlow<VoiceConversationState> = _voiceConversationState.asStateFlow()

    /**
     * 语音对话模式的本轮累积识别文本(从开始录音到点「结束」之间,跨多个 ASR 会话累积)。
     * UI 据此显示转写,点「结束」时整段提交。
     */
    private val _voiceConversationTranscript get() = voiceState.transcript
    val voiceConversationTranscript: StateFlow<String> = _voiceConversationTranscript.asStateFlow()

    /** 语音对话模式当前 AI 回复文本(SPEAKING 时填充,UI 据此显示朗读内容)。 */
    private val _voiceConversationAiReply get() = voiceState.aiReply
    val voiceConversationAiReply: StateFlow<String> = _voiceConversationAiReply.asStateFlow()

    /** 语音对话轻提示(如「没听清，再说一次」)；录音重新开始时清空。 */
    val voiceConversationHint: StateFlow<String?> = voiceState.hint.asStateFlow()

    /** TTS 播放状态(透传 TtsManager.playbackState,供语音对话 UI 显示进度)。 */
    val ttsPlaybackStateFlow: StateFlow<PlaybackState> get() = ttsManager.playbackState

    /** 语音对话循环观察协程(已迁至 ChatMediaController)。 */

    // 消息分支管理器
    // P0 对话树: 两级结构(用户提问组 → 助手回复组)的事实源,
    // _messages 在流式期间保持扁平列表,稳定点(发送/重试/编辑/切会话/流结束)重建树并同步显示。
    private val _conversationTree get() = stateStore.conversationTree
    val conversationTree: StateFlow<ConversationTree> = _conversationTree.asStateFlow()

    // P0 对话树: 树重建/分支切换已迁出到 ChatMessageController(treeSessionId),此处 _conversationTree 仍在宿主共享。
    // P0 对话树: 待编辑的用户消息 id(用户点击编辑后回填输入框,发送时应用为新的用户变体)
    // v1.0.30: 回话跟踪 — onAppForeground 用
    @Volatile private var lastSessionSwitchAt: Long = 0L

    @Volatile private var lastSessionSwitchIdValue: String? = null
    // 工具配置存储(审批策略持久化) — 见构造参数 toolConfigStore

    // v1.135: 当前工具调用轮次对应的助手消息 id(收口到 ChatGenerationState)
    private var toolAssistantId
        get() = generationState.toolAssistantId
        set(value) {
            generationState.toolAssistantId = value
        }

    // 审计修复 (S-01): toolAssistantId 对应的生成会话 id(收口到 ChatGenerationState)。
    private var activeToolSessionId
        get() = generationState.activeToolSessionId
        set(value) {
            generationState.activeToolSessionId = value
        }

    // 审计修复 (A-13): 生成代际令牌 — 每次 runToolLoop 启动/结束自增。
    // exec* 工具执行(图片生成可达数十秒)期间若用户发送新消息/切会话,全局
    // toolAssistantId 会被新一轮生成覆盖,旧工具结果会写进错误消息(跨会话媒体污染)。
    // exec* 入口捕获当前令牌,写媒体前校验令牌未变且目标会话仍是当前显示会话。
    // 生成/发送共享状态容器(见 ChatGenerationState)
    private val generationState = ChatGenerationState()
    private var toolGenerationToken
        get() = generationState.toolGenerationToken
        set(value) {
            generationState.toolGenerationToken = value
        }

    /** 原子递增代际令牌；并发递增也不会丢更新。 */
    private fun nextToolGenerationToken(): Long = generationState.nextToolGenerationToken()

    // 审查修复 (2.0 C-17): 本代生成中已附加媒体的工具轮消息 id(并发安全)。
    // exec* 成功附加媒体后登记;runToolLoop 收尾对全部登记消息做一次兜底落盘,
    // 缩小"内存已写媒体 → 立即落盘"之间进程被杀/落盘失败的丢失窗口。
    private val toolMediaMessages: MutableSet<Uuid> get() = generationState.toolMediaMessages

    // B-24: 流式生成序号 — 每次 launchStream 自增并写入 StreamRunState.generationSerial。
    // 收尾/错误路径清零 isStreaming 前校验"自己仍是最新生成",防止快速连发时
    // gen-1 收尾把 gen-2 的流式状态清掉(UI 表现为"还在生成却显示已停止")。
    private var streamGenerationSerial
        get() = generationState.streamGenerationSerial
        set(value) {
            generationState.streamGenerationSerial = value
        }

    /** 全局默认与会话覆盖分开保存；聊天页切换只改当前 session 的覆盖，不反写全局设置。 */
    private var globalSelectedModelId
        get() = generationState.globalSelectedModelId
        set(value) {
            generationState.globalSelectedModelId = value
        }
    private var globalActiveProviderId
        get() = generationState.globalActiveProviderId
        set(value) {
            generationState.globalActiveProviderId = value
        }
    private var sessionModelOverrides
        get() = generationState.sessionModelOverrides
        set(value) {
            generationState.sessionModelOverrides = value
        }
    private var sessionProviderOverrides
        get() = generationState.sessionProviderOverrides
        set(value) {
            generationState.sessionProviderOverrides = value
        }

    private fun displayedSessionId(state: ChatUiState = _state.value): String? = effectiveChatSessionId(state)

    /**
     * v2.5.3 (P3-2): 会话级配置快照的惰性内存缓存。
     *
     * 会话首次加载/生成时从 DB 读出快照放入此 map，供 [selectedModelForSession] /
     * [activeProviderForSession] 在没有显式 override 时回退到“当时配置”。
     */
    private val sessionConfigSnapshots = java.util.concurrent.ConcurrentHashMap<String, io.zer0.muse.data.session.SessionConfigSnapshot>()

    /** v2.5.3 (P3-2): 预加载会话快照入内存（会话切换/首次生成时调用）。 */
    internal fun cacheSessionConfigSnapshot(sessionId: String, snapshot: io.zer0.muse.data.session.SessionConfigSnapshot?) {
        if (snapshot == null) sessionConfigSnapshots.remove(sessionId) else sessionConfigSnapshots[sessionId] = snapshot
    }

    private fun selectedModelForSession(sessionId: String?): String? =
        sessionId?.let { sessionModelOverrides[it] ?: sessionConfigSnapshots[it]?.modelId } ?: globalSelectedModelId

    private fun activeProviderForSession(sessionId: String?): String? =
        sessionId?.let { sessionProviderOverrides[it] ?: sessionConfigSnapshots[it]?.providerId } ?: globalActiveProviderId

    /**
     * A-13: 校验本轮工具生成仍是"当前活跃生成"(代际令牌未变)。
     *
     * 审查修复 (2.0 A-04): 原实现把"令牌未变"与"目标会话仍是显示会话"耦合在一起,
     * 用户切会话(非新生成)时令牌未变但显示焦点已离开,exec* 直接早退导致已完成的
     * 媒体既不显示也不落库。现拆分为两个方法:
     * - [isCurrentToolGeneration]: 仅校验代际(新一轮生成才使旧结果失效);
     * - [isToolSessionDisplayed]: 仅校验显示焦点(决定媒体走 UI 合并还是直接落库)。
     *
     * @param capturedToken exec* 入口捕获的 [toolGenerationToken]
     */
    private fun isCurrentToolGeneration(capturedToken: Long): Boolean = capturedToken == toolGenerationToken

    /** 审查修复 (2.0 A-04): 当前显示会话是否仍是工具生成的目标会话。 */
    private fun isToolSessionDisplayed(): Boolean {
        val active = activeToolSessionId ?: return false
        val displayed = if (_state.value.isAgentMode) _state.value.agentSessionId else _state.value.currentSessionId
        return active == displayed
    }

    /**
     * B-24: 仅在"自己仍是最新生成"时清零流式状态。
     *
     * 快速连发/切会话后,旧生成的收尾(finalizeResponse/错误路径)不得清掉
     * 新生成的 isStreaming/isWaitingFirstToken — 否则 UI 显示"已停止"但后台仍在生成。
     *
     * @return 是否执行了清零
     */
    private fun clearStreamingStateIfLatest(
        state: StreamRunState,
        // F-10: 结束时的最终阶段(正常完成=FINISHED/出错=FAILED/中断=INTERRUPTED)
        finalPhase: ChatStreamPhase = ChatStreamPhase.IDLE,
    ): Boolean = generationController.clearStreamingStateIfLatest(state, finalPhase)

    /** 发送请求落库失败时移除当前页的乐观 user/assistant 消息。 */
    // v5: 消息发送队列 + outbox 恢复去重集(收口到 ChatGenerationState)
    private val sendChannel get() = generationState.sendChannel
    private val outboxRecoveryQueuedIds get() = generationState.outboxRecoveryQueuedIds

    // Phase 8.5: 复用的 Json 实例(避免每次解析都新建)。
    private val idListJson = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }

    // v5: 乐观更新 — 用户消息立即显示到 UI,不等待 DB 写入(迁至 ChatGenerationController)
    private fun enqueueSend(text: String, images: List<String>, sessionId: String) {
        generationController.enqueueSend(text, images, sessionId)
        // 已发出去的内容不再是草稿，清空该会话的草稿，
        // 避免下次切回来还看到已经发送过的文字。
        clearInputDraft(sessionId)
        // v2.6.7: 记录一次真实互动（亲密度 + 最后互动时间）。
        // 之前只有小手机主动私信会调 recordInteraction，用户在正常对话里
        // 说再多话关系也不动，关系系统实际只活了一半。
        val assistantId = snapshot.currentAssistant?.id
        if (relationshipRepository != null && !assistantId.isNullOrBlank()) {
            viewModelScope.launch(Dispatchers.IO) {
                runCatching { relationshipRepository.recordInteraction(assistantId) }
                    .onFailure { Logger.w("ChatVM", "记录关系互动失败: ${it.message}") }
            }
        }
    }

    // v1.105 拆分: ChatStateAccessor 实现 — 供各 Coordinator 读写 state
    override val snapshot: ChatUiState get() = _state.value

    override fun update(transform: (ChatUiState) -> ChatUiState) = _state.update(transform)

    override val messagesSnapshot: List<UIMessage> get() = _messages.value

    override fun updateMessages(transform: (List<UIMessage>) -> List<UIMessage>) = _messages.update(transform)

    override val coroutineScope: kotlinx.coroutines.CoroutineScope get() = viewModelScope

    // v1.105 阶段 1 拆分: 各职责域 Coordinator(无 state,持有依赖,通过 accessor 读写)
    private val imageGenCoordinator =
        ImageGenCoordinator(
            accessor = this,
            imageService = imageService,
            settings = settings,
            sessionRepository = sessionRepository,
            ocrManager = ocrManager,
            chatService = chatService,
            appContext = appContext,
            mediaGenerationManager = mediaGenerationManager,
        )
    private fun resolveAuditStateString(resourceId: Int, args: Array<out Any>): String {
        val locale = io.zer0.muse.util.AppLocales.parse(settings.getLanguageSync())
        val context = if (locale == null) {
            appContext
        } else {
            val configuration = android.content.res.Configuration(appContext.resources.configuration)
            configuration.setLocale(locale)
            appContext.createConfigurationContext(configuration)
        }
        return context.getString(resourceId, *args)
    }

    private val translationCoordinator: ChatTranslationCoordinator by lazy {
        ChatTranslationCoordinator(
            object : ChatTranslationCoordinator.Host {
                override val state get() = this@ChatViewModel._state
                override val messages get() = this@ChatViewModel._messages
                override val scope get() = viewModelScope
                override val appContext get() = this@ChatViewModel.appContext
                override val chatService get() = this@ChatViewModel.chatService
                override val sessionRepository get() = this@ChatViewModel.sessionRepository
                override fun displayedSessionId() = this@ChatViewModel.displayedSessionId()
                override fun updateMessages(transform: (List<UIMessage>) -> List<UIMessage>) = this@ChatViewModel.updateMessages(transform)
                override fun classifyErrorType(message: String, throwable: Throwable?) =
                    this@ChatViewModel.classifyErrorType(message, throwable)
                override fun invalidateSessionCache(sessionId: String) {
                    this@ChatViewModel.sessionMemoryCache.remove(sessionId)
                }
            },
        )
    }

    private val exportCoordinator =
        ChatExportCoordinator(
            accessor = this,
            settings = settings,
            sessionRepository = sessionRepository,
            auditLogger = auditLogger,
            localizeString = ::resolveAuditStateString,
        )
    private val audioCoordinator =
        ChatAudioCoordinator(
            accessor = this,
            ttsManager = ttsManager,
            settings = settings,
            context = appContext,
            sessionRepository = sessionRepository,
            voiceMessageStore = voiceMessageStore,
            voicePlaybackController = voicePlaybackController,
            onVoiceDraftChanged = { text -> persistDraftDebounced(text) },
        )

    // v1.x: 输入/草稿/待发送队列/输入历史 Controller
    private val inputController =
        ChatInputController(
            accessor = this,
            appContext = appContext,
            onEnqueueSend = { text, images, sid -> enqueueSend(text, images, sid) },
        )

    /** 输入草稿防抖落盘的 Job（每次输入取消上一次）。 */
    private var draftPersistJob: Job? = null

    // v1.x: 消息加载 Controller(初始分页/加载更多/计划恢复)
    private val messageController =
        ChatMessageController(
            accessor = this,
            sessionRepository = sessionRepository,
            skillExecutor = skillExecutor,
            treeState = _conversationTree,
            treeSnapshotStore = treeSnapshotStore,
            messagePageSize = MESSAGE_PAGE_SIZE,
        )
            .apply {
                localizeString = ::resolveAuditStateString
                // v2.6.7 修复（杀后台后回不到原位置）: 把滚动位置随会话 id 落盘，
                // 进程被杀后重建时 CherSessionController 会读回该位置。
                scrollPersister =
                    ChatMessageController.ScrollPositionPersister { sid, index, offset ->
                        resultOf { settings.saveChatScrollPosition(sid, index, offset) }
                            .onError { msg, _ -> Logger.w("ChatVM", "saveChatScrollPosition 失败: $msg") }
                    }
            }

    /**
     * 切换序号守卫。
     *
     * 只排本界面内连续发起的切换；写成实例字段而不是全局单例，
     * 否则一个界面实例的迟到切换会把另一个实例的切换判成过期。
     */
    private val switchGuard = io.zer0.muse.ui.chat.SessionSwitchGuard()

    // v1.x: 会话 CRUD Controller(rename/archive/delete/ignore-memory/fork)
    private val sessionController =
        ChatSessionController(
            accessor = this,
            sessionRepository = sessionRepository,
            sessionMemoryCache = sessionMemoryCache,
            browserManagerRegistry = browserManagerRegistry,
            bridge =
            object : SessionFlowBridge {
                override suspend fun refreshContext() = refreshContextInfo()

                override fun detachStreaming() = this@ChatViewModel.detachStreaming()

                override fun onForkError(throwable: Throwable) =
                    reportError(appContext.getString(R.string.err_chat_fork_failed, throwable.message ?: ""))

                // P0-5: 删除/归档会话时停止在途生成 + 写抑制(委托生成控制器,防"复活")
                override fun stopGenerationForSession(sessionId: String?) = generationController.stopGenerationForSession(sessionId)

                override fun suppressSessionWrites(sessionId: String?) = generationController.suppressSessionWrites(sessionId)
            },
            sessionDeps =
            SessionDeps(
                stateStore = stateStore,
                settings = settings,
                assistantRepository = assistantRepository,
                sessionPermissionStore = sessionPermissionStore,
                sessionManager = sessionManager,
                appContext = appContext,
                onStopTts = { stopTts() },
                onDisposeAsr = { disposeAsr() },
                onNotifySessionEnd = { notifySessionEndForCurrent() },
                currentSessionIdForApproval = { currentSessionIdForApproval() },
                globalActiveProviderId = { globalActiveProviderId },
                globalSelectedModelId = { globalSelectedModelId },
                onSend = { send() },
                messageController = messageController,
                chatGenerationManager = chatGenerationManager,
                onClearDelegation = {
                    delegationChainTracker.clear()
                    delegationPauseManager.clearAll()
                },
                onCancelPendingApprovals = { sid -> cancelPendingApprovalsForSession(sid) },
                treeSnapshotStore = treeSnapshotStore,
                restorePendingApprovalsForSession = { sid -> restorePendingApprovalsForSession(sid) },
                activeProviderForSession = { sid -> activeProviderForSession(sid) },
                selectedModelForSession = { sid -> selectedModelForSession(sid) },
                onSessionSwitched = { sid ->
                    lastSessionSwitchAt = System.currentTimeMillis()
                    lastSessionSwitchIdValue = sid
                    // v2.5.3 (P3-2): 切换会话时预加载配置快照，使旧会话回退到“当时配置”。
                    viewModelScope.launch {
                        val snapshot = sessionRepository.getConfigSnapshot(sid)
                        cacheSessionConfigSnapshot(sid, snapshot)
                    }
                },
                requeueOutboxForSession = { sid -> generationController.requeueOutboxForSession(sid) },
            ),
            switchGuard = switchGuard,
        )

    // v1.x: 聊天级设置 Controller(侧栏/绘图/工具模型/toast)
    private val settingsController =
        ChatSettingsController(
            accessor = this,
            settings = settings,
            appContext = appContext,
            selectionStore =
            object : SessionModelSelectionStore {
                override fun setProviderOverride(sessionId: String, providerId: String?) {
                    sessionProviderOverrides =
                        if (providerId == null) {
                            sessionProviderOverrides - sessionId
                        } else {
                            sessionProviderOverrides + (sessionId to providerId)
                        }
                }

                override fun setModelOverride(sessionId: String, modelId: String?) {
                    sessionModelOverrides =
                        if (modelId == null) {
                            sessionModelOverrides - sessionId
                        } else {
                            sessionModelOverrides + (sessionId to modelId)
                        }
                }
            },
        )

    // 工具审批回调结果存储(toolCallId → Deferred result),与 toolController/审批生命周期共享
    private val toolApprovalResults =
        java.util.concurrent.ConcurrentHashMap<
            String,
            kotlinx.coroutines.CompletableDeferred<ToolApprovalState>,
            >()

    // v1.x: 工具审批/权限 Controller(参考图/始终允许/本次运行放行/会话权限模式)
    private val toolController =
        ChatToolController(
            accessor = this,
            sessionPermissionStore = sessionPermissionStore,
            approvalResults = toolApprovalResults,
            toolConfigStore = toolConfigStore,
        )

    // v1.x: 媒体/产物 Controller(artifact 选中/关闭/观察)
    // v1.x: system prompt / 上下文 token 缓存容器(buildSystemPromptForStream 迁移前移)
    private val systemPromptCache = SystemPromptCache()
    private val mediaController =
        ChatMediaController(
            accessor = this,
            artifactRepository = artifactRepository,
            voiceState = voiceState,
            stateStore = stateStore,
            audioCoordinator = audioCoordinator,
            ttsManager = ttsManager,
            appContext = appContext,
            onError = { type, msg, rec -> addError(type, msg, rec) },
            onSend = { send() },
            onStop = { stop() },
            onUpdateInput = { text -> updateInput(text) },
            settings = settings,
        )
    private val documentCoordinator =
        ChatDocumentCoordinator(
            accessor = this,
            documentParser = documentParser,
            settings = settings,
        )

    // v1.105 阶段 2 拆分: 杂项 Coordinator(文件夹 / 搜索 / 收藏 / 管理页 CRUD)
    private val miscCoordinator =
        ChatMiscCoordinator(
            accessor = this,
            sessionRepository = sessionRepository,
            folderRepository = folderRepository,
            lorebookRepository = lorebookRepository,
            promptInjectionRepository = promptInjectionRepository,
            quickMessageRepository = quickMessageRepository,
            assistantRepository = assistantRepository,
            appContext = appContext,
        )

    // v0.45: 提取为字段,manualCompress 直接调用 transform 做手动压缩
    // v1.0.17: 注入 ConversationCompressor,启用分块并行 + 独立便宜模型
    private val conversationCompressor = io.zer0.muse.transformer.ConversationCompressor(chatService, settings)
    private val contextCompressTransformer = ContextCompressTransformer(chatService, conversationCompressor)

    private val transformerPipeline: TransformerPipeline by lazy { buildTransformerPipeline() }

    // v1.105 阶段 3 拆分: 流式辅助 Coordinator(detach / updateAssistant / 持久化 / 标签提取)
    private val streamCoordinator =
        ChatStreamCoordinator(
            accessor = this,
            sessionRepository = sessionRepository,
            memoryTicker = memoryTicker,
            settings = settings,
            appContext = appContext,
            notificationManager = notificationManager,
            assistantRepository = assistantRepository,
            visionBridge = visionBridge,
            toolRegistry = toolRegistry,
            skillRepository = skillRepository,
            idListJson = idListJson,
            lorebookRepository = lorebookRepository,
            promptInjectionRepository = promptInjectionRepository,
            transformerPipeline = transformerPipeline,
            checkpointReader = checkpointReader,
            hookRegistry = hookRegistry,
            toolConfigStore = toolConfigStore,
        )

    // v1.x: 生成控制 Controller(stop/launchStream/send/continue/retry)
    private val generationController =
        ChatGenerationController(
            deps =
            GenerationDeps(
                accessor = this,
                stateStore = stateStore,
                generationState = generationState,
                settings = settings,
                sessionRepository = sessionRepository,
                appContext = appContext,
                activityProfile = activityProfile,
                auditLogger = auditLogger,
                idListJson = idListJson,
                messageController = messageController,
                addError = { type, msg, recoverable -> addError(type, msg, recoverable) },
                updateMcpNotice = ::updateMcpNotice,
                generateImage = { prompt, sid -> generateImage(prompt, sid) },
                sessionMemoryCache = sessionMemoryCache,
                systemPromptCache = systemPromptCache,
                toolRegistry = toolRegistry,
                systemPromptAssembler = systemPromptAssembler,
                assistantRepository = assistantRepository,
                ragService = ragService,
                conversationService = conversationService,
                streamCoordinator = streamCoordinator,
                mcpRegistry = mcpRegistry,
                milestoneChecker = milestoneChecker,
                runToolLoop = { state -> runToolLoop(state) },
                persistInterruptedAssistant = { sid, msg, aid, dur -> persistInterruptedAssistant(sid, msg, aid, dur) },
                classifyErrorType = { msg, t -> classifyErrorType(msg, t) },
                transformerPipeline = transformerPipeline,
                memoryTicker = memoryTicker,
                refreshContextInfo = { refreshContextInfo() },
                triggerAutoCompress = { sid -> triggerAutoCompress(sid) },
                maybeAutoRoute = { text, assistantMessageId, sid ->
                    maybeAutoRoute(text, assistantMessageId, sid)
                },
                // v2.6.9: 主动消息反馈闭环 —— 用户一开口就告诉调度器，
                // 用于判断「这次回复是不是在回应某条主动消息」并回补额度。
                // 用 Koin 按需解析而不是构造参数：避免 ChatViewModel 与调度器互引，
                // 也避免未装配时不建。
                onUserSpoke = { sid ->
                    viewModelScope.launch {
                        runCatching {
                            org.koin.core.context.GlobalContext.get()
                                .get<io.zer0.muse.proactive.ProactiveScheduler>()
                                .onUserSpoke(sid)
                        }.onFailure { e ->
                            io.zer0.common.Logger.w("ChatViewModel", "主动消息反馈记录失败: ${e.message}")
                        }
                    }
                },
                onAutoVoiceBar = { assistantId, sid, messageId ->
                    maybeGenerateAutoVoiceBar(assistantId, sid, messageId)
                },
                onProactiveThoughtsExtracted = { assistantId, _, messageId, rawContent ->
                    persistExtractedProactiveThoughts(assistantId, messageId, rawContent)
                },
            ),
            accessor = this,
            chatGenerationManager = chatGenerationManager,
            sessionManager = sessionManager,
            settings = settings,
            notificationManager = notificationManager,
            onCancelAncillaryJobs = {
                imageGenCoordinator.cancelImageGeneration()
                translateJob?.cancel()
                translateJob = null
            },
            onCancelPendingApprovals = { sid -> cancelPendingApprovalsForSession(sid) },
            executionRegistry = executionRegistry,
        )

    // v1.134 P1-5: 任务卡 Coordinator(任务卡阶段/步骤/展开/重试/工具结果判定)
    private val taskCardCoordinator =
        ChatTaskCardCoordinator(
            accessor = this,
            toolRegistry = toolRegistry,
            localizeString = ::resolveAuditStateString,
        )
    private val routeGuard = io.zer0.muse.tools.ToolRouteExecutionGuard(toolRegistry)

    /**
     * v2.x 重构 S1: 工具循环体(runToolLoop + 内嵌 ToolLoopHost,原 1392 行)。
     * 本类自身作为 [ChatToolLoopHostBridge] 实现注入 —— 纯抽取,行为不变。
     */
    /**
     * v2.x 重构 S1: 工具循环体的宿主桥实现。
     *
     * runner 在 ui.chat 包内,读不到本类的 private 成员,这里用匿名对象把
     * 原 runToolLoop 直接引用的成员转发给它 —— 全部是**直接转发**,无逻辑。
     */
    @Suppress("TooManyFunctions", "LongParameterList")
    private val toolLoopHostBridge = object : io.zer0.muse.ui.chat.ChatToolLoopHostBridge {
        override val stateStore get() = this@ChatViewModel.stateStore
        override val generationState get() = this@ChatViewModel.generationState
        override val appContext get() = this@ChatViewModel.appContext
        override val settings get() = this@ChatViewModel.settings
        override val sessionRepository get() = this@ChatViewModel.sessionRepository
        override val chatService get() = this@ChatViewModel.chatService

        // 上下文溢出恢复：压一轮历史再重发（详见 ChatToolLoopRunner 的 recovery 分支）
        override val contextCompressTransformer get() = this@ChatViewModel.contextCompressTransformer
        override val sessionManager get() = this@ChatViewModel.sessionManager
        override val autonomousAccessibilityRuntime get() = this@ChatViewModel.autonomousAccessibilityRuntime
        override val notificationManager get() = this@ChatViewModel.notificationManager
        override val conversationService get() = this@ChatViewModel.conversationService
        override val messageCommit get() = this@ChatViewModel.messageCommit
        override val artifactRepository get() = this@ChatViewModel.artifactRepository
        override val chatGenerationManager get() = this@ChatViewModel.chatGenerationManager
        override val sessionPermissionStore get() = this@ChatViewModel.sessionPermissionStore
        override val toolOrchestrator get() = this@ChatViewModel.toolOrchestrator
        override val generationController get() = this@ChatViewModel.generationController
        override val taskCardCoordinator get() = this@ChatViewModel.taskCardCoordinator
        override val messageController get() = this@ChatViewModel.messageController
        override val coroutineScope get() = this@ChatViewModel.viewModelScope
        override val accessor: io.zer0.muse.ui.chat.ChatStateAccessor get() = this@ChatViewModel

        override fun addError(type: ChatErrorType, message: String, isRecoverable: Boolean) =
            this@ChatViewModel.addError(type, message, isRecoverable)
        override fun classifyErrorType(message: String, throwable: Throwable?) = this@ChatViewModel.classifyErrorType(message, throwable)
        override fun clearStreamingStateIfLatest(state: StreamRunState, finalPhase: ChatStreamPhase?) =
            this@ChatViewModel.clearStreamingStateIfLatest(state, finalPhase ?: ChatStreamPhase.IDLE)
        override fun collectStickyToolNames(history: List<UIMessage>) = this@ChatViewModel.collectStickyToolNames(history)
        override fun currentSessionIdForApproval() = this@ChatViewModel.currentSessionIdForApproval()
        override fun nextToolGenerationToken() = this@ChatViewModel.nextToolGenerationToken()
        override fun streamFlushIntervalMs(builderLength: Int) = ChatViewModel.streamFlushIntervalMs(builderLength)
        override fun canUseToolModelForRound(history: List<UIMessage>, toolModel: Model) =
            io.zer0.muse.ui.chat.canUseToolModelForRound(history, toolModel)
        override fun resumeOverlapToDrop(duplicateRemaining: String, delta: String) =
            io.zer0.muse.ui.chat.resumeOverlapToDrop(duplicateRemaining, delta)
        override fun shouldReplaceOnResumeRewrite(duplicateTotal: Int, consumedChars: Int, minOverlap: Int) =
            io.zer0.muse.ui.chat.shouldReplaceOnResumeRewrite(duplicateTotal, consumedChars, minOverlap)
        override fun shouldReplaceOnResumeSupersede(original: String?, attemptText: String?, currentContent: String) =
            io.zer0.muse.ui.chat.shouldReplaceOnResumeSupersede(original, attemptText, currentContent)
        override suspend fun persistCheckpointAndReleaseOutbox(
            state: StreamRunState,
            sessionId: String,
            userMessageId: String,
            assistantMessageId: String,
            content: String,
            createdAt: Long,
        ) = this@ChatViewModel.persistCheckpointAndReleaseOutbox(
            state,
            sessionId,
            userMessageId,
            assistantMessageId,
            content,
            createdAt,
        )
        override suspend fun persistCurrentAssistant(sessionId: String, assistantId: Uuid, msg: UIMessage?) =
            this@ChatViewModel.persistCurrentAssistant(sessionId, assistantId, msg)
        override suspend fun persistToolMessageMedia(sessionId: String?, assistantId: Uuid) =
            this@ChatViewModel.persistToolMessageMedia(sessionId, assistantId)
        override suspend fun recordConversationShadow(event: ConversationEventDraft) = this@ChatViewModel.recordConversationShadow(event)
        override suspend fun requestToolApprovalForSession(
            sessionId: String,
            toolName: String,
            toolCallId: String,
            argsPreview: String,
            args: Map<String, Any?>,
        ) = this@ChatViewModel.requestToolApprovalForSession(
            sessionId,
            toolName,
            toolCallId,
            argsPreview,
            args,
        )
        override fun updateAssistant(
            id: Uuid,
            content: String,
            reasoning: String?,
            imageBase64List: List<String>?,
            imageUrls: List<String>?,
            isStreaming: Boolean,
        ) = this@ChatViewModel.updateAssistant(
            id = id,
            content = content,
            reasoning = reasoning,
            imageBase64List = imageBase64List,
            imageUrls = imageUrls,
            isStreaming = isStreaming,
        )
        override suspend fun updateAssistantWithVisualTransform(
            assistantId: Uuid,
            content: String,
            reasoning: String?,
            isStreaming: Boolean,
        ) = this@ChatViewModel.updateAssistantWithVisualTransform(assistantId, content, reasoning, isStreaming)
        override suspend fun updateContextTokenCount() = this@ChatViewModel.updateContextTokenCount()
        override suspend fun waitForNetworkRecovery(timeoutMs: Long) = this@ChatViewModel.waitForNetworkRecovery(timeoutMs)
    }

    private val toolLoopRunner = io.zer0.muse.ui.chat.ChatToolLoopRunner(host = toolLoopHostBridge)

    /**
     * v2.x 重构 S2: 压缩编排的宿主桥实现 —— 把 VM 的私有成员转发给
     * ChatCompressionCoordinator,全部直接转发,无逻辑。
     */
    @Suppress("TooManyFunctions")
    private val compressionHostBridge = object : io.zer0.muse.ui.chat.ChatCompressionHostBridge {
        override val stateStore get() = this@ChatViewModel.stateStore
        override val appContext get() = this@ChatViewModel.appContext
        override val settings get() = this@ChatViewModel.settings
        override val sessionRepository get() = this@ChatViewModel.sessionRepository
        override val checkpointReader get() = this@ChatViewModel.checkpointReader
        override val contextCompressTransformer get() = this@ChatViewModel.contextCompressTransformer
        override val memoryTicker get() = this@ChatViewModel.memoryTicker
        override val coroutineScope get() = this@ChatViewModel.viewModelScope
        override var checkpointCoveredSessionId: String?
            get() = this@ChatViewModel.checkpointCoveredSessionId
            set(value) {
                this@ChatViewModel.checkpointCoveredSessionId = value
            }
        override var checkpointCoveredIds: Set<String>
            get() = this@ChatViewModel.checkpointCoveredIds
            set(value) {
                this@ChatViewModel.checkpointCoveredIds = value
            }

        override fun displayedSessionId() = this@ChatViewModel.displayedSessionId()
        override fun reportError(message: String) = this@ChatViewModel.reportError(message)
        override fun shouldAutoCompress(currentTokens: Int, maxTokens: Int) = ChatViewModel.shouldAutoCompress(currentTokens, maxTokens)
        override suspend fun updateContextTokenCount() = this@ChatViewModel.updateContextTokenCount()
        override suspend fun refreshCheckpointCoveredIds(sessionId: String) = this@ChatViewModel.refreshCheckpointCoveredIds(sessionId)
        override suspend fun refreshContextInfo() = this@ChatViewModel.refreshContextInfo()
        override fun newlyCoveredCount(messages: List<UIMessage>, coveredIds: Set<String>, previousBoundaryId: String?) =
            ChatViewModel.newlyCoveredCountStatic(messages, coveredIds, previousBoundaryId)
    }

    private val compressionCoordinator = io.zer0.muse.ui.chat.ChatCompressionCoordinator(host = compressionHostBridge)
    /**
     * v2.x 重构 S4: 工具审批的宿主桥实现 —— 转发 VM 的私有成员,无逻辑。
     */
    /**
     * v2.x 重构 S4/S5: 工具审批与恢复的宿主桥实现 —— 转发 VM 的私有成员,无逻辑。
     */
    private val toolApprovalHostBridge = object : io.zer0.muse.ui.chat.ChatToolApprovalHostBridge {
        override val stateStore get() = this@ChatViewModel.stateStore
        override val stateAccessor: io.zer0.muse.ui.chat.ChatStateAccessor get() = this@ChatViewModel
        override val appContext get() = this@ChatViewModel.appContext
        override val settings get() = this@ChatViewModel.settings
        override val sessionPermissionStore get() = this@ChatViewModel.sessionPermissionStore
        override val toolConfigStore get() = this@ChatViewModel.toolConfigStore
        override val toolRegistry get() = this@ChatViewModel.toolRegistry
        override val autonomousAccessibilityRuntime get() = this@ChatViewModel.autonomousAccessibilityRuntime
        override val notificationManager get() = this@ChatViewModel.notificationManager
        override val sessionManager get() = this@ChatViewModel.sessionManager
        override val skillRepository get() = this@ChatViewModel.skillRepository
        override val idListJson get() = this@ChatViewModel.idListJson
        override val coroutineScope get() = this@ChatViewModel.viewModelScope
        override val toolApprovalResults get() = this@ChatViewModel.toolApprovalResults
        override val toolApprovalSessions get() = this@ChatViewModel.toolApprovalSessions
        override val pendingToolApprovalRecords get() = this@ChatViewModel.pendingToolApprovalRecords
        override val approvalTimeoutPaused get() = this@ChatViewModel.approvalTimeoutPaused
        override val appInForeground get() = this@ChatViewModel.appForegroundFlow.value
        override fun addError(type: ChatErrorType, message: String, isRecoverable: Boolean) =
            this@ChatViewModel.addError(type, message, isRecoverable)
        override fun isToolResultSuccess(result: String) = this@ChatViewModel.isToolResultSuccess(result)
        override fun launchStream(assistantId: kotlin.uuid.Uuid, sessionId: String, isNewBranch: Boolean) =
            this@ChatViewModel.launchStream(assistantId, sessionId, isNewBranch)
        override fun currentSessionIdForApproval() = this@ChatViewModel.currentSessionIdForApproval()
        override val skillExecutor get() = this@ChatViewModel.skillExecutor
        override val routeGuard get() = this@ChatViewModel.routeGuard
        override val sessionRepository get() = this@ChatViewModel.sessionRepository
        override suspend fun recheckApprovalForResume(chatId: String, pending: PendingToolCallStore.PendingToolCall) =
            this@ChatViewModel.recheckApprovalForResume(chatId, pending)
    }

    private val toolApprovalCoordinator = io.zer0.muse.ui.chat.ChatToolApprovalCoordinator(host = toolApprovalHostBridge) {
        org.koin.java.KoinJavaComponent.getOrNull<io.zer0.muse.data.plugin.market.PluginMarketToolGateway>(
            io.zer0.muse.data.plugin.market.PluginMarketToolGateway::class.java,
        )
    }

    private val toolResumeCoordinator = io.zer0.muse.ui.chat.ChatToolResumeCoordinator(host = toolApprovalHostBridge)

    init {
        /**
         * A previous process may die after reserving a run but before the final
         * result callback. Release that stale reservation only if the persisted
         * task is no longer the confirmed one.
         */
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                val sessionId = effectiveChatSessionId(_state.value) ?: return@launch
                (autonomousAccessibilityRuntime as? PersistentAutonomousAccessibilityRuntime)
                    ?.pruneGrantIfTaskChanged(sessionId)
            }.onFailure {
                Logger.w("ChatVM", "清理自主无障碍任务授权失败: ${it.message}")
            }
        }
    }

    /**
     * Transformer 管道。会话摘要在上下文压缩后加入,不会被二次压缩或写入历史消息。
     * - TemplateTransformer 接管 Assistant.messageTemplate 的 {{var}} 替换
     * - Assistant 配置通过 [TransformContext.extras] 注入,各 Transformer 自行读取
     * - Phase 8.5: LorebookTransformer(关键词触发) + PromptInjectionTransformer(模式开关)
     */
    private fun buildTransformerPipeline(): TransformerPipeline {
        val builder = TransformerPipeline.Builder()
            .add(LorebookTransformer(lorebookRepository))
            .add(PromptInjectionTransformer())
            .add(TemplateTransformer(appContext))
            .add(io.zer0.muse.transformer.RegexMessageTransformer())
            .add(ThinkTagTransformer())
            .add(io.zer0.muse.transformer.MoodTagTransformer())
            .add(contextCompressTransformer)
        conversationSummaryManager?.let { manager ->
            builder.add(ConversationMemoryInjectionTransformer(manager, memoryRuntime))
        }
        return builder.build()
    }

    /** Phase 8.5 修复: 首次会话初始化标记,防止 observeSessions 竞态重复创建会话。 */
    @Volatile
    private var initializing: Boolean = false

    /** 当前翻译任务(P5-F)。 */
    private var translateJob: Job? = null

    init {
        // P2-03: 通知栏「停止」→ 停掉当前生成。
        // 通知层只发信号、不直接取消协程：取消必须由持有它的这一层做，
        // 否则会出现"通知没了但任务还在跑"。
        viewModelScope.launch {
            io.zer0.muse.notification.TaskStageControl.stopRequests.collect { stop() }
        }
        // 上下文占用供 get_token_usage 自查：工具层看不到 ChatUiState，
        // 这里把读取入口绑到本 ViewModel 的实时 state（进程级单例，绑定一次即可）。
        io.zer0.muse.ui.chat.ContextOccupancyProbe.bind {
            val snapshot = _state.value
            snapshot.contextTokenCount to snapshot.contextMaxTokens
        }
        // B2-04: 子代理遇到需审批工具时,复用主会话的审批卡
        toolApprovalRouter.delegate = this
        // 监听配置变化,刷新 isConfigured 标志
        // v1.22: 本地不再硬编码模型列表,isConfigured 只要有激活 Provider 即为 true。
        // 若激活 Provider 没有模型,自动触发上游 /models 拉取。
        // 真正缺凭证时由 chatService 发送抛错,通过 state.error 提示用户。
        viewModelScope.launch {
            settings.providerConfigFlow.collect { config ->
                _state.update {
                    it.copy(
                        isConfigured = config != null,
                    )
                }
                // 自动拉取:激活 Provider 已配置 apiKey 但 models 为空
                if (config != null && config.models.isEmpty() && config.apiKey.isNotBlank()) {
                    refreshModels(config.id)
                }
            }
        }
        // 阶段 5: 观察全部 Provider / 激活 Provider / 选中模型(底部切换面板用)
        viewModelScope.launch {
            settings.providersFlow.collect { providers ->
                _state.update { it.copy(providers = providers) }
            }
        }
        viewModelScope.launch {
            settings.activeProviderIdFlow.collect { id ->
                globalActiveProviderId = id
                _state.update { state ->
                    state.copy(activeProviderId = activeProviderForSession(displayedSessionId(state)))
                }
            }
        }
        viewModelScope.launch {
            settings.selectedModelIdFlow.collect { modelId ->
                globalSelectedModelId = modelId
                _state.update { state ->
                    state.copy(selectedModelId = selectedModelForSession(displayedSessionId(state)))
                }
            }
        }
        viewModelScope.launch {
            settings.sessionModelOverridesFlow.collect { overrides ->
                sessionModelOverrides = overrides
                _state.update { state ->
                    state.copy(selectedModelId = selectedModelForSession(displayedSessionId(state)))
                }
            }
        }
        viewModelScope.launch {
            settings.sessionProviderOverridesFlow.collect { overrides ->
                sessionProviderOverrides = overrides
                _state.update { state ->
                    state.copy(activeProviderId = activeProviderForSession(displayedSessionId(state)))
                }
            }
        }
        // v1.60-A: 收集工具模型 id(工具调用轮次使用)
        viewModelScope.launch {
            settings.toolModelIdFlow.collect { modelId ->
                _state.update { it.copy(toolModelId = modelId) }
            }
        }
        // v1.0.47: Token 估算开关
        viewModelScope.launch {
            settings.tokenEstimateEnabledFlow.collect { enabled ->
                _state.update { it.copy(tokenEstimateEnabled = enabled) }
            }
        }
        // v1.0.47 P5-2: 长文本粘贴转文件开关 + 阈值
        viewModelScope.launch {
            settings.pasteAsFileEnabledFlow.collect { enabled ->
                _state.update { it.copy(pasteAsFileEnabled = enabled) }
            }
        }
        viewModelScope.launch {
            settings.pasteAsFileThresholdFlow.collect { threshold ->
                _state.update { it.copy(pasteAsFileThreshold = threshold) }
            }
        }
        // 观察会话列表(侧栏用)
        viewModelScope.launch {
            try {
                sessionRepository.observeSessions().collect { sessions ->
                    _state.update { it.copy(sessions = sessions, isSessionsLoading = false, sessionsError = null) }
                    // 会话缓存的自我纠正：会话表就是事实来源，
                    // 表里已经没有的会话，缓存里那份消息副本必须一起丢。
                    // 单靠删除路径各自记得 remove 是不够的——「清除全部聊天」这类
                    // 不走 deleteSession 的路径以前就没记得（见 SessionArtifactCleanup）。
                    val dropped = sessionMemoryCache.pruneAbsent(sessions.map { it.id })
                    if (dropped > 0) {
                        Logger.i("ChatVM", "会话缓存丢弃 $dropped 个已不存在的会话副本")
                    }
                    // 首次加载:无会话则新建,有则切换到最近一个
                    // Phase 8.5 修复: 用 initializing flag 防止 observeSessions 在 createNewSession
                    // 异步设置 currentSessionId 前再次发射时重复创建多个会话
                    if (_state.value.currentSessionId == null && !initializing) {
                        initializing = true
                        // R-UI-02: 进程恢复优先还原用户离开时查看的会话,而非最近活跃会话。
                        val viewedId = resultOf { settings.getViewedSessionId() }.getOrNull()
                        val target = sessions.firstOrNull { it.id == viewedId } ?: sessions.firstOrNull()
                        if (target != null) {
                            switchSession(target.id)
                        } else {
                            createNewSession()
                        }
                    }
                }
            } catch (t: Throwable) {
                // v1.x: 协程取消必须重抛,不能当成"加载失败"展示(否则显示
                // "请求失败: Job was cancelled"且协程死亡后错误永远挂着)
                if (t is kotlinx.coroutines.CancellationException) throw t
                Logger.e("ChatVM", "observeSessions failed", t)
                _state.update {
                    it.copy(
                        isSessionsLoading = false,
                        sessionsError =
                        appContext.getString(
                            R.string.err_chat_request_failed,
                            t.message ?: appContext.getString(R.string.err_chat_unknown),
                        ),
                    )
                }
            }
        }
        // v0.45: 观察已归档会话(归档 FilterCard 用)
        loadArchivedSessions()
        // Phase 8.2: 观察 Assistant 列表(侧栏选择器用)
        viewModelScope.launch {
            assistantRepository.observeAll.collect { list ->
                _state.update { state ->
                    val currentId = state.currentAssistant?.id
                    val refreshedCurrent =
                        currentId?.let { id ->
                            list.firstOrNull { assistant -> assistant.id == id }
                        } ?: state.currentAssistant
                    state.copy(
                        assistants = list,
                        isAssistantsLoading = false,
                        // 助手详情页直接写 Room 后,同步刷新当前聊天快照;
                        // 否则 prompt、工具、Skill、KB、模型等改动要切换会话后才生效。
                        currentAssistant = refreshedCurrent,
                    )
                }
            }
        }
        // Phase 8.3: 观察跨会话收藏消息(收藏面板用)
        loadFavorites()
        // v1.104 U7: 观察已命名的收藏分组标签(供 FavoritesScreen 顶部 FilterChip 渲染)
        viewModelScope.launch {
            sessionRepository.observeAllFavoriteTags().collect { tags ->
                _state.update { it.copy(favoriteTags = tags) }
            }
        }
        // Phase 8.4: 观察 Web 搜索配置(同步 webSearchEnabled / webSearchConfig)
        viewModelScope.launch {
            settings.webSearchConfigFlow.collect { cfg ->
                _state.update {
                    it.copy(
                        webSearchConfig = cfg,
                        // 本地模式由 web_search 工具处理；原生模式由 Provider 原生工具处理，两者互斥。
                        webSearchEnabled = cfg.enabled && cfg.mode != io.zer0.muse.web.WebSearchMode.OFF,
                    )
                }
            }
        }
        // v0.34: 观察图片生成默认参数配置
        viewModelScope.launch {
            settings.imageGenConfigFlow.collect { cfg ->
                _state.update {
                    it.copy(
                        imageGenParams =
                        io.zer0.ai.image.ImageGenParams(
                            model = cfg.modelId,
                            size = cfg.size,
                            quality = cfg.quality,
                            style = cfg.style,
                            responseFormat = cfg.responseFormat,
                            n = cfg.n,
                        ),
                    )
                }
            }
        }
        // Phase 8.5: 观察当前 Assistant 绑定的快捷消息
        // 用 flatMapLatest 在 currentAssistant 变化时自动切到新 Assistant 的快捷消息流
        viewModelScope.launch {
            _state
                .map { it.currentAssistant }
                .distinctUntilChanged()
                .flatMapLatest { assistant ->
                    val assistantId = assistant?.id ?: "default"
                    val boundIds = assistant?.let { parseIdList(it.quickMessageIdsJson) }.orEmpty()
                    quickMessageRepository.observeForAssistant(assistantId, boundIds)
                }
                .collect { list ->
                    _state.update { it.copy(quickMessages = list) }
                }
        }
        // v1.97 (P1-1): Lorebook / PromptInjection / allQuickMessages 改为懒加载
        // (refreshLorebooks / refreshPromptInjections / refreshAllQuickMessages),
        // 由 LorebookScreen / PromptInjectionScreen / QuickMessageScreen 进入时触发。
        // 这三项只在管理页使用,不在聊天主流程读取,无需常驻 Flow 收集器。
        // AssistantDetailPages 已用 rememberFlowList 独立收集,不依赖 ChatViewModel state。

        // v1.58: 订阅 Prompt 模板列表
        viewModelScope.launch {
            settings.promptTemplatesFlow.collect { templates ->
                _state.update { it.copy(promptTemplates = templates) }
            }
        }
        // Phase 9.1 (M13): 观察文件夹列表(Drawer 分组渲染用)
        viewModelScope.launch {
            folderRepository.observeAll().collect { folders ->
                _state.update { it.copy(folders = folders) }
            }
        }
        // Phase 9.3 (M2): 观察 ASR 配置(SYSTEM/DashScope/Step)
        // 跟随供应商开启时在状态里落解析后的连接参数,是否可用校验与建连都读这一份
        viewModelScope.launch {
            combine(settings.asrConfigFlow, settings.providersFlow) { cfg, providers ->
                val resolved = SpeechProviderResolver.resolveAsr(cfg, providers)
                if (resolved.isProviderFallback) {
                    Logger.w(
                        "ChatViewModel",
                        "ASR 跟随供应商配置失败,回退手动配置: ${resolved.fallbackReason}" +
                            "(providerId=${cfg.providerId}, modelId=${cfg.modelId})",
                    )
                }
                cfg.withResolvedEndpoint(resolved)
            }.collect { cfg ->
                _state.update { it.copy(asrConfig = cfg) }
            }
        }
        // v0.31: 订阅聊天行为偏好(MessageBubble/ChatScreen/InputBar 据此控制渲染与交互)
        viewModelScope.launch {
            settings.chatPreferencesFlow.collect { prefs ->
                _state.update { it.copy(chatPreferences = prefs) }
            }
        }
        // v1.97 (P1-1): shareTemplate 改为 exportSessionAsMarkdown 内 first() 加载,
        // 不再常驻 Flow 收集器(只在导出时用一次)。
        // v0.33: 订阅媒体配置(TTS / 录音采样率等)
        viewModelScope.launch {
            settings.mediaConfigFlow.collect { cfg ->
                _state.update { it.copy(mediaConfig = cfg) }
            }
        }
        // v1.25: 订阅多 Agent 协作配置(团队列表与总开关)
        viewModelScope.launch {
            settings.multiAgentConfigFlow.collect { cfg ->
                _state.update { it.copy(multiAgentConfig = cfg) }
            }
        }
        // v1.43: 监听应用级生成状态。切页后新 ViewModel 创建时,若同一会话仍在后台生成,
        // 自动把 isStreaming 置 true,UI 会显示停止按钮并继续观察消息流。
        // 使用按 sessionId 的完整快照,避免另一个会话成为“最近任务”后遮蔽当前会话状态。
        viewModelScope.launch {
            chatGenerationManager.activeGenerations.collect { generations ->
                val state = _state.value
                val currentSessionId = if (state.isAgentMode) state.agentSessionId else state.currentSessionId
                val streaming = currentSessionId != null && currentSessionId in generations
                _state.update { current ->
                    if (current.isStreaming == streaming) {
                        current
                    } else {
                        current.copy(
                            isStreaming = streaming,
                            isWaitingFirstToken = if (streaming) current.isWaitingFirstToken else false,
                        )
                    }
                }
            }
        }
        // v1.0.4: 收集视觉辅助分析进度,驱动 UI 显示"正在分析图片 2/4…"
        viewModelScope.launch {
            visionBridge.progressFlow.collect { progress ->
                _state.update {
                    it.copy(visionProgress = if (progress.isActive) progress else null)
                }
            }
        }
        // Phase 8.7: 注册 TTS 状态回调,驱动 isSpeaking / speakingMessageId
        // 回调来自后台线程(UtteranceProgressListener),用 update 保证线程安全
        ttsManager.onStateChange = { utteranceId, isSpeaking ->
            _state.update {
                it.copy(
                    isSpeaking = isSpeaking,
                    speakingMessageId =
                    utteranceId?.let { id ->
                        runCatching { Uuid.parse(id) }.getOrNull()
                    },
                )
            }
        }
        // v2.3: 订阅任务模型路由配置
        viewModelScope.launch {
            settings.taskRoutingConfigFlow.collect { config ->
                _state.update { it.copy(taskRoutingEnabled = config.enabled) }
            }
        }
        // Phase 10.3: 启动时检查 FTS 索引一致性,不一致则后台 rebuild
        // - v8→v9 迁移后 messages_fts 为空,首次启动会全量索引历史消息
        // - ngram 转换是 CPU 密集,放 IO 线程;不阻塞 UI(万级消息约数百毫秒)
        // - 失败静默(只记日志),不影响主流程
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                // H-01 修复: ensureFtsIndexConsistent 是 suspend,改用 resultOf 避免吞没 CancellationException
                resultOf { sessionRepository.ensureFtsIndexConsistent() }
                    .onError { msg, t -> Logger.w("ChatVM", "FTS ensureFtsIndexConsistent failed: $msg") }
            }
        }
        // v5: 消息发送队列消费者 — 串行处理,支持自动重试
        // v1.136 修复:Agent 模式与任务模式会话完全隔离,消费者按 isAgentMode 取当前会话 id,
        // 避免 Agent 页面的消息因 currentSessionId 指向任务会话而被跳过(导致只显示输入中动画)。
        // 审计修复 (用户反馈): 消费者协程必须永不死亡。原实现 for 循环无外层 try/catch,
        // 任一轮处理抛未捕获异常(非 Exception 类型,或 launchStream/_state.update 抛出)
        // 都会杀死消费者 → sendChannel 再无消费者 → capacity=8 很快满 →
        // 所有发送报"队列已满"、消息发不出去(用户以为连不上)、切会话逻辑也卡死。
        // 修复: 外层 while 包 try/catch,异常时记录并重启消费(协程不退出);
        // 每轮处理再包 try/catch,单条消息失败不杀循环。
        viewModelScope.launch {
            while (isActive) {
                try {
                    for (req in sendChannel) {
                        try {
                            generationController.consumeSendRequest(req)
                        } catch (e: kotlin.coroutines.cancellation.CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            // 单条消息处理失败:回滚乐观更新 + 删除 outbox,继续下一轮。
                            // 不回滚会出现“当前页看得到、重进后消失”的幽灵消息。
                            Logger.e("ChatVM", "消费发送请求失败(msg=${req.userMessage.content.take(30)}): ${e.message}", e)
                            generationController.rollbackOptimisticSend(req)
                            runCatching { sessionRepository.deleteOutbox(req.outboxId) }
                            _state.update { it.copy(isStreaming = false, isWaitingFirstToken = false) }
                        }
                    }
                } catch (e: kotlin.coroutines.cancellation.CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    // 消费者被非预期异常打断:记录后继续消费(循环重启)
                    Logger.e("ChatVM", "发送队列消费者异常,重启消费: ${e.message}", e)
                }
            }
        }

        // P2-23: 媒体生成工具(generate_image / generate_video / generate_qr_code)已在 App 启动时
        // 由 MediaGenToolsRegistrar 注册进 ToolRegistry(定时任务/群聊/子代理同样可调用),
        // 不再需要在这里注册。此处只安装"结果投递宿主" —— 把生成结果写回当前助手消息,
        // 等价于原 registerMediaTools() 之后 execGenerateImage/Video/QrCode 里与 UI 耦合的部分。
        // 每个 provider/回调与旧实现的对应关系见 ChatMediaGenHost 各构造参数注释。
        mediaGenTools?.installHost(
            ChatMediaGenHost(
                accessor = this,
                sessionRepository = sessionRepository,
                streamCoordinator = streamCoordinator,
                appContext = appContext,
                // 旧 exec* 锚定的 toolAssistantId(生成开始前确定目标助手消息;每轮 streamRound 同步更新)
                toolAssistantIdProvider = { toolAssistantId },
                // 旧 exec* 的 activeToolSessionId ?: currentSessionIdForApproval():
                // 既用于 isToolSessionDisplayed() 判断显示焦点,也用于媒体落库的会话 id
                toolSessionIdProvider = { activeToolSessionId ?: currentSessionIdForApproval() },
                // 旧 exec* 入口捕获、写媒体前校验的 toolGenerationToken(A-13 代际令牌)
                generationTokenProvider = { toolGenerationToken },
                // 旧 exec* 里的 updateAssistant(assistantId, content, isStreaming = true)
                updateAssistant = { id, content -> updateAssistant(id, content, isStreaming = true) },
                // 旧 exec* 的 persistToolMessageMedia(S-01: 含媒体消息立即落盘)
                persistMediaMessage = { sessionId, id -> persistToolMessageMedia(sessionId, id) },
                // 旧 exec* 的 toolMediaMessages.add(C-17: 登记本代媒体消息供收尾兜底落盘)
                registerMediaMessage = { id -> toolMediaMessages.add(id) },
            ),
        )
        // v1.201: 订阅委派链路 + 暂停请求,同步到 UiState
        viewModelScope.launch {
            delegationChainTracker.chains.collect { all ->
                val roots =
                    all.values
                        .filter { it.parentRequestId == null }
                        .sortedBy { it.startedAt }
                _state.update { it.copy(delegationChain = roots) }
            }
        }
        viewModelScope.launch {
            delegationPauseManager.activePauses.collect { pauses ->
                _state.update { it.copy(activePauseRequest = pauses.values.firstOrNull()) }
            }
        }

        // v1.202: 订阅非阻塞委派结果回灌 —— 后台子 agent 完成后,把结果作为 interlude
        // 消息追加到当前会话,让用户看到子 agent 的工作产出。
        // 注意:consumeCompleted 会消费并清除,所以每次 emit 都要拉取当前会话的待回灌列表。
        viewModelScope.launch {
            deferredResultStore.completedTasks.collect { _ ->
                val sessionId = currentSessionIdForApproval() ?: return@collect
                val tasks = deferredResultStore.consumeCompleted(sessionId)
                if (tasks.isEmpty()) return@collect
                // 把每个完成的子 agent 结果作为一条 ASSISTANT interlude 消息追加到当前会话
                val interludes =
                    tasks.map { task ->
                        val prefix = task.label?.let { "[$it] " } ?: ""
                        val content =
                            if (task.status == io.zer0.muse.tools.DeferredResultStore.TaskStatus.RESOLVED) {
                                prefix + resolveAuditStateString(R.string.code_more_subagent_completed, arrayOf(task.result.toString()))
                            } else {
                                prefix + resolveAuditStateString(R.string.code_more_subagent_failed, arrayOf(task.error.toString()))
                            }
                        UIMessage(role = MessageRole.ASSISTANT, content = content)
                    }
                updateMessages { it + interludes }
                // 同步持久化到 DB,确保切页/重启后仍可恢复
                for (msg in interludes) {
                    try {
                        sessionRepository.appendMessage(sessionId, msg)
                    } catch (e: Exception) {
                        Logger.w("ChatVM", "interlude appendMessage 失败", e)
                    }
                }
                // A-10: 消费未归属子任务结果并降级注入当前活跃会话。
                // 业务原因:subagent_task 可由 LLM 省略 parent_session_id,导致结果以空串 key 存入
                // DeferredResultStore,无法被上方按 session id 的 consumeCompleted 命中而静默丢失。
                // 此处主动拉取未归属结果,降级注入当前会话保证用户可见结果;
                // 降级必须记 ERROR 日志说明根因(LLM 未传 parent_session_id),便于后续定位。
                val unowned = deferredResultStore.consumeUnowned()
                if (unowned.isNotEmpty()) {
                    Logger.e(
                        "ChatVM",
                        "A-10: 检测到 ${unowned.size} 个未归属子任务结果(parent_session_id 缺失)," +
                            "降级注入当前会话 sessionId=$sessionId,请排查 subagent_task 调用是否遗漏 parent_session_id 参数",
                    )
                    val unownedInterludes =
                        unowned.map { task ->
                            val prefix = task.label?.let { "[$it] " } ?: ""
                            val content =
                                if (task.status == io.zer0.muse.tools.DeferredResultStore.TaskStatus.RESOLVED) {
                                    prefix + resolveAuditStateString(R.string.code_more_subagent_completed, arrayOf(task.result.toString()))
                                } else {
                                    prefix + resolveAuditStateString(R.string.code_more_subagent_failed, arrayOf(task.error.toString()))
                                }
                            UIMessage(role = MessageRole.ASSISTANT, content = content)
                        }
                    updateMessages { it + unownedInterludes }
                    for (msg in unownedInterludes) {
                        try {
                            sessionRepository.appendMessage(sessionId, msg)
                        } catch (e: Exception) {
                            Logger.w("ChatVM", "interlude(unowned) appendMessage 失败", e)
                        }
                    }
                }
            }
        }

        // v1.202: 订阅活跃子 agent 线程 + 待处理任务,同步到 UiState 供 SubagentTaskListCard 渲染
        // listActiveThreads 是普通 List(非 Flow),通过 deferredResultStore.tasks 的 StateFlow emit
        // 间接触发重组(任务状态变化时一并刷新线程列表快照)
        viewModelScope.launch {
            deferredResultStore.tasks.collect { tasksMap ->
                val sid = currentSessionIdForApproval()
                val activeThreads =
                    subagentThreadStore.listActiveThreads()
                        .filter { sid == null || it.parentSessionId == sid }
                        .filterNot { it.threadId in closedSubagentThreads }
                val pendingTasks =
                    tasksMap.values
                        .filter { it.status == io.zer0.muse.tools.DeferredResultStore.TaskStatus.PENDING }
                        .filter { sid == null || it.parentSessionId == sid }
                _state.update {
                    it.copy(
                        activeSubagentThreads = activeThreads,
                        pendingSubagentTasks = pendingTasks,
                    )
                }
            }
        }

        // v1.0.15: 恢复未完成的 outbox 消息(进程被杀后重启时)
        // 扫描 outbox 表,确保用户消息已持久化到 messages 表,然后删除 outbox 记录。
        // 用户打开对应会话时可看到消息并手动重发。
        viewModelScope.launch {
            val pending = resultOf { sessionRepository.getPendingOutbox() }.getOrNull()
            if (pending.isNullOrEmpty()) return@launch
            Logger.i("ChatVM", "outbox 恢复: ${pending.size} 条未完成消息")
            for (req in pending) {
                // 检查用户消息是否已持久化(消费端可能已 appendMessage 但进程在 launchStream 前被杀)
                val alreadySaved =
                    resultOf { sessionRepository.messageExists(req.sessionId, req.userMessageId) }
                        .getOrNull() ?: false
                // 若 checkpoint 已存在，说明生成已经真正启动过；不要把残留 outbox 再次投递，
                // 否则会与 checkpoint 恢复路径并行生成同一条 assistant 回复。
                val checkpointExists =
                    resultOf { sessionRepository.hasGenerationCheckpointForUserMessage(req.userMessageId) }
                        .getOrNull() ?: false
                if (checkpointExists) {
                    Logger.i("ChatVM", "outbox ${req.id} 已有 generation checkpoint，跳过重复恢复")
                    resultOf { sessionRepository.deleteOutbox(req.id) }
                        .onError { msg, _ -> Logger.w("ChatVM", "清理 checkpoint 对应 outbox 失败: $msg") }
                    continue
                }
                val images =
                    runCatching {
                        idListJson.decodeFromString<List<String>>(req.imageBase64Json)
                    }.getOrDefault(emptyList())
                val userMsgId =
                    runCatching { Uuid.parse(req.userMessageId) }.getOrElse {
                        Logger.w("ChatVM", "outbox userMessageId 非 UUID,回退随机 id: ${req.userMessageId}")
                        Uuid.random()
                    }
                val userMessage =
                    UIMessage(
                        id = userMsgId,
                        role = MessageRole.USER,
                        content = req.text,
                        imageBase64List = images,
                        createdAt = req.createdAt,
                    )
                if (!alreadySaved) {
                    resultOf {
                        // 复用 outbox 的 userMessageId + createdAt，避免恢复后排序漂移。
                        sessionRepository.appendMessage(req.sessionId, userMessage)
                    }.onError { msg, t ->
                        Logger.w("ChatVM", "outbox 恢复 appendMessage 失败: $msg", t)
                    }
                }
                // 用户消息已存在时不能直接删除：进程可能死在 appendMessage 与 launchStream 之间。
                // 重新投递同一条请求，由消费端启动生成成功后按原 outboxId 删除。
                // outbox 不保存路由字段，恢复时按最新任务路由配置重新判定一次。
                val recoveredFallbackModel = sessionModelOverrides[req.sessionId] ?: globalSelectedModelId
                val recoveredFallbackProvider = sessionProviderOverrides[req.sessionId] ?: globalActiveProviderId
                val recoveredRoute =
                    settings.recommendTaskRoute(
                        req.text,
                        recoveredFallbackModel,
                        recoveredFallbackProvider,
                    )
                val retry =
                    sendChannel.trySend(
                        SendRequest(
                            text = req.text,
                            images = images,
                            sessionId = req.sessionId,
                            userMessage = userMessage,
                            assistantMessageId = runCatching { Uuid.parse(req.assistantMessageId) }.getOrElse { Uuid.random() },
                            outboxId = req.id,
                            taskRouteSelection = recoveredRoute,
                        ),
                    )
                if (retry.isFailure) {
                    Logger.w("ChatVM", "outbox 恢复重新入队失败: ${req.id}")
                }
            }
        }
    }

    /** v1.201: 用户提交委派暂停决策。 */
    fun submitPauseDecision(requestId: String, response: io.zer0.muse.tools.DelegationPauseManager.PauseResponse) {
        delegationPauseManager.submitDecision(requestId, response)
    }

    /** v1.201: 用户取消进行中的委派。 */
    fun cancelDelegation(requestId: String) {
        delegationPauseManager.cancelDelegation(requestId)
    }

    /**
     * v1.202: 取消后台子 agent 任务。
     *
     * 通过 [DeferredResultStore.abort] 把任务标记为 ABORTED,
     * 后台 SkillExecutor 检查到状态变化后会停止推进。
     */
    fun cancelSubagentTask(taskId: String) {
        viewModelScope.launch {
            deferredResultStore.abort(taskId)
        }
    }

    /**
     * 关掉一个后台子 agent 线程。
     *
     * 和 [cancelSubagentTask] 不是一回事：那个中止的是「还没出结果的延迟任务」，
     * 这个了结的是「已经跑完但线程还开着」的会话。后者原来在界面上没有任何出口，
     * 线程一旦没收尾就会一直挂在任务卡里，用户只能看着它。
     *
     * 关闭后主动把它从状态里摘掉：线程列表只在 deferredResultStore 的任务变化时重算，
     * 关线程本身不产生任务事件，不摘的话卡片要等下一次别的事件才会消失。
     */
    fun closeSubagentThread(threadId: String) {
        viewModelScope.launch {
            // 先记账再落库：界面上这个线程已经结束了，后面的刷新不该再把它带回来。
            closedSubagentThreads.add(threadId)
            runCatching { subagentThreadStore.close(threadId) }
                .onFailure { e ->
                    io.zer0.common.Logger.w("ChatVM", "关闭子 agent 线程失败: ${e.message}")
                }
            _state.update { st ->
                st.copy(
                    activeSubagentThreads =
                    st.activeSubagentThreads.filterNot { it.threadId in closedSubagentThreads },
                )
            }
        }
    }

    /**
     * 审计修复 (用户反馈): 发送队列单条消息消费逻辑。
     * 从原消费者循环体内抽出,由外层永不死亡的 while 循环逐条调用。
     * 逻辑与原实现完全一致:会话切换跳过 + appendMessage 自动重试 + launchStream。
     */
    fun updateInput(text: String) = updateInput(text, imageBase64 = null)

    private fun updateInput(text: String, imageBase64: String?) {
        inputController.updateInput(text, imageBase64)
        persistDraftDebounced(text)
    }

    /**
     * 输入即草稿（防抖落盘）。
     *
     * 用户反馈：昨天没发出去的一段话，今天每次打开这个会话都会出现 —— 即使已经删掉了。
     * 原因：草稿只在「切走会话」时保存，而且**空输入直接跳过保存**，
     * 于是「删光输入框」这个动作从来没被写进库里，旧草稿每次都被 loadInputDraft 复活。
     *
     * 现在：输入变化就落盘（非空防抖 500ms，清空立即写），草稿始终等于用户最后看到的输入框内容。
     */
    /**
     * 发送成功后丢弃草稿。
     *
     * 必须先取消还在排队的防抖写：那段文字刚刚被提交，迟到的 debounce 会把它原样写回库里，
     * 下次进这个会话就看到"已经发出去的话又躺在输入框里"，再点一次就是重复发送。
     */
    private fun clearInputDraft(sessionId: String) {
        val previous = draftPersistJob
        previous?.cancel()
        draftPersistJob = viewModelScope.launch(Dispatchers.IO) {
            previous?.join()
            runCatching { sessionRepository.saveInputDraft(sessionId, "") }
                .onFailure { Logger.w("ChatVM", "清空输入草稿失败: ${it.message}") }
        }
    }

    private fun persistDraftDebounced(text: String, immediate: Boolean = false) {
        if (ProcessWriteGate.restoring) return
        val restoreGeneration = ProcessWriteGate.generation
        val st = _state.value
        if (st.isAgentMode) return
        val sessionId = st.currentSessionId ?: return
        val draft = ChatInputDraft.capture(text, st.pendingDocuments)
        val previous = draftPersistJob
        previous?.cancel()
        draftPersistJob = viewModelScope.launch(Dispatchers.IO) {
            previous?.join()
            // 清空必须立刻落盘：晚 500ms 内被杀进程，旧草稿就会复活。
            if (!immediate && text.isNotEmpty()) delay(DRAFT_PERSIST_DEBOUNCE_MS)
            if (ProcessWriteGate.restoring || restoreGeneration != ProcessWriteGate.generation) return@launch
            runCatching { sessionRepository.saveInputDraft(sessionId, draft.encode()) }
                .onFailure { Logger.w("ChatVM", "保存输入草稿失败: ${it.message}") }
        }
    }

    /**
     * v1.205 B2: 把当前输入加入待发送队列(生成期间排队,不打断当前生成)。
     *
     * 入队后清空输入框与待发图片;队列满([MAX_PENDING_SEND_QUEUE])时静默忽略。
     */
    fun enqueuePendingSend() {
        composerDraftGeneration += 1
        inputController.enqueuePendingSend()
    }

    /** v1.205 B2: 移除队列中第 [index] 条。 */
    fun removePendingSend(index: Int) = inputController.removePendingSend(index)

    /**
     * v1.205 B2: 单独发送队列中第 [index] 条。
     *
     * 先出队再入发送管道,避免重入导致重复发送。
     */
    fun sendPendingSend(index: Int) = inputController.sendPendingSend(index)

    /** v1.205 B2: 把队列中第 [index] 条回填到输入框(编辑后重新入队/发送),并出队。 */
    fun editPendingSend(index: Int) = inputController.editPendingSend(index)

    /** v1.205 B2: 清空整个待发送队列。 */
    fun clearPendingQueue() = inputController.clearPendingQueue()

    /**
     * v1.0.47 P5: 输入框上/下箭头回调,遍历本会话输入历史。
     *
     * 约定:[ChatUiState.inputHistory] 按"新→旧"顺序存储(index 0 = 最近一条)。
     * - direction < 0(上箭头):向更旧的历史移动
     *   - 当前未在导航中(index==null):跳到 index 0(最近一条)
     *   - 当前在 index i:跳到 i+1(更旧);已到末尾则不动
     * - direction > 0(下箭头):向更新的历史移动
     *   - 当前在 index 0:退出导航,清空输入
     *   - 当前在 index i>0:跳到 i-1
     *   - 未在导航中:不动
     * - direction == 0:无操作
     * - 历史为空时直接返回
     *
     * 用户手动编辑输入(见 [updateInput])会重置 [ChatUiState.inputHistoryIndex] 为 null,
     * 再次按上箭头会从最近一条开始。
     */
    fun navigateInputHistory(direction: Int) = inputController.navigateInputHistory(direction)

    /**
     * v1.0.47 P5-3: 打开 Token 计数菜单。
     *
     * 仅在 [ChatUiState.tokenEstimateEnabled] 开启时由 UI 调用。
     * 计算一次性快照(当前输入 + 历史消息 + 模型上下文窗口),存入 state 供菜单展示,
     * 避免每次按键都做 BPE 编码(性能开销大)。
     *
     * BPE 编码是 CPU 密集型操作,在 Dispatchers.Default 上执行;
     * [settings.getSelectedModel] 是 suspend,需在协程中调用。
     * 历史消息 token 数复用 [TokenEstimator.estimate] 的 messages 重载,
     * 已计入 reasoning/mood/reflection/toolCalls.arguments 与每条 4 token 固定开销。
     */
    fun showTokenCountMenu() {
        val input = _state.value.input
        val messages = _messages.value
        viewModelScope.launch(Dispatchers.Default) {
            val inputTokens = TokenEstimator.estimate(input)
            val historyTokens = TokenEstimator.estimate(messages)
            val model = resultOf { settings.getSelectedModel() }.getOrNull()
            val contextWindow = model?.contextWindow?.takeIf { it > 0 }
            // v2.5.3 (P4-3): 按当前模型定价粗估本会话历史成本（未知单价则 known=false，不展示）。
            val cost =
                model?.let { m ->
                    io.zer0.ai.core.TokenCostCalculator.costFor(
                        provider = m.providerId,
                        modelId = m.id,
                        usage = io.zer0.ai.core.TokenCostCalculator.Usage(promptTokens = historyTokens.toLong()),
                    )
                }
            val snapshot =
                TokenCountSnapshot(
                    inputTokens = inputTokens,
                    historyTokens = historyTokens,
                    contextWindow = contextWindow,
                    estimatedCostUsd = cost?.takeIf { it.known }?.usd,
                )
            _state.update { it.copy(tokenSnapshot = snapshot, tokenCountVisible = true) }
        }
    }

    /** v1.0.47 P5-3: 关闭 Token 计数菜单。 */
    fun dismissTokenCountMenu() {
        _state.update { it.copy(tokenCountVisible = false) }
    }

    /**
     * v2.x: 委员会 — 从主对话随时召唤一组助手开临时群聊讨论,结论自动回灌本条会话。
     *
     * 流程:创建临时群聊 → 以议题触发轮转 → 自动总结 → 通过 DeferredResultStore
     * 把结论作为 interlude 注入当前会话(用户可在群聊页查看完整讨论过程)。
     *
     * @param memberIds 参与讨论的助手 id(≥2)
     * @param topic 讨论议题
     */
    fun launchCommittee(memberIds: List<String>, topic: String) {
        val scheduler = groupChatScheduler ?: return
        val repository = groupChatRepository ?: return
        val sessionId = displayedSessionId(state.value) ?: return
        if (memberIds.size < 2 || topic.isBlank()) return
        val taskId = "committee-" + java.util.UUID.randomUUID().toString()
        val chatName =
            resolveAuditStateString(R.string.code_more_committee, arrayOf()) + " · " +
                MuseDateFormats.dateTimeShort()
                    .format(java.util.Date())
        deferredResultStore.defer(
            taskId,
            sessionId,
            null,
            resolveAuditStateString(R.string.code_more_committee, arrayOf()),
            topic.take(60),
        )
        viewModelScope.launch {
            try {
                val committeeChatId = repository.createChat(chatName, memberIds)
                // 1. 触发轮转讨论
                scheduler.launchRoundRobin(committeeChatId, topic, emptyList())
                var waited = 0
                while (scheduler.hasActiveGeneration(committeeChatId) && waited < 1800) {
                    delay(1000)
                    waited++
                }
                // 2. 自动总结
                scheduler.launchSummary(committeeChatId)
                waited = 0
                while (scheduler.hasActiveGeneration(committeeChatId) && waited < 300) {
                    delay(1000)
                    waited++
                }
                // 3. 取总结并回灌主对话
                val recent = repository.getRecentMessages(committeeChatId, 10)
                val summary = recent.lastOrNull { it.messageType == "summary" }?.body
                if (summary != null) {
                    deferredResultStore.resolve(
                        taskId,
                        resolveAuditStateString(R.string.code_more_committee_conclusion, arrayOf(chatName, summary)),
                    )
                } else {
                    deferredResultStore.resolve(
                        taskId,
                        resolveAuditStateString(R.string.code_more_committee_no_summary, arrayOf(chatName, topic)),
                    )
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Logger.e("ChatVM", "委员会执行失败", e)
                deferredResultStore.fail(taskId, e.message ?: resolveAuditStateString(R.string.schedule_execution_failed, arrayOf()))
            }
        }
    }

    /** 清空全部错误(向后兼容入口,UI"关闭"按钮调用)。 */
    fun clearError() {
        clearErrors()
    }

    /** P5-D/E: UI 层报告错误(语音失败、文件解析失败等)。走 addError,可恢复类会自动消失。 */
    fun reportError(msg: String) {
        addError(ChatErrorType.UNKNOWN, msg)
    }

    // ── v0.49: 多错误管理 ──────────────────────────────────────────────────

    /**
     * v2.6.8: 应用是否处于前台(驱动错误横幅的“可见后才计时”)。
     *
     * 由 MuseApp 的 ProcessLifecycleOwner 观察者通过 [onAppBackground] / [onAppForeground]
     * 维护。默认 true —— 进程活着且没人通知过退后台时,假定用户在看着。
     *
     * 为什么计时需要它:切后台后“自动消失”等于用户根本没看到就被清掉。
     */
    private val appForegroundFlow = MutableStateFlow(true)

    /**
     * 追加一条错误到 [ChatUiState.errors]。
     *
     * 自动消失规则(v2.6.8 重写,原为固定 5 秒):
     *  1. 只对 [shouldAutoDismissError] 为 true 的错误计时 —— 可恢复 **且**
     *     不属于工具/模型/凭证这类需要用户决策的类别;
     *  2. 计时从“错误真的显示在顶部”那一刻开始,而不是从 addError 那一刻:
     *     监听 [ChatUiState] + 前台标记,等 [resolveErrorVisibility] 返回 VISIBLE 才跑表。
     *     这样压缩 Banner 占位的时间、切后台的时间都不占用阅读窗口;
     *  3. 读秒期间一旦不可见(退后台等)则暂停,回来继续用剩下的窗口;
     *  4. 最多等 [ERROR_VISIBLE_WAIT_MS] 仍未可见则放弃本次自动消失(留给用户手动关)。
     *
     * 旧实现直接 `delay(5000); dismissError(...)`,叠加“压缩 Banner 优先于错误”的
     * 旧策略后,压缩超过 5 秒时这条错误一次都不会出现在屏幕上。
     */
    private fun updateMcpNotice(unavailable: List<io.zer0.muse.mcp.McpServerConfig>) {
        val notice = unavailable.firstOrNull()?.let { server ->
            ChatError(
                type = ChatErrorType.MCP_UNAVAILABLE,
                message = appContext.getString(
                    R.string.mcp_chat_unavailable,
                    unavailable.joinToString(", ") { it.name },
                ),
                mcpServerId = server.id,
            )
        }
        _state.update { state ->
            val otherErrors = state.errors.filterNot { it.type == ChatErrorType.MCP_UNAVAILABLE }
            state.copy(errors = if (notice == null) otherErrors else otherErrors + notice)
        }
    }

    private fun addError(type: ChatErrorType, message: String, isRecoverable: Boolean = true) {
        val error = ChatError(type = type, message = message, isRecoverable = isRecoverable)
        _state.update { it.copy(errors = it.errors + error) }
        if (shouldAutoDismissError(type, isRecoverable)) {
            scheduleAutoDismiss(error.id)
        }
    }

    /**
     * 某条错误当前的可见性流(状态 + 前台标记的合成)。
     *
     * 可见性判定完全交给 [resolveErrorVisibility] —— 与 UI 用的是同一份优先级规则。
     */
    private fun errorVisibilityFlow(errorId: String): Flow<ErrorVisibility> = combine(_state, appForegroundFlow) { state, foreground ->
        resolveErrorVisibility(
            errorStillPresent = state.errors.any { it.id == errorId },
            appInForeground = foreground,
            isCompressing = state.isCompressing,
            showPendingResume = state.pendingToolCallCount > 0 && !state.isStreaming,
            isConfigured = state.isConfigured,
        )
    }.distinctUntilChanged()

    /**
     * 为一条错误安排“可见后计时”的自动消失(规则见 [addError])。
     *
     * 外层等“可见”,内层读秒;读秒期间一旦不可见就回到外层重新等。
     * 不用固定 `delay(15_000)` 一刀切,是因为被压缩 Banner 或后台打断的那段
     * 时间用户看不到字,不应该算进阅读窗口。
     */
    private fun scheduleAutoDismiss(errorId: String) {
        viewModelScope.launch {
            while (true) {
                val firstSeen = withTimeoutOrNull(ERROR_VISIBLE_WAIT_MS) {
                    errorVisibilityFlow(errorId).first { it != ErrorVisibility.PENDING }
                }
                when (firstSeen) {
                    // 等到窗口耗尽仍不可见:不自作主张清掉,让用户自己关。
                    null -> {
                        Logger.w("ChatVM", "错误 ${ERROR_VISIBLE_WAIT_MS}ms 内未可见,放弃自动消失 id=$errorId")
                        return@launch
                    }
                    // 错误已被用户关掉 / 被 clearErrors 清空。
                    ErrorVisibility.GONE -> return@launch
                    else -> Unit
                }
                // 已可见:读满一个阅读窗口;中途不可见则回到外层重等(不消耗窗口)。
                val interrupted = withTimeoutOrNull(ERROR_AUTO_DISMISS_MS) {
                    errorVisibilityFlow(errorId).first { it != ErrorVisibility.VISIBLE }
                }
                when (interrupted) {
                    // 整段窗口内持续可见 → 到点自动消失。
                    null -> {
                        dismissError(errorId)
                        return@launch
                    }
                    ErrorVisibility.GONE -> return@launch
                    else -> Unit
                }
            }
        }
    }

    /** v0.49: 移除指定 id 的错误(用户手动 dismiss)。 */
    fun dismissError(errorId: String) {
        _state.update { it.copy(errors = it.errors.filter { er -> er.id != errorId }) }
    }

    /** v0.49: 清空全部错误。 */
    fun clearErrors() {
        _state.update { it.copy(errors = emptyList()) }
    }

    /**
     * v0.49: 根据异常消息分类错误类型(用于 launchStream 主要 catch 块)。
     *
     * v1.0.1 (P4): 改用 [ProviderError] 类型分类,替代原字符串 contains 匹配。
     * v1.0.27 Phase 5-B: 优先走类型路径 `(throwable as? ProviderException)?.providerError`,
     * 兜底才用 [inferFromMessage] 字符串推断 (向后兼容)。
     *
     *  - ProviderError.Network → NETWORK(IOException / timeout / 连接断开)
     *  - ProviderError.RateLimit → RateLimit(429 / RESOURCE_EXHAUSTED)
     *  - ProviderError.ServerError → NETWORK(5xx / 529 overloaded,可重试)
     *  - ProviderError.AuthError → API_KEY(401 / 403)
     *  - 其余 → UNKNOWN
     */
    private fun classifyErrorType(message: String, throwable: Throwable?): ChatErrorType = classifyErrorTypeStatic(message, throwable)

    /**
     * v1.0.17: 等待网络恢复(StreamInterrupted 智能续传用)。
     *
     * 优先使用 [NetworkMonitor.isOnline] StateFlow(实时反映网络状态);
     * 若 [NetworkMonitor] 不可用则回退到 [isNetworkAvailable] 同步轮询 ConnectivityManager。
     *
     * @param timeoutMs 最大等待时间(毫秒),超时返回 false
     * @return true 表示网络已恢复;false 表示超时未恢复
     */
    private suspend fun waitForNetworkRecovery(timeoutMs: Long): Boolean {
        // 当前已在线则立即返回(避免无谓等待)
        if (networkMonitor.isOnline.value) return true
        // withTimeoutOrNull 超时返回 null → false;轮询期间任一来源显示在线即返回 true
        return kotlinx.coroutines.withTimeoutOrNull(timeoutMs) {
            // 轮询网络状态(每 NETWORK_POLL_INTERVAL_MS 检查一次),兼容 NetworkMonitor callback 未触发的场景
            while (!networkMonitor.isOnline.value && !isNetworkAvailable()) {
                kotlinx.coroutines.delay(NETWORK_POLL_INTERVAL_MS)
            }
            true
        } ?: false
    }

    /**
     * v1.0.17: 同步检查网络是否可用(回退方案,当 [NetworkMonitor] 不可用时使用)。
     *
     * 基于 ConnectivityManager.activeNetwork + NET_CAPABILITY_INTERNET 判断,
     * 与 [NetworkMonitor] 的 checkOnline 逻辑一致(但不要求 VALIDATED,更宽松)。
     */
    private fun isNetworkAvailable(): Boolean {
        return try {
            val cm =
                appContext.getSystemService(android.content.Context.CONNECTIVITY_SERVICE)
                    as? android.net.ConnectivityManager ?: return false
            val network = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(network) ?: return false
            caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)
        } catch (e: Exception) {
            Logger.w("ChatVM", "isNetworkAvailable check failed: ${e.message}")
            false
        }
    }

    /**
     * 任务 3: 统一网络错误提示文案。
     * 按异常消息关键词分类,给用户更友好的中文提示。
     */
    private fun classifyNetworkError(e: Throwable): String = ErrorMessages.classifyNetworkError(appContext, e)

    // ── v0.45: 上下文 token 占用估算 ──────────────────────────────────────

    private var cachedSystemPrompt
        get() = systemPromptCache.cachedSystemPrompt
        set(value) {
            systemPromptCache.cachedSystemPrompt = value
        }
    private var cachedStaticSystemPrompt
        get() = systemPromptCache.cachedStaticSystemPrompt
        set(value) {
            systemPromptCache.cachedStaticSystemPrompt = value
        }
    private var cachedStaticSnapshotKey
        get() = systemPromptCache.cachedStaticSnapshotKey
        set(value) {
            systemPromptCache.cachedStaticSnapshotKey = value
        }

    /**
     * v0.45: 刷新上下文信息(切换会话/发送/停止/压缩后调用)。
     *
     * 1. 读取当前选中模型的 contextWindow → 写入 contextMaxTokens
     * 2. 重建 system prompt 并缓存(SystemPromptAssembler.build)
     * 3. 立即更新 token 计数
     *
     * 这是 suspend 方法,在 viewModelScope.launch 中调用。
     */
    private suspend fun refreshContextInfo() {
        // 1. 加载模型的 contextWindow
        val model = resultOf { settings.getSelectedModel() }.getOrNull()
        // 模型未声明 contextWindow 时,用 ModelContextWindowRegistry 按 id 前缀兜底。
        // v2.5.7 修复: 原兜底 32768 太小 —— 中转/随机路由模型（如 auto）contextWindow=null
        // 时被当成 32K，而真实历史+system+工具定义远超 32K，导致“永远超限、压缩也没用”。
        // 现代模型普遍 128K+，兜底提到 128K；真超限时由 provider 自行拒绝（见硬拦截策略）。
        val maxTokens =
            model?.contextWindow
                ?: ModelContextWindowRegistry.lookup(model?.id ?: "")
                ?: DEFAULT_CONTEXT_WINDOW_FALLBACK
        // 2. 重建 system prompt(6 步工作流第 1 步,含人格/记忆/工具等)
        // 拆分为静态快照 + 动态时间,静态部分在同一会话内复用。
        val assistant =
            _state.value.currentAssistant
                ?: assistantRepository.getById("default")
        val memoryEnabled = assistant?.memoryEnabled ?: true
        val useGlobalMemory = assistant?.useGlobalMemory ?: false
        val timeReminderEnabled = assistant?.enableTimeReminder ?: true
        val effectiveMemoryEnabled = memoryEnabled && settings.isMemoryEnabled()
        // v1.0.72: 本会话不参考记忆标志
        val state = _state.value
        val effSessionId = if (state.isAgentMode) state.agentSessionId else state.currentSessionId
        val sessionIgnoreMemory =
            state.sessions
                .firstOrNull { it.id == effSessionId }?.ignoreMemory ?: false
        val memoryScope = assistant?.id?.takeIf { it.isNotBlank() && it != "default" } ?: "main"
        val memorySpaceId = settings.currentSpaceIdFlow.firstOrNull().orEmpty().ifBlank { "default" }
        // 2.1 重建并缓存静态快照
        val staticSnapshot =
            resultOf {
                systemPromptAssembler.buildStaticSnapshot(
                    assistant = assistant,
                    memoryEnabled = effectiveMemoryEnabled,
                    ignoreMemory = sessionIgnoreMemory,
                    useGlobalMemory = useGlobalMemory,
                    memoryScope = memoryScope,
                    memorySpaceId = memorySpaceId,
                    // 跨会话衔接需要知道当前会话，才能排除它、取「上一条」。
                    sessionId = effSessionId,
                )
            }.getOrNull() ?: ""
        cachedStaticSystemPrompt = staticSnapshot
        cachedStaticSnapshotKey = generationController.computeFullSnapshotKey(
            assistant = assistant,
            memoryEnabled = effectiveMemoryEnabled,
            useGlobalMemory = useGlobalMemory,
            memoryScope = memoryScope,
            memorySpaceId = memorySpaceId,
            sessionId = effSessionId,
        )
        // 2.2 组合完整 system prompt(静态快照 + 当前时间 + 表情包指南)
        val dynamicSection = if (timeReminderEnabled) systemPromptAssembler.buildDynamicSection() else ""
        // v2.x: 表情包使用指南(动态读取;库为空/开关关闭时为空串)
        val stickerGuide = resultOf { systemPromptAssembler.buildStickerGuideSection() }.getOrNull().orEmpty()
        cachedSystemPrompt =
            buildString {
                if (staticSnapshot.isNotBlank()) append(staticSnapshot)
                if (dynamicSection.isNotBlank()) {
                    if (isNotEmpty()) append("\n\n---\n\n")
                    append(dynamicSection)
                }
                if (stickerGuide.isNotBlank()) {
                    if (isNotEmpty()) append("\n\n---\n\n")
                    append(stickerGuide)
                }
            }
        // 3. 更新 state(contextMaxTokens + contextTokenCount)
        // v1.97 性能修复: TokenEstimator.estimate 是 CPU 密集操作(jtokkit BPE 编码),
        // 对长历史消息列表(200 条 × 几百字符)单次可达 50-200ms。
        // 原先在主线程同步执行,流式期间每秒叠加一次,直接造成卡顿。
        // 现移到 Dispatchers.Default 后台线程执行,结果回主线程写 state。
        val msgsSnapshot = _messages.value
        val sysPromptSnapshot = cachedSystemPrompt
        // v2.x: 占用口径与流式刷新路径同源（provider 实测优先 + 尾部估算，见 [ContextTokenUsage]），
        // 否则切会话/压缩后写回的是纯估算，会把刚采到的真实水位冲掉。
        val tokenCount =
            withContext(Dispatchers.Default) {
                ContextTokenUsage.estimate(msgsSnapshot, sysPromptSnapshot)
            }
        _state.update {
            it.copy(
                contextMaxTokens = maxTokens,
                contextTokenCount = tokenCount,
            )
        }
    }

    /**
     * v2.x: 当前会话检查点覆盖的消息 id 缓存。
     *
     * 供占用率估算排除"已压缩、不会再发给模型"的消息。用缓存而不是每次查库，是因为
     * 流式过程中占用率会按节流频繁刷新（见 updateContextTokenCount 的调用点）。
     */
    @Volatile
    private var checkpointCoveredIds: Set<String> = emptySet()

    /** 上面那份缓存属于哪个会话（切会话后立刻失效，避免把 A 会话的覆盖集合用到 B 会话）。 */
    @Volatile
    private var checkpointCoveredSessionId: String? = null

    /**
     * 确保覆盖集合与当前显示的会话一致；不一致就重新读一次检查点。
     *
     * 用"惰性自愈"而不是在每个切会话/写检查点的位置都埋一次调用：只要状态对不上，
     * 下一次算占用率时就会自动纠正，不会出现"改了十个地方漏了一个"的长期漂移。
     */
    private suspend fun ensureCheckpointCoveredIds(sessionId: String) {
        if (checkpointCoveredSessionId == sessionId) return
        checkpointCoveredSessionId = sessionId
        refreshCheckpointCoveredIds(sessionId)
    }

    /** 重新读取当前会话的检查点并刷新覆盖集合（写检查点后 / 切换会话后调用）。 */
    private suspend fun refreshCheckpointCoveredIds(sessionId: String) {
        checkpointCoveredIds =
            try {
                val checkpoint = checkpointReader.get(sessionId)
                val covered =
                    if (checkpoint == null) {
                        io.zer0.muse.transformer.CompressionSummaryStore.clear(sessionId)
                        emptySet()
                    } else {
                        val ids =
                            io.zer0.muse.transformer.ContextCheckpointMerge.coveredMessageIds(
                                _messages.value,
                                checkpoint,
                            )
                        // A paged UI window may not contain the persisted boundary yet. In that
                        // case keep the checkpoint authoritative and let the full-history path
                        // hydrate the in-process watermark later.
                        if (ids.isNotEmpty() && checkpoint.summary.isNotBlank()) {
                            io.zer0.muse.transformer.CompressionSummaryStore.remember(
                                sessionId = sessionId,
                                coveredIds = ids,
                                summary = checkpoint.summary,
                            )
                        }
                        ids
                    }
                // 同步界面锚点：分隔线位置 + 累计条数（无检查点时清空，避免残留上一会话的分隔线）
                val boundaryId = checkpoint?.lastCoveredMessageId?.takeIf { it.isNotBlank() }
                _state.update {
                    it.copy(
                        contextCheckpointBoundaryId = boundaryId,
                        contextCheckpointTotalCovered = checkpoint?.totalCoveredCount ?: 0,
                    )
                }
                covered
            } catch (ce: kotlinx.coroutines.CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Logger.w("ChatVM", io.zer0.muse.transformer.CompressionDiagnostics.refreshCoveredIdsFailed(t.message))
                emptySet()
            }
    }

    /**
     * v0.45: 快速更新 token 计数(流式过程中每 200 字符或 1000ms 调用)。
     *
     * 使用 [cachedSystemPrompt] 避免每次都重建 system prompt(IO 密集)。
     * 非流式场景应调用 [refreshContextInfo](会重建 system prompt + 加载 contextWindow)。
     *
     * v1.97 性能修复: 改为 suspend,TokenEstimator.estimate(jtokkit BPE 编码,CPU 密集)
     * 移到 Dispatchers.Default 执行。原先在主线程同步,长历史下单次 50-200ms,
     * 流式期间每秒叠加一次,是卡顿的主要根因。
     */
    private suspend fun updateContextTokenCount() {
        displayedSessionId()?.let { ensureCheckpointCoveredIds(it) }
        generationController.updateContextTokenCount(checkpointCoveredIds)
    }

    /**
     * 退出对话时触发 AI 摘要命名。
     * 仅当标题仍为默认值"新会话"且有至少一轮完整对话时触发。
     */
    fun autoTitleOnExit(sessionId: String) {
        autoTitleSession(sessionId)
    }

    /**
     * 功能2: 对话自动命名。
     *
     * 流式完成后,若会话标题为默认值(如"新会话"或空),调用 LLM 用 6 字以内概括对话。
     * 只在至少有一条 user 消息时触发,避免空对话生成无意义标题。
     */
    private fun autoTitleSession(sessionId: String) {
        val state = _state.value
        val title = state.sessions.firstOrNull { it.id == sessionId }?.title ?: return
        val defaultTitle = appContext.getString(R.string.session_repo_default_title)
        // v2.5.2 fix: 历史遗留的无意义标题（"..." 等字面量）也算未命名，
        // 允许下次退出时重新自动命名，否则旧会话永远顶着省略号。
        val titleIsMeaningless = io.zer0.muse.data.session.isMeaninglessSessionTitle(title)
        if (title.isNotBlank() && title != defaultTitle && !titleIsMeaningless) return
        val messages = _messages.value.filter { it.role == MessageRole.USER || it.role == MessageRole.ASSISTANT }
        if (messages.size < 2) return
        val preview =
            messages.take(4).mapNotNull { msg ->
                val body = io.zer0.muse.transformer.InternalMarkupSanitizer.stripForDisplay(msg.content).take(120).trim()
                if (body.isBlank()) {
                    null
                } else {
                    val speaker = if (msg.role == MessageRole.USER) "[User]" else "[Assistant]"
                    "$speaker $body"
                }
            }.joinToString("\n")
        if (preview.isBlank()) return
        viewModelScope.launch(AppDispatchers.io) {
            // v1.0.52: 读取用户自定义对话命名 prompt(null/空串表示用默认)
            val customTitlePrompt =
                resultOf { settings.customTitlePromptFlow.first() }
                    .getOrNull()
                    ?.takeIf { it.isNotBlank() }
            val configuredLang = settings.getLanguageSync()
            val resolvedLocale = when (configuredLang) {
                "system", "" -> java.util.Locale.getDefault().language
                else -> configuredLang
            }
            val useChinese = io.zer0.muse.transformer.ConversationCompressor.detectChineseConversation(
                messages = messages.take(4),
                appLocale = resolvedLocale,
            )
            val systemPrompt =
                when {
                    customTitlePrompt != null -> customTitlePrompt
                    useChinese ->
                        "你是会话标题助手。请用 4 到 8 个字概括以下对话主题，使用与对话一致的语言，直接输出标题文字，不要加引号、书名号或句末标点。"
                    else ->
                        "You are a conversation title assistant. Summarize the conversation topic " +
                            "in 3 to 6 words in the same language as the conversation. Output only " +
                            "the title text with no quotes or trailing punctuation."
                }
            val titleMessages = listOf(
                UIMessage(role = MessageRole.SYSTEM, content = systemPrompt),
                UIMessage(role = MessageRole.USER, content = preview),
            )
            resultOf {
                val completion =
                    retryOnNetworkError {
                        // v2.x: 标题生成优先走辅助模型路由「小工具」档(留空回退主对话模型)
                        val routed =
                            runCatching {
                                io.zer0.muse.data.routing.UtilityModelRouter(settings)
                                    .resolve(io.zer0.muse.data.routing.UtilityTier.SMALL)
                            }.getOrNull()
                        chatService.completeText(
                            messages = titleMessages,
                            model = routed?.second,
                            providerConfig = routed?.first,
                            temperature = 0.3f,
                            maxTokens = 64,
                            tools = null,
                            reasoningLevel = ReasoningLevel.OFF,
                            mode = io.zer0.ai.core.ChatRequestMode.UTILITY,
                        )
                    }
                // v1.0.74 fix: 先剥离 <think> 推理标签再清洗。
                // 此前直接 trim+去引号+take(20),模型带思考输出(如中转站 R1)
                // 时标题会截进 `<think>...` 内容,用户看到的标题以 think 开头。
                val maxTitleLen = if (useChinese) 24 else 48
                io.zer0.muse.transformer.stripThinkTags(completion.text)
                    .lineSequence()
                    .firstOrNull { it.isNotBlank() }
                    .orEmpty()
                    .trim()
                    .removeSurrounding("\"")
                    .removeSurrounding("'")
                    .removeSurrounding("「", "」")
                    .removeSurrounding("《", "》")
                    .trimEnd('。', '.', '!', '！', '?', '？')
                    .trim()
                    .take(maxTitleLen)
            }.onSuccess { newTitle ->
                // v2.5.2 fix: 拦截无意义标题 —— 中转站/小模型偶尔偷懒输出 "..." / "." /
                // "。。。" 等字面量（用户实测多个会话标题全变成省略号，导出列表无法辨认），
                // 此类标题不写入，会话保持默认名，下次退出时重新自动命名。
                val meaningless = io.zer0.muse.data.session.isMeaninglessSessionTitle(newTitle)
                if (!meaningless) {
                    sessionRepository.renameSession(sessionId, newTitle)
                }
            }.onError { msg, err ->
                Logger.w("ChatVM", "autoTitleSession 失败(sessionId=$sessionId): $msg", err)
            }
        }
    }

    /**
     * v1.42: 自动上下文压缩触发器。
     *
     * 当 token 占用超过 80% 时,在后台 IO 线程压缩历史,不阻塞 UI。
     * 只压缩内存中的 messages,不持久化到 DB(DB 保留完整历史)。
     */
    /**
     * v2.x 重构 S2: 自动压缩链已提取到 [io.zer0.muse.ui.chat.ChatCompressionCoordinator]。
     * 原实现(3175-3433)原样搬入新类,此处保留委托 —— 纯抽取,行为不变。
     */
    private fun triggerAutoCompress(sessionId: String) = compressionCoordinator.triggerAutoCompress(sessionId)

    /**
     * v2.x 重构 S2: 手动压缩链已提取到 [io.zer0.muse.ui.chat.ChatCompressionCoordinator]。
     * 原实现(3435-3607)原样搬入新类,此处保留委托 —— 纯抽取,行为不变。
     */
    fun manualCompress(updateMemoryFirst: Boolean = true) = compressionCoordinator.manualCompress(updateMemoryFirst)

    /**
     * v1.97: 执行斜杠命令。
     *
     * 解析输入文本,若为斜杠命令则执行对应操作并返回 true(表示已处理,不应发送给 LLM)。
     * 非 / 开头或未知命令返回 false。
     *
     * @return true 表示已作为斜杠命令执行(不应发送),false 表示不是斜杠命令
     */
    fun executeSlashCommand(text: String): Boolean {
        val cmd = SlashCommand.parse(text) ?: return false
        val sessionId = displayedSessionId()
        when (cmd) {
            SlashCommand.NEW -> {
                // 新建会话 — 复用现有 createNewSession(内部会创建 DB 会话并切换状态)
                MuseToast.show(appContext.getString(R.string.slash_command_new_done))
                createNewSession()
            }
            SlashCommand.COMPACT -> {
                // 压缩会话历史 — 纯压缩,不先更新记忆
                // F-5: 两段式过程态反馈 — 开始前提示"正在压缩…",manualCompress 完成时再提示结果
                MuseToast.show(appContext.getString(R.string.slash_command_compact_starting))
                manualCompress(updateMemoryFirst = false)
            }
            SlashCommand.RESET -> {
                // 审计修复 (2.5): 流式中禁止 reset — 清空后 updateAssistant 全跳过,
                // 流式内容不落盘,已持久化用户消息与丢失回复造成对话断裂。
                if (_state.value.isStreaming) {
                    // B-31: 拒绝时提示独立文案,不再误报"已重置"
                    MuseToast.show(appContext.getString(R.string.slash_command_reset_busy))
                    return true
                }
                val sid =
                    sessionId ?: run {
                        MuseToast.show(appContext.getString(R.string.slash_command_unknown, text))
                        return true
                    }
                // F-5: 重置是异步删库,开始时给过程态反馈
                MuseToast.show(appContext.getString(R.string.slash_command_reset_starting))
                viewModelScope.launch(AppDispatchers.io) {
                    // F-4: /reset 真正重置对话 — 删除当前会话全部消息
                    // (truncateFrom(fromCreatedAt=0) 删除 createdAt>=0 的全部消息,含 FTS 索引同步);
                    // 旧实现只清内存不删 DB,刷新后从 DB 重载导致"重置无效"。
                    resultOf { sessionRepository.truncateFrom(sid, 0) }.onError { msg, t ->
                        Logger.w("ChatVM", "reset session messages failed: $msg", t)
                    }
                    // 清空内存 + 失效缓存(避免切回命中旧快照)
                    _messages.value = emptyList()
                    sessionMemoryCache.remove(sid)
                    // 重置后刷新上下文统计(token 归零)
                    refreshContextInfo()
                    MuseToast.show(appContext.getString(R.string.slash_command_reset_cleared))
                }
            }
            SlashCommand.PIN -> {
                // F-4: /pin 改为置顶"当前(最后一条)用户消息",而非置顶会话。
                // 会话级置顶保留 togglePinned(setSessionPinned),由 UI 会话列表长按触发;
                // /pin 命令语义对齐文档:置顶消息,消息级文本存内存态 pinnedMessageContent,
                // 由 ChatScreen 渲染为消息列表顶部置顶横幅。
                val latestUser = _messages.value.lastOrNull { it.role == MessageRole.USER }
                if (latestUser == null) {
                    MuseToast.show(appContext.getString(R.string.slash_command_unknown, text))
                    return true
                }
                // 再次 /pin 同一条消息 = 取消置顶
                val currentlyPinned = _state.value.pinnedMessageContent == latestUser.content
                _state.update {
                    it.copy(pinnedMessageContent = if (currentlyPinned) null else latestUser.content)
                }
                MuseToast.show(appContext.getString(R.string.slash_command_pin_message_done))
            }
            SlashCommand.ARCHIVE -> {
                // 归档当前会话 — 复用现有 setSessionArchived(内部会切换到剩余会话)
                val id =
                    sessionId ?: run {
                        MuseToast.show(appContext.getString(R.string.slash_command_unknown, text))
                        return true
                    }
                setSessionArchived(id, true)
                MuseToast.show(appContext.getString(R.string.slash_command_archive_done))
            }
        }
        // 清空输入框
        _state.update { it.copy(input = "") }
        return true
    }

    /**
     * F-4: 取消(/pin 置顶的消息横幅)。消息级置顶为内存态,切换会话时已由 switchSession 清空。
     */
    fun clearPinnedMessage() {
        _state.update { it.copy(pinnedMessageContent = null) }
    }

    /**
     * F-2: 把一段文本作为用户消息转发追加到指定会话。
     *
     * 由消息长按菜单"转发到会话"调用:选目标会话后,将该消息文本(用户消息原文 / 助手消息
     * 转纯文本)作为一条新的 USER 消息追加到目标会话。[sessionRepository.appendMessage] 会同步
     * 更新目标会话的 updatedAt / 预览 / FTS 索引。
     *
     * @return true 表示追加成功,false 表示目标会话不存在或写入失败。
     */
    suspend fun forwardMessageToSession(targetSessionId: String, text: String): Boolean {
        val target = resultOf { sessionRepository.getSessionById(targetSessionId) }.getOrNull()
        if (target == null || target.deletedAt != null) return false
        val msg =
            UIMessage(
                id = Uuid.random(),
                role = MessageRole.USER,
                content = text,
                createdAt = System.currentTimeMillis(),
            )
        return resultOf { sessionRepository.appendMessage(targetSessionId, msg) }
            .onError { m, t -> Logger.w("ChatVM", "forwardMessageToSession: append failed: $m", t) }
            .isSuccess
    }

    /** 切换侧栏开合。 */
    fun toggleDrawer(open: Boolean) = settingsController.toggleDrawer(open)

    /** P5-G: 切换绘图模式。开启后输入栏 placeholder 变化,send 走 ImageService。 */
    fun toggleDrawMode() = settingsController.toggleDrawMode()

    /** v0.34: 更新当前绘图参数(可临时覆盖设置默认值)。 */
    fun updateImageGenParams(params: io.zer0.ai.image.ImageGenParams) = settingsController.updateImageGenParams(params)

    /**
     * 阶段 5: 切换激活 Provider(底部模型切换面板调用)。
     *
     * v1.0.28 修复: 之前注释说"内部会清空 selectedModelId"但实际未清空,
     * 导致用户从 A Provider 切到 B Provider 后,旧 selectedModelId 仍指向 A 的模型,
     * resolveToolsAndModel 跨 Provider 查找命中 A 的模型 → 请求误发到 A。
     * 现显式调用 saveSelectedModel(null) 清空,对齐注释承诺。
     *
     * v1.22: 若目标 Provider 尚未拉取到模型,自动触发 /models 拉取。
     */
    fun setActiveProvider(providerId: String) = settingsController.setActiveProvider(providerId)

    /**
     * v1.22: 手动/自动拉取指定 Provider 的上游模型列表。
     * 拉取成功后更新 ProviderConfig.models 并持久化,失败则写入 fetchModelsError。
     *
     * v1.132: 拉取成功后同步写入 [ModelListCache],让 ProviderSection 编辑页能复用结果(5 分钟内)。
     */
    fun refreshModels(providerId: String) = settingsController.refreshModels(providerId)

    /**
     * 阶段 5: 选择当前 Provider 下的具体模型(底部模型切换面板调用)。
     * 传 null 清空选择,回退到 Provider 的首个模型。
     *
     * v0.51: 切换非空模型后,弹 Toast 提示"已切换模型,新消息将使用新模型生成(历史消息不变)"。
     * 走独立 toast 字段(非 Snackbar),避免被错误消息挤掉。
     */
    fun setSelectedModel(modelId: String?) = settingsController.setSelectedModel(modelId)

    /** v1.60-A: 设置工具模型(null 清除,沿用主对话模型)。 */
    fun setToolModel(modelId: String?) = settingsController.setToolModel(modelId)

    /**
     * v0.51: 清空一次性 toast(Toast 弹出后由 UI 立即调用,避免重组时重复弹)。
     */
    fun clearToast() = settingsController.clearToast()

    data class AutonomousAccessibilityTaskPreview(
        val sessionId: String,
        val message: String,
    )

    /**
     * Reads the real user message that can serve as a task-level confirmation.
     * The settings page displays it but cannot synthesize or overwrite it.
     */
    suspend fun autonomousAccessibilityTaskPreview(): AutonomousAccessibilityTaskPreview? {
        val sessionId = effectiveChatSessionId(_state.value) ?: return null
        val message =
            sessionRepository.getRecentMessages(sessionId, 40)
                .lastOrNull { it.role == io.zer0.ai.core.MessageRole.USER }
                ?.content
                ?.takeIf(String::isNotBlank)
                ?: return null
        return AutonomousAccessibilityTaskPreview(sessionId, message)
    }

    /**
     * v1.0.72: 设置当前会话"不参考记忆"标志(空白对话页选项)。
     * 持久化到会话,切换会话/重启保持;开启后 system prompt 跳过记忆注入。
     */
    fun setSessionIgnoreMemory(ignore: Boolean) = sessionController.setSessionIgnoreMemory(ignore)

    /** 设置/取消引用回复目标。 */
    fun setReplyingTo(message: UIMessage?) {
        // v1.0.72: 加日志排查"叉不掉引用"问题(点击 X 后引用块是否收到清除事件)
        Logger.i("ChatVM", "setReplyingTo: ${if (message == null) "null(清除引用)" else message.id}")
        _state.update { it.copy(replyingTo = message, replyQuoteOverride = null) }
    }

    /** v1.57: 设置自定义引用文本(用于引用卡片编辑裁剪,精准引用部分内容)。 */
    fun setReplyQuoteOverride(text: String?) {
        _state.update { it.copy(replyQuoteOverride = text?.takeIf { it.isNotBlank() }) }
    }

    /**
     * v1.58: 从指定消息处分叉对话 — 创建新会话并复制到该消息为止的历史,然后切换过去。
     * 用户可在新会话中探索不同方向,不影响原对话。
     */
    fun forkSessionFromMessage(messageId: kotlin.uuid.Uuid) = sessionController.forkSessionFromMessage(messageId)

    /** 新建会话。[assistantIdOverride] 非空时以指定助手创建(伙伴横排快捷开聊)。 */
    fun createNewSession(onReady: (() -> Unit)? = null, assistantIdOverride: String? = null, folderId: String? = null) =
        sessionController.createNewSession(onReady, assistantIdOverride, folderId)

    fun createChatDraft(text: String, onReady: () -> Unit) {
        createChatDraft(ChatInputDraft(text), onReady = onReady)
    }

    internal fun createChatDraft(input: ChatInputDraft, initialImages: List<String> = emptyList(), onReady: () -> Unit) {
        sessionController.createNewSession(
            onReady = onReady,
            initialDraft = input,
            initialImages = initialImages,
            pendingDraftWrite = draftPersistJob,
        )
    }

    internal fun createAssistChatDraft(input: AssistDraftInput, onReady: () -> Unit) =
        createChatDraft(ChatInputDraft(input.text), listOfNotNull(input.imageBase64), onReady)

    internal fun currentAssistTask(): AssistTaskDraft? {
        val current = _state.value
        if (current.isAgentMode) return null
        val recipient = composerRecipient() ?: return null
        val task = current.sessions.firstOrNull {
            it.id == current.currentSessionId && it.deletedAt == null && !it.archived &&
                !it.isAgentSession && !it.isMiniPhone && !it.externalA2aSession
        } ?: return null
        return AssistTaskDraft(task.id, task.title, recipient)
    }

    internal fun insertScreenContentInTask(draft: AssistInbox.Draft, input: AssistDraftInput): AssistTaskInsertResult {
        val task = currentAssistTask() ?: return AssistTaskInsertResult.TASK_UNAVAILABLE
        if (!draft.matchesTask(task)) return AssistTaskInsertResult.TASK_UNAVAILABLE
        if (input.imageBase64 != null && _state.value.pendingImages.size >= ImageGenCoordinator.MAX_PENDING_IMAGES) {
            return AssistTaskInsertResult.IMAGE_LIMIT
        }
        if (!AssistInbox.consumeForTask(draft, task)) return AssistTaskInsertResult.TASK_UNAVAILABLE
        val inserted = applyChatDraft(
            input.text,
            task.sessionId,
            isAgentMode = false,
            replaceInput = null,
            imageBase64 = input.imageBase64,
        )
        return if (inserted) AssistTaskInsertResult.INSERTED else AssistTaskInsertResult.TASK_UNAVAILABLE
    }

    internal suspend fun importSharedChatDraft(text: String, uris: List<Uri>): SharedChatDraft =
        documentCoordinator.importSharedDraft(text, uris, appContext)

    /**
     * v1.97 gap8: 将文本发送到新会话。
     *
     * 原子地创建新会话、填充输入并触发发送,避免调用方在异步 createNewSession
     * 完成前调用 send() 导致消息丢失。
     */
    fun sendToNewChat(text: String, onReady: (() -> Unit)? = null) = sessionController.sendToNewChat(text, onReady)

    /**
     * v1.24: Agent 重启上下文 — 保留当前助手,新建一个空会话,
     * 让长期陪伴的 Agent 从零开始继续对话,同时 Toast 提示用户。
     */
    fun restartContext() = sessionController.restartContext()

    /** 切换到指定会话。 */
    fun switchSession(sessionId: String) = sessionController.switchSession(sessionId)

    /** 切回会话时重新投递仍未启动生成的 outbox 请求。 */
    private suspend fun requeueOutboxForSession(sessionId: String) = generationController.requeueOutboxForSession(sessionId)

    /**
     * v1.28: 设置 Agent Tab 模式。
     *
     * Agent Tab 进入时调用:恢复或创建独立的 Agent 会话,不依赖任务的 currentSessionId。
     * 退出 Agent Tab 时(isAgentMode=false)恢复任务会话的消息。
     */
    @Suppress("LongMethod")
    fun setAgentMode(enabled: Boolean, requestedSessionId: String? = null) = sessionController.setAgentMode(enabled, requestedSessionId)

    /**
     * 打开通知指定的会话。
     *
     * 普通会话属于任务 Tab;Agent 会话不在任务列表中,必须切换到 Agent Tab
     * 并使用通知携带的精确会话 id,不能按默认助手重新猜测。
     */
    private val _pendingHomeTab = MutableStateFlow<Int?>(null)
    val pendingHomeTab: StateFlow<Int?> = _pendingHomeTab.asStateFlow()

    fun consumePendingHomeTab() {
        _pendingHomeTab.value = null
    }

    suspend fun isAgentSession(sessionId: String): Boolean =
        runCatching { sessionRepository.getSessionById(sessionId)?.isAgentSession == true }.getOrDefault(false)

    internal suspend fun localWorkflowNotificationSession(sessionId: String): SessionEntity? =
        resultOf { sessionRepository.getSessionById(sessionId) }
            .onError { _, error -> Logger.w("ChatVM", "无法读取自动化的来源会话", error) }
            .getOrNull()?.takeIf { it.deletedAt == null && !it.externalA2aSession }

    data class AgentDecisionTarget(val sessionId: String, val taskId: String)

    private val _pendingAgentDecision = MutableStateFlow<AgentDecisionTarget?>(null)
    val pendingAgentDecision: StateFlow<AgentDecisionTarget?> = _pendingAgentDecision.asStateFlow()

    fun consumePendingAgentDecision(target: AgentDecisionTarget) {
        _pendingAgentDecision.compareAndSet(target, null)
    }

    fun openSessionFromNotification(
        sessionId: String,
        proactiveOutcomeId: String? = null,
        agentDecisionTaskId: String? = null,
    ) {
        viewModelScope.launch {
            if (!proactiveOutcomeId.isNullOrBlank()) {
                runCatching {
                    org.koin.core.context.GlobalContext.get()
                        .get<io.zer0.muse.proactive.ProactiveScheduler>()
                        .onProactiveOpened(proactiveOutcomeId)
                }.onFailure { e ->
                    Logger.w("ChatVM", "记录通知主动消息已读失败: ${e.message}")
                }
            }
            val target = sessionRepository.getSessionById(sessionId)
            _pendingAgentDecision.value = null
            if (target?.isAgentSession == true && target.deletedAt == null) {
                _pendingAgentDecision.value = agentDecisionTaskId?.let { AgentDecisionTarget(sessionId, it) }
                setAgentMode(true, requestedSessionId = sessionId)
                _pendingHomeTab.value = 1
                return@launch
            }
            val ready =
                withTimeoutOrNull(5_000L) {
                    state.first { state ->
                        state.currentSessionId != null &&
                            state.sessions.any { it.id == sessionId }
                    }
                }
            if (ready == null) {
                Logger.w("ChatVM", "等待通知目标会话初始化超时,仍尝试打开: $sessionId")
            }
            switchSession(sessionId)
        }
    }

    /**
     * v1.0.47 P6-4: 关闭 Agent Mode 提示卡片(用户点击"知道了"后调用)。
     */
    fun dismissAgentModeHint() {
        _state.update { it.copy(agentModeHint = null) }
    }

    /**
     * v1.0.47 P6-2: 关闭弱工具模型提示(用户点击关闭后调用)。
     */
    fun dismissWeakToolHint() {
        _state.update { it.copy(weakToolHint = null) }
    }

    /**
     * v1.53-A1: 上滑加载更多历史消息。
     *
     * 取当前 messages 列表最早一条消息的 createdAt 作为锚点,从 DB 取早于该时间点的
     * MESSAGE_PAGE_SIZE 条消息,前置插入到 messages。
     *
     * - 流式期间禁用(isStreaming=true 时不加载,避免列表抖动干扰流式输出)
     * - isLoadingMore=true 时跳过(防止重复触发)
     * - hasMoreHistory=false 时跳过(已加载完)
     * - 加载完成后设置 [ChatUiState.lastHistoryLoadCount],UI 监听后调整滚动位置保持视觉位置
     */
    fun loadMoreHistory() = messageController.loadMoreHistory()

    /**
     * v1.53-A1: 清空 [ChatUiState.lastHistoryLoadCount]。
     *
     * UI 在 [ChatScreen] 监听 lastHistoryLoadCount 变化(>0)后,调
     * [androidx.compose.foundation.lazy.LazyListState.scrollToItem] 跳过新插入的条数,
     * 保持视觉位置不跳动,然后调本方法清空(避免重组时重复跳转)。
     */
    fun clearHistoryLoadCount() = messageController.clearHistoryLoadCount()

    /** v1.28: 获取当前助手 id(用于创建 Agent 会话)。 */
    private fun currentAssistantId(): String = _state.value.currentAssistant?.id ?: "default"

    /** 软删除会话。删除当前会话时自动切换到剩余的第一个;无剩余会话时清空状态,不创建新会话。 */
    fun deleteSession(sessionId: String) = sessionController.deleteSession(sessionId)

    /** 重命名会话。 */
    fun renameSession(sessionId: String, title: String) = sessionController.renameSession(sessionId, title)

    /** v0.45: 切换会话归档状态。归档当前会话时切换到剩余首个会话;无剩余会话时清空状态,不创建新会话。 */
    fun setSessionArchived(sessionId: String, archived: Boolean) = sessionController.setSessionArchived(sessionId, archived)

    /** 重新加载会话列表(会话列表错误态重试)。 */
    fun retryLoadSessions() {
        viewModelScope.launch {
            _state.update { it.copy(isSessionsLoading = true, sessionsError = null) }
            try {
                val sessions = sessionRepository.observeSessions().first()
                _state.update { it.copy(sessions = sessions, isSessionsLoading = false, sessionsError = null) }
                if (_state.value.currentSessionId == null && !initializing) {
                    initializing = true
                    val target = sessions.firstOrNull()
                    if (target != null) {
                        switchSession(target.id)
                    } else {
                        createNewSession()
                    }
                }
            } catch (t: Throwable) {
                Logger.e("ChatVM", "retryLoadSessions failed", t)
                // v1.x: 协程取消必须重抛,不能显示为"请求失败: Job was cancelled"
                if (t is kotlinx.coroutines.CancellationException) throw t
                _state.update {
                    it.copy(
                        isSessionsLoading = false,
                        sessionsError =
                        appContext.getString(
                            R.string.err_chat_request_failed,
                            t.message ?: appContext.getString(R.string.err_chat_unknown),
                        ),
                    )
                }
            }
        }
    }

    /** 更新搜索框文本。空文本时清空结果。 */
    fun updateSearchQuery(query: String) = miscCoordinator.updateSearchQuery(query)

    /** 执行搜索。空查询忽略。 */
    fun search() = miscCoordinator.search()

    /** 清空搜索(返回会话列表)。 */
    fun clearSearch() = miscCoordinator.clearSearch()

    // ── v2.x: 消息内容搜索(Tab=1)+ 跳转滚动高亮 ──

    /** v2.x: 切换搜索页 Tab(0=会话, 1=消息内容)。 */
    fun switchSearchTab(tab: Int) = miscCoordinator.switchSearchTab(tab)

    /** v2.x: 执行消息内容搜索(FTS4 + snippet,失败回退 LIKE)。 */
    fun searchMessageContent() = miscCoordinator.searchMessageContent()

    /**
     * v2.x: 设置目标消息(从搜索结果点击跳转用)。
     *
     * 由 SearchScreen 点击消息项时调用,MainActivity 注入的跳转逻辑会先 switchSession,
     * 再调用本方法设置 targetMessageId / highlightedMessageId / searchHighlightQuery。
     */
    fun setTargetMessage(messageId: String?, query: String?) = miscCoordinator.setTargetMessage(messageId, query)

    /**
     * v2.x: 从搜索结果打开消息 — 先切换会话,等切换落地后再设置定位目标。
     *
     * 修复竞态: 此前 switchSession(异步) + setTargetMessage(立即) 并行,
     * ChatScreen 在旧会话里等目标消息 5 秒超时后清空 targetMessageId,
     * 等会话真正切过去时定位目标已丢,表现为"点击结果只回首页不定位"。
     */
    fun openMessageFromSearch(sessionId: String, messageId: String, query: String) {
        switchSession(sessionId)
        viewModelScope.launch {
            // 等待 switchSession 落地(currentSessionId 变为目标会话),超时 5s 放弃定位
            val switched =
                withTimeoutOrNull(5000L) {
                    _state.filter { it.currentSessionId == sessionId }.first()
                    true
                } ?: false
            if (switched) {
                setTargetMessage(messageId, query)
            } else {
                Logger.w("ChatVM", "openMessageFromSearch 等待会话切换超时: $sessionId")
            }
        }
    }

    /** v2.x: 消费目标消息 id(滚动定位完成后调用,避免重复触发)。 */
    fun consumeTargetMessage() = miscCoordinator.consumeTargetMessage()

    /** v2.x: 清空高亮消息 id(高亮窗口期结束后调用,停止高亮)。 */
    fun clearHighlightedMessage() = miscCoordinator.clearHighlightedMessage()

    /**
     * 发送当前输入。空文本(且无图片)或正在流式时忽略。
     * P5-G: 若 isDrawMode,走 [generateImage] 而非流式聊天。
     * Phase 8.6: 支持多模态 — 若 pendingImages 非空,把 base64 列表附在 USER 消息上。
     * v1.28: Agent 模式用 agentSessionId,无会话时自动创建(Agent 日常聊天不依赖任务)。
     */

    /** v1.0.92: 卡片回传 — 卡片脚本请求的文本作为用户消息发送。 */
    fun sendFromCard(text: String) {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return
        val sid = displayedSessionId(snapshot) ?: return
        enqueueSend(trimmed, emptyList(), sid)
    }

    /**
     * v2.6.7: 卡片回传（带结构化状态）—— 闭环的关键一步。
     *
     * 与 [sendFromCard] 的区别：卡片不再只把操作压成一句话，而是额外把内部状态
     * （拖动后的数值、选中的条目、计算结果）以 JSON 形式一并交回。宿主把它作为
     * 不可见的 `<card_state>` 尾巴附在用户消息末尾：
     *  - 模型读得到 → 下一轮能接着用这份状态，不用用户重述；
     *  - 气泡不显示 → [stripCardStateFromMessage] 在渲染层剔掉，不污染对话。
     *
     * 不新建消息表列的原因：消息表已是 DB 116，为一句话的元数据再升一版迁移，
     * 风险与收益不成比例；文本尾巴天然跟着消息一起备份、导出、参与上下文裁剪。
     */
    fun sendFromCard(text: String, cardId: String?, data: String?) {
        val trimmed = text.trim()
        val payload = data?.trim()?.takeIf { it.isNotEmpty() }
        if (trimmed.isEmpty() && payload == null) return
        val sid = displayedSessionId(snapshot) ?: return
        val body = if (payload == null) {
            trimmed
        } else {
            io.zer0.muse.ui.markdown.appendCardStateToMessage(
                text = trimmed.ifEmpty { appContext.getString(R.string.chat_card_state_only) },
                cardId = cardId,
                data = payload,
            )
        }
        enqueueSend(body, emptyList(), sid)
    }

    /** 卡片回传 — 富内容卡片保存为工件(保存后按消息关联展示在消息下方)。 */
    fun saveCardAsArtifact(messageId: String, language: String, content: String) {
        val sid = displayedSessionId(snapshot) ?: return
        viewModelScope.launch {
            resultOf {
                artifactRepository.upsert(
                    ArtifactEntity(
                        // 与流式收尾的自动入库共用同一幂等 id：同一张卡手动保存不会另存一份，
                        // 一条消息里多张同语言卡片也各自独立（id 含内容摘要）。
                        id = io.zer0.muse.ui.artifact.RichCardArtifacts.id(messageId, language, content),
                        sessionId = sid,
                        messageId = messageId,
                        title = io.zer0.muse.ui.artifact.RichCardArtifacts.deriveTitle(language, content, appContext),
                        type = "rich_card",
                        content = content,
                        language = language,
                        updatedAt = System.currentTimeMillis(),
                    ),
                )
            }.onSuccess {
                MuseToast.show(appContext.getString(R.string.artifact_saved_to_library))
            }.onError { msg, _ -> Logger.w("ChatVM", "卡片保存工件失败: $msg") }
        }
    }

    /** 解析某条收藏消息的原会话 ID（用于从收藏夹跳回原对话）。 */
    suspend fun resolveFavoriteSourceSessionId(messageId: String): String? = sessionRepository.resolveSourceSessionIdForMessage(messageId)

    /**
     * v2.6.13: 卡片收藏 —— 把卡片收进收藏夹。
     *
     * 卡片不是消息，而收藏页只读 messages 表；所以这里在「卡片收藏专用会话」里落一条
     * favorite=true 的消息（正文是围栏包住的卡片源码）。专用会话已归档，不进任务列表，
     * 也不会把卡片源码带进任何对话上下文。
     *
     * @param cardId 卡片身份（聊天场景为消息 id），用于判重
     */
    fun favoriteCard(cardId: String, language: String, content: String) {
        if (content.isBlank()) return
        viewModelScope.launch {
            resultOf {
                sessionRepository.favoriteCard(cardId = cardId, language = language, content = content)
            }.onSuccess {
                // 重复收藏也提示已收藏：用户要的是“这件事成了”，而不是区分首次与重复。
                MuseToast.show(appContext.getString(R.string.card_favorite_done))
            }.onError { msg, _ ->
                Logger.w("ChatVM", "卡片收藏失败: $msg")
                MuseToast.show(appContext.getString(R.string.card_favorite_failed, msg))
            }
        }
    }

    fun send() {
        composerDraftGeneration += 1
        generationController.send()
    }

    internal fun sendVoiceTurn(origin: VoiceConversationOrigin, text: String): String? =
        generationController.enqueueVoiceTurn(origin.sessionId, origin.assistantId, text)

    internal fun stopVoiceTurn(origin: VoiceConversationOrigin, replyId: String) =
        generationController.stopVoiceTurn(origin.sessionId, replyId)

    /** v1.28: send 的内部实现(发消息 + 启动流式)。 */

    /**
     * v1.200: 尝试根据用户消息自动路由到更合适 Agent/团队。
     * 返回 true 表示已路由并填充 assistant 占位消息，调用方应跳过 launchStream。
     */
    private suspend fun maybeAutoRoute(text: String, assistantMessageId: Uuid, sessionId: String): Boolean {
        if (!settings.multiAgentConfigCache.autoRoutingEnabled) return false
        val currentId = currentAssistantId()
        // v2.x: LLM 语义路由开关开启时走 routeWithLlm,否则走规则路由。
        // routeWithLlm 内部会在 chatService 未注入或异常时自动降级到规则路由。
        val config = settings.multiAgentConfigCache
        val route =
            if (config.llmRoutingEnabled) {
                agentRouter.routeWithLlm(text, excludeAssistantId = currentId)
            } else {
                agentRouter.route(text, excludeAssistantId = currentId)
            }
        if (route.confidence < AUTO_ROUTE_CONFIDENCE_THRESHOLD || route.targetId.isNullOrBlank()) return false
        if (route.targetId == currentId) return false

        val targetType =
            when (route.targetType) {
                "team" -> DelegationContract.DelegationRequest.TargetType.TEAM
                else -> DelegationContract.DelegationRequest.TargetType.ASSISTANT
            }

        val request =
            DelegationContract.DelegationRequest(
                requestId = "auto-${System.currentTimeMillis()}",
                task = text,
                targetType = targetType,
                targetId = route.targetId,
                contextMessages =
                DelegationContextBuilder.build(
                    sessionMessages = _messages.value,
                    maxMessages = DelegationContextBuilder.DEFAULT_MAX_MESSAGES,
                    includeImages = false,
                ),
                timeoutSec = 120,
            )

        // v1.202: 流式呈现 — 先显示"正在委派给 ${name}..."让用户感知中间过程,
        // 而非阻塞调用结束后一次性出现结果。isStreaming=true 让 MessageBubble 显示流式光标。
        val routeTargetName = route.targetName ?: route.targetId
        val pendingText =
            appContext.getString(R.string.chat_auto_route_prefix, routeTargetName) +
                "\n\n" + resolveAuditStateString(R.string.chat_process_delegating, arrayOf(routeTargetName))
        updateAssistant(assistantMessageId, pendingText, "", null, null, null, true)

        val result = skillExecutor.delegateAgent(request)
        val output =
            buildString {
                appendLine(appContext.getString(R.string.chat_auto_route_prefix, route.targetName ?: route.targetId))
                appendLine()
                if (result.success) {
                    append(result.resultText)
                } else {
                    append(result.error ?: appContext.getString(R.string.skill_unknown_error))
                }
            }

        updateAssistant(assistantMessageId, output, "", null, null, null, false)
        _state.update { it.copy(isStreaming = false) }
        // B-1: 会话已删除则跳过落盘,防止删后"复活"。
        if (!generationController.isSessionWritesSuppressed(sessionId)) {
            persistCurrentAssistant(sessionId, assistantMessageId)
        }
        return true
    }

    private val composerOwner = Uuid.random().toString()
    private var composerDraftGeneration = 0L

    internal fun composerRecipient(): String? {
        val state = _state.value
        if (state.isSwitchingSession || ProcessWriteGate.restoring) return null
        return "$composerOwner/${switchGuard.currentToken()}/$composerDraftGeneration/${ProcessWriteGate.generation}/" +
            "${state.isAgentMode}/${displayedSessionId(state).orEmpty()}/${state.currentAssistant?.id.orEmpty()}"
    }

    internal fun visualAttachmentRecipient(): String? = composerRecipient()?.takeUnless { _state.value.isStreaming }

    internal fun applySystemVoiceDraft(expectedRecipient: String?, spoken: String) {
        val text = spoken.trim()
        if (expectedRecipient == null || text.isEmpty()) return
        _state.update { state ->
            if (composerRecipient() != expectedRecipient) state
            else state.copy(
                input = io.zer0.muse.ui.speech.SpeechInput.appendSegment(state.input, text),
                inputHistoryIndex = null,
            )
        }
        if (composerRecipient() == expectedRecipient) persistDraftDebounced(_state.value.input)
    }

    fun pickImage(uri: Uri, context: Context, asOcr: Boolean) {
        val recipient = visualAttachmentRecipient() ?: return
        pickVisualAttachments(VisualAttachmentRequest(recipient, asOcr), listOf(uri), context)
    }

    internal fun pickVisualAttachments(request: VisualAttachmentRequest, uris: List<Uri>, context: Context) {
        imageGenCoordinator.pickVisualAttachments(
            uris = uris,
            context = context.applicationContext,
            asOcr = request.asOcr,
            recipientStillCurrent = { request.belongsTo(visualAttachmentRecipient()) },
            reportError = ::reportError,
        )
    }

    /** Phase 8.6: 移除指定索引的待发送图片。v1.105: 委托至 [ImageGenCoordinator]。 */
    fun removePendingImage(index: Int) {
        imageGenCoordinator.removePendingImage(index)
    }

    /**
     * P5-G + Phase 10.2: 生成图片。
     *
     * 按 Provider 类型分支:
     *  - OpenAI 兼容: 走 ImageService(独立 /images/generations 端点,返回 URL)
     *  - Gemini:      走 streamChat 多模态路径(responseModalities 含 image,收集 ImageDelta base64)
     *  - Anthropic:   不支持(Claude 无原生图像生成能力)
     *
     * Gemini 绘图结果以 data URI 存入 imageUrls(便于 MessageBubble 用 AsyncImage 渲染),
     * 同时存入 imageBase64List(多模态输入回传)。
     */
    private fun generateImage(prompt: String, sessionId: String) {
        imageGenCoordinator.generateImage(
            prompt,
            sessionId,
            ::addError,
        ) { id, content, reasoning, b64, urls, streaming ->
            updateAssistant(id, content, reasoning, b64, urls, null, streaming)
        }
    }

    /**
     * P5-E: 选取文档后解析文本,追加到输入框(以分隔符隔开)。
     * 支持 TXT / Markdown / PDF(原生 PdfRenderer)。
     *
     * v1.105: 委托至 [ChatDocumentCoordinator.pickDocument]。
     */
    fun pickDocument(uri: Uri, context: Context) {
        documentCoordinator.pickDocument(uri, context, ::reportError)
    }

    /** v1.136 T10: 移除待发送文档(用户在 InputBar 芯片上点击移除)。 */
    fun removePendingDocument(index: Int) {
        val docs = _state.value.pendingDocuments.toMutableList()
        if (index in docs.indices) {
            val removed = docs.removeAt(index)
            _state.update { state ->
                state.copy(
                    pendingDocuments = docs,
                    hasDraft = state.hasDraft && ChatInputDraft.capture(state.input, docs).hasContent,
                )
            }
            if (removed.persistWithDraft) persistDraftDebounced(_state.value.input, immediate = true)
        }
    }

    /**
     * v1.0.47 P5-2: 把大段粘贴文本作为 txt 附件加入 [ChatUiState.pendingDocuments]。
     *
     * v2.6.13: 委托到 [ChatDocumentCoordinator.addPastedText] —— 粘贴的长文与上传的
     * 文件走同一条通道：原件落工作区，消息里只留一行引用，正文不再塞进本轮上下文。
     * 不清空输入框(保留用户已输入的其他内容)。
     */
    fun addPastedTextAsDocument(text: String) {
        documentCoordinator.addPastedText(text, appContext, ::reportError)
    }

    /**
     * P5-F / P6-B3: 翻译指定消息到目标语言。
     *
     * v1.0.30 gap4.9: prompt 构建策略与 [TranslateViewModel.buildTranslationPrompt] 统一,
     * 支持可选 style 参数(默认"通用"),并对结果统一调用 stripThinkTags 处理。
     *
     * @param targetLanguage 目标语言中文名(如"中文"/"English"/"日本語"),默认"中文"兼容旧调用
     * @param style 翻译风格(默认"通用",与 TranslateViewModel.TRANSLATION_STYLES 对齐)
     * 翻译结果挂到源消息的 translations 上(UI 以可展开块展示)。
     */
    fun translateMessage(messageId: Uuid, targetLanguage: String = "中文", style: String = "通用") {
        translationCoordinator.translate(messageId, targetLanguage, style)
    }

    /**
     * 应用用户编辑（P0 对话树）：把修改后的文本保存为新用户变体，
     * 保留旧提问/旧助手回复，新建用户版本并启动新回复流。
     */
    fun applyUserEdit(messageId: String, newContent: String) {
        if (_state.value.isStreaming) return
        val sessionId = displayedSessionId() ?: return
        val tree = _conversationTree.value
        val target =
            tree.userNodes.asSequence()
                .flatMap { it.variants.asSequence() }
                .map { it.message }
                .firstOrNull { it.id.toString() == messageId && it.role == MessageRole.USER }
                ?: return
        val edit = tree.editUserMessage(target.id, newContent) ?: return
        _conversationTree.value = edit.tree
        // 列表是 ConversationTree 的投影，此处必须整体替换；改成合并式会造出树中不存在的消息，
        // 被 mergeRebuildMessages 当分支补回，撕裂变体结构。
        _messages.value = edit.tree.displayMessages
        _state.update {
            it.copy(
                input = "",
                hasDraft = false,
                errors = emptyList(),
                isStreaming = true,
                isWaitingFirstToken = true,
            )
        }
        sessionMemoryCache.remove(sessionId)
        edit.newAssistantPlaceholder?.let { placeholder ->
            // 分支消息必须先落库成功，再启动流，避免 turn commit 先于 parent/user variant 写入。
            viewModelScope.launch {
                val persisted =
                    withContext(Dispatchers.IO) {
                        runCatching {
                            edit.newUserMessage?.let { sessionRepository.upsertMessage(sessionId, it) }
                            sessionRepository.upsertMessage(sessionId, placeholder)
                            edit.newUserMessage?.variantGroupId?.let { groupId ->
                                edit.newUserMessage?.variantCount?.let { count ->
                                    sessionRepository.updateVariantCount(groupId, count)
                                }
                            }
                        }.onFailure { e -> Logger.e("ChatVM", "applyUserEdit persist failed", e) }.isSuccess
                    }
                if (persisted) {
                    launchStream(placeholder.id, sessionId, isNewBranch = true)
                } else {
                    _state.update { it.copy(isStreaming = false, isWaitingFirstToken = false) }
                }
            }
        }
    }

    fun editAssistantMessage(messageId: Uuid, newContent: String) = messageController.editAssistantMessage(messageId, newContent)

    /**
     * B7-04: 流式打断后继续生成。
     *
     * 复用最后一条带 [已中断] 标记的 assistant 消息,去掉标记后以
     * resumeFromText 方式从断点续写,不新增消息。
     */
    fun continueGeneration() = generationController.continueGeneration()
    /**
     * 重生成最后一条 assistant 回复: 保留旧回复作为分支,创建新分支并重新请求。
     * 仅当最后一条是 assistant 且非流式时可用。
     */

    /**
     * 重生成当前用户变体下的最后一条 assistant 回复（P0 对话树）。
     * 保留旧回复为助手变体,在当前用户变体下新建助手变体并重新请求。
     */
    fun regenerateLastAssistant() = generationController.regenerateLastAssistant()

    /**
     * 切换消息分支:用户通过 BranchSelector 左右箭头切换同一位置的多版本 assistant 回复。
     */

    /**
     * 切换用户提问变体（P0 对话树）。
     */
    fun selectUserVariant(userGroupId: String, variantIndex: Int) = messageController.selectUserVariant(userGroupId, variantIndex)

    /**
     * 切换助手回复变体（P0 对话树）：作用域仅限当前用户变体下的指定助手组。
     */
    fun selectAssistantVariant(userGroupId: String, assistantGroupId: String, index: Int) =
        messageController.selectAssistantVariant(userGroupId, assistantGroupId, index)

    /**
     * 审批工具调用:用户批准待审批的工具调用。
     */
    fun approveToolCall(toolCallId: String) = toolController.approveToolCall(toolCallId)

    /**
     * F-37: 批准工具调用并注入由调用方(如 Host 网关)提供的任意参数覆盖映射。
     * 用于 web 审批 answered:用户在网页填写参数后,覆盖值透传于此并经
     * [io.zer0.muse.tools.ToolApprovalState.Approved.argOverrides] 合并进工具参数。
     */
    fun approveToolCallWithOverrides(toolCallId: String, argOverrides: Map<String, String>) =
        toolController.approveToolCallWithOverrides(toolCallId, argOverrides)

    /**
     * v1.x: 设置待审批工具调用的参考图覆盖值。
     *
     * 由 ToolApprovalCard 中的"选择图片"按钮触发:用户从相册选择图片后,
     * UI 把图片转为 data URI 传到这里存入 [PendingToolApproval.referenceImageOverride],
     * 批准时由 [approveToolCall] 注入 argOverrides。
     *
     * @param dataUri 形如 "data:image/jpeg;base64,...";传 null 清除已选图片
     */
    fun setToolApprovalReferenceImage(toolCallId: String, dataUri: String?) =
        toolController.setToolApprovalReferenceImage(toolCallId, dataUri)

    /**
     * 更新待审批工具调用的"始终允许"勾选状态。
     */
    fun setToolApprovalAlwaysAllow(toolCallId: String, alwaysAllow: Boolean) =
        toolController.setToolApprovalAlwaysAllow(toolCallId, alwaysAllow)

    /**
     * v1.0.16: 更新待审批工具调用的"本次开启期间批准全部"勾选状态。
     * F-AUDIT: 此前只写 PendingToolApproval.appRunAllowAll(无人读取),按钮形同虚设;
     * 现在同时写 appRunAllowAllTools,让 resolve() 真正读到"本次运行全部放行"。
     */
    fun setToolApprovalAppRunAllowAll(toolCallId: String, allowAll: Boolean) =
        toolController.setToolApprovalAppRunAllowAll(toolCallId, allowAll)

    /**
     * 拒绝工具调用:用户拒绝待审批的工具调用。
     */
    fun denyToolCall(toolCallId: String, reason: String) = toolController.denyToolCall(toolCallId, reason)

    /**
     * P3: 设置当前会话的工具权限模式。
     */
    fun setSessionPermissionMode(mode: SessionPermissionMode) = toolController.setSessionPermissionMode(mode)

    /**
     * v1.x: 获取当前用于工具审批的会话 id(Agent 模式取 agentSessionId,否则取 currentSessionId)。
     *
     * 用于会话级临时允许缓存的键,与 [setSessionPermissionMode] 的会话判定逻辑保持一致。
     */
    private fun currentSessionIdForApproval(): String? {
        return if (_state.value.isAgentMode) _state.value.agentSessionId else _state.value.currentSessionId
    }

    /**
     * v1.x: 持久化单工具策略(由审批卡片"始终允许"按钮触发)。
     *
     * 与本次批准解耦:按钮点击时先持久化策略,再走 onApprove 处理本次调用。
     */
    fun persistToolPolicy(toolCallId: String, policy: ToolApprovalPolicy) = toolController.persistToolPolicy(toolCallId, policy)

    /**
     * v1.x: 把工具加入当前会话的临时允许集合(本会话不再问)。
     *
     * 由 ToolApprovalCard 中的"本会话允许"按钮触发:
     *  1. 把工具名加入 [SessionPermissionStore] 的会话级缓存(仅内存,不持久化)
     *  2. 后续本会话内该工具调用直接 Auto 执行,不再弹审批卡片
     *  3. 切换会话/新建会话时由 [switchSession] / [createNewSession] 清理旧会话缓存
     *
     * 注意:本方法仅更新缓存,不处理当前待审批项 —— 当前调用仍由 [approveToolCall]
     * 通过 onApprove 回调处理(与"始终允许"按钮的模式一致:onPersistPolicy + onApprove)。
     *
     * @param toolCallId 待审批工具调用 id
     */
    fun allowToolForSession(toolCallId: String) = toolController.allowToolForSession(toolCallId)

    /** 待审批调用所属会话,避免切换会话后审批结果串到当前会话。 */
    private val toolApprovalSessions = java.util.concurrent.ConcurrentHashMap<String, String>()

    /** 后台等待中的审批记录,回到对应会话时恢复 UI 卡片。 */
    private val pendingToolApprovalRecords = java.util.concurrent.ConcurrentHashMap<String, PendingToolApproval>()

    /**
     * CHAT-08: 审批超时是否暂停(用户折叠阅读「N 项待审批」期间为 true)。
     * 暂停时 [requestToolApprovalForSession] 的 30s 倒计时冻结,避免审批在用户阅读时被自动拒绝。
     */
    @Volatile
    private var approvalTimeoutPaused = false

    /**
     * CHAT-08: 由 UI 调用 — 折叠审批卡阅读期间暂停/恢复审批超时。
     */
    fun setApprovalTimeoutPaused(paused: Boolean) {
        approvalTimeoutPaused = paused
    }

    /** 取消所有待审批的工具调用(应用级停止或测试清理使用)。 */
    private fun cancelAllPendingApprovals() {
        _state.update { it.copy(pendingToolApprovals = emptyList()) }
        for ((toolCallId, deferred) in toolApprovalResults) {
            deferred.complete(ToolApprovalState.Denied("Generation stopped", source = DenySource.SYSTEM))
            viewModelScope.launch {
                resultOf { PendingToolCallStore.updateState(toolCallId, "ABORTED", "generation_stopped") }
                    .onError { msg, _ -> Logger.w("ChatVM", "审批取消状态落盘失败: $msg") }
            }
            toolApprovalSessions.remove(toolCallId)
            pendingToolApprovalRecords.remove(toolCallId)
        }
        toolApprovalResults.clear()
    }

    private fun cancelPendingApprovalsForSession(sessionId: String?) {
        if (sessionId.isNullOrBlank()) {
            cancelAllPendingApprovals()
            return
        }
        val ids =
            toolApprovalSessions
                .filterValues { it == sessionId }
                .keys
                .toList()
        _state.update { state ->
            state.copy(
                pendingToolApprovals = state.pendingToolApprovals.filterNot { it.toolCallId in ids },
            )
        }
        ids.forEach { toolCallId ->
            toolApprovalResults.remove(toolCallId)?.complete(
                ToolApprovalState.Denied("Generation stopped", source = DenySource.SYSTEM),
            )
            viewModelScope.launch {
                resultOf { PendingToolCallStore.updateState(toolCallId, "ABORTED", "generation_stopped") }
                    .onError { msg, _ -> Logger.w("ChatVM", "审批取消状态落盘失败: $msg") }
            }
            toolApprovalSessions.remove(toolCallId)
            pendingToolApprovalRecords.remove(toolCallId)
        }
    }

    private fun restorePendingApprovalsForSession(sessionId: String) {
        val records =
            pendingToolApprovalRecords
                .filter { (toolCallId, _) -> toolApprovalSessions[toolCallId] == sessionId }
                .values
                .toList()
        _state.update { it.copy(pendingToolApprovals = records) }
    }

    /**
     * 请求用户审批工具调用,挂起直到用户做出决定。
     *
     * P3: 综合三要素决定审批状态:
     *  - 单工具持久化策略([ToolConfigStore])
     *  - 当前会话权限模式([SessionPermissionMode])
     *  - 工具自身风险等级([ToolRiskLevel])
     * 最终由 [ToolPermissionResolver] 统一解析。
     */
    override suspend fun requestToolApproval(
        toolName: String,
        toolCallId: String,
        argsPreview: String,
        args: Map<String, Any?>,
    ): ToolApprovalState {
        val sessionId =
            currentSessionIdForApproval()
                ?: return ToolApprovalState.Denied("No active chat session", source = DenySource.SYSTEM)
        return requestToolApprovalForSession(sessionId, toolName, toolCallId, argsPreview, args)
    }

    /**
     * v2.x 重构 S4: 工具审批已提取到 [io.zer0.muse.ui.chat.ChatToolApprovalCoordinator]。
     * 原实现(4218-4331)原样搬入新类,此处保留委托 —— 纯抽取,行为不变。
     */
    private suspend fun requestToolApprovalForSession(
        sessionId: String,
        toolName: String,
        toolCallId: String,
        argsPreview: String,
        args: Map<String, Any?>,
    ): ToolApprovalState = toolApprovalCoordinator.requestToolApprovalForSession(
        sessionId,
        toolName,
        toolCallId,
        argsPreview,
        args,
    )

    /**
     * v0.29 P0-3: 导出当前会话为 Markdown 文本(用于分享/导出)。
     *
     * v1.105: 委托至 [ChatExportCoordinator.exportSessionAsMarkdown]。
     */
    suspend fun exportSessionAsMarkdown(): String {
        return exportCoordinator.exportSessionAsMarkdown()
    }

    /** 功能4: 导出当前会话为 JSON。 */
    suspend fun exportSessionAsJson(): String {
        return exportCoordinator.exportSessionAsJson()
    }

    /** 功能4: 导出当前会话为纯文本。 */
    suspend fun exportSessionAsPlainText(): String {
        return exportCoordinator.exportSessionAsPlainText()
    }

    /** 功能4: 统一导出入口。 */
    suspend fun exportSession(format: io.zer0.muse.ui.chat.ExportFormat): Pair<String, String> {
        return exportCoordinator.exportSession(format)
    }

    /**
     * 导出当前会话为单文件 HTML(内联 CSS + base64 图片 + highlight.js CDN)。
     *
     * 委托至 [ChatExportCoordinator.exportSessionAsHtml]。
     */
    suspend fun exportSessionAsHtml(): String {
        return exportCoordinator.exportSessionAsHtml()
    }

    /**
     * 导出当前会话为 PDF 文件(Android 原生 PdfDocument,A4 分页)。
     *
     * 委托至 [ChatExportCoordinator.exportSessionAsPdf]。
     * 返回的文件位于 cacheDir/export/,通过 FileProvider 暴露给分享 Intent。
     *
     * @param context Android Context(用于读取 cacheDir)
     */
    suspend fun exportSessionAsPdf(context: android.content.Context): java.io.File {
        return exportCoordinator.exportSessionAsPdf(context)
    }

    /**
     * 启动流式请求。history 取当前 messages 去掉占位 assistant。
     * memory 注入 + ticker 通知在此统一处理,供 send / regenerate 复用。
     *
     * Phase 7: 接入 function calling tool-call 循环 —
     *  1. 发送 messages + tools 给 LLM
     *  2. 收集 ContentDelta / ReasoningDelta / ToolCallDelta
     *  3. 流结束时若累积了 toolCalls,执行工具 → 回填 TOOL 消息 → 再次请求(最多 25 轮防死循环,v1.52 由 5 提升)
     *  4. 无 toolCalls 则正常结束
     *
     * Phase 8.2: 接入 Assistant 配置 —
     *  - 注入 systemPrompt 作为 SYSTEM 消息(放最前)
     *  - 注入 presetMessages(预设对话,放 SYSTEM 之后、用户消息之前)
     *  - 按 [AssistantEntity.contextMessageSize] 截断历史(取最近 N 条)
     *  - 用 Assistant.temperature / maxTokens / reasoningLevel 透传给 ChatService
     *  - 按 Assistant.memoryEnabled / enableTimeReminder 控制 Transformer 管道开关
     *  - 通过 TemplateTransformer 处理 Assistant.messageTemplate 的 {{var}} 变量
     */
    private fun launchStream(assistantId: Uuid, sessionId: String, isNewBranch: Boolean = false, continueFrom: UIMessage? = null) =
        generationController.launchStream(assistantId, sessionId, isNewBranch, continueFrom)

    // v1.0.27 Phase 4-A.1: StreamRunState 抽到 chat/StreamRunState.kt (internal class)
    // 由 ChatStreamCoordinator 与本类共享,catch 块仍可访问 state.builder / state.unmaskPii

    // ===== Phase A: 历史准备 =====
    // v1.0.27 Phase 4-A.2: prepareHistory 抽到 ChatStreamCoordinator

    // ===== Phase B: system prompt 组装 + prefix 消息(含 RAG 注入)=====
    private suspend fun buildSystemPromptForStream(state: StreamRunState) = generationController.buildSystemPromptForStream(state)

    // ===== Phase C+D: Transformer 管道 =====
    // v1.0.27 Phase 4-A.2: applyTransformers 抽到 ChatStreamCoordinator

    // ===== Phase E: 工具定义 + 模型解析 =====
    // v1.0.27 Phase 4-A.2: resolveToolsAndModel 抽到 ChatStreamCoordinator

    // ===== Phase F: PII Guard 遮蔽 =====
    // v1.0.27 Phase 4-A.2: applyPiiGuard 抽到 ChatStreamCoordinator

    // ===== Phase G: 视觉辅助 =====
    // v1.0.27 Phase 4-A.2: prepareVisionContext 抽到 ChatStreamCoordinator

    /**
     * v2.x 工具瘦身阶段1:从会话历史收集"用过的工具"粘性集合。
     *
     * ASSISTANT 消息的 [UIMessage.toolCalls] 即本会话真实(或曾尝试)调用的工具;
     * 只扫最近 [STICKY_HISTORY_SCAN_MESSAGES] 条,长会话不做全量扫描。
     */
    private fun collectStickyToolNames(history: List<UIMessage>): Set<String> {
        val names = mutableSetOf<String>()
        history.asReversed().take(STICKY_HISTORY_SCAN_MESSAGES).forEach { message ->
            message.toolCalls?.forEach { call -> names += call.name }
        }
        return names
    }

    // ===== Phase H: 工具调用循环(含流式 streamRound)=====
    // 返回 true 表示成功完成(可继续 finalizeResponse),false 表示已处理错误并应跳过 finalize。
    /**
     * v2.x 重构 S1: 工具循环体已整体提取到 [io.zer0.muse.ui.chat.ChatToolLoopRunner]。
     *
     * 原实现(L4746-L6137,1392 行,含内嵌 object : ToolLoopHost)原样搬入新类,
     * 此处保留一行委托 —— 纯抽取,行为不变。
     */
    private suspend fun runToolLoop(state: StreamRunState): Boolean = toolLoopRunner.run(state)

    // ===== Phase I: 收尾(状态清理 / debugInfo / 通知 / memory ticker)=====
    private suspend fun finalizeResponse(state: StreamRunState) = generationController.finalizeResponse(state)

    /**
     * v1.97: 切页/切会话/切 Tab 时脱离流式 UI,不停止后台生成。
     *
     * 与 [stop] 的区别:
     * - stop():用户主动停止,取消 SSE 连接 + 生成协程
     * - detachStreaming():切页触发,生成闭包继续在 appScope 运行
     *   - updateAssistant 因 index==-1 静默跳过(不更新错误会话的 messages)
     *   - persistCurrentAssistant 用 builder 内容直接落盘(不依赖 _messages.value)
     *   - 通知仍正常更新(notificationManager 不依赖 _state)
     *   - 切回原会话时从 DB 加载最新内容(含中间落盘)+ 恢复 isStreaming
     */
    private fun detachStreaming() = streamCoordinator.detachStreaming()

    /** 用户点"停止"。 */
    fun stop() = generationController.stop()

    /**
     * A8 流式插话:打断当前生成并立即用输入框内容重定向生成。
     *
     * stop() 同步清 isStreaming(见上),随后 send() 的 canStartGeneration 检查
     * (text 非空 && !isStreaming)即可通过;打断前已生成的内容由流式
     * catch(CancellationException) 块以 [已中断] 标记持久化保留。
     */
    fun interject() {
        stop()
        send()
    }

    /**
     * 断点续传:恢复指定会话的未完成工具调用。
     *
     * 触发场景:用户在上次对话中手动停止流式 / App 崩溃 / 进程被杀,
     * 导致 LLM 已决策的 tool_calls 未执行完毕。下次进入此会话时由 Banner 提示,
     * 用户点"恢复执行"按钮触发本函数。
     *
     * 执行流程:
     *  1. 从 [PendingToolCallStore] 取该会话的全部 pending(按 createdAt 升序)
     *  2. 依次执行(skill 走 SkillExecutor,本地工具走 ToolRegistry)
     *     - 复用 [TOOL_TIMEOUT_MS] 超时;完整工具结果会持久化,长结果按上下文预算处理
     *  3. 每个工具结果构造为 TOOL 消息(保留原始 [PendingToolCallStore.PendingToolCall.toolCallId],
     *     让 LLM 能对应上),持久化到 DB 并追加到 [_messages.value]
     *  4. 全部执行完成后,从 PendingToolCallStore 清理本会话的 pending 记录
     *  5. 追加一个空的 ASSISTANT 占位消息,调 [launchStream] 让 LLM 基于工具结果继续回复
     *
     * 失败容忍:单个工具执行失败不影响其他工具,失败结果仍构造为 TOOL 消息回填给 LLM,
     * 让 LLM 自行决定是否重试或换方案(与正常流式工具调用一致)。
     *
     * @param chatId 会话 id(应等于 [_state.value.currentSessionId])
     */

    /**
     * P0-6: 断点恢复前对单个待恢复工具调用重跑审批。
     *
     * 背景:持久化时"保存后、写审批态前"被杀的调用,其 [PendingToolCallStore.PendingToolCall.executionState]
     * 仍是默认 EXECUTING(而非 APPROVAL_PENDING),旧实现恢复时直接执行 → 高危工具绕过审批。
     * 这里重跑 [ToolPermissionResolver](会话模式 + 参数化策略 + 风险等级),语义与在线调用一致:
     *  - 判 Pending → 重新走审批卡(await 用户决策)
     *  - 判 Denied → 直接丢弃并记录
     *  - 判 Auto/Approved → 放行执行
     *
     * @return null 表示放行执行;非 null 为"不允许执行"的终态(Denied/Answered),调用方丢弃记录并跳过
     */
    private suspend fun recheckApprovalForResume(chatId: String, pending: PendingToolCallStore.PendingToolCall): ToolApprovalState? {
        val args = parseToolArgs(pending.arguments)
        if (pending.toolName == io.zer0.muse.tools.PluginMarketToolsRegistrar.TOOL_MARKET_INSTALL) {
            return requestToolApprovalForSession(
                sessionId = chatId,
                toolName = pending.toolName,
                toolCallId = pending.toolCallId,
                argsPreview = pending.arguments.take(MAX_TOOL_APPROVAL_ARGS_CHARS),
                args = args,
            )
        }
        // P0-6: 风险取 ToolPermissionResolver.riskLevelFor(显式表 + 前缀推断的单一真源,
        // P0-3),不取注册台账值 —— 注册值与显式表脱节时(如 TRUSTED 模式下 HIGH 工具注册为
        // NORMAL)仍会走 Auto,恢复重审形同虚设。
        val risk = ToolPermissionResolver.riskLevelFor(pending.toolName)
        val perToolPolicy = toolConfigStore?.getConfiguredPolicy(pending.toolName)
        val displayedSessionId = currentSessionIdForApproval()
        val mode =
            if (displayedSessionId == chatId) {
                _state.value.sessionPermissionMode
            } else {
                sessionPermissionStore.getMode(chatId, settings.defaultSessionPermissionModeFlow.first())
            }
        val resolved = ToolPermissionResolver.resolve(pending.toolName, risk, mode, perToolPolicy, args)
        return when (resolved) {
            is ToolApprovalState.Pending -> {
                // P0-6: 重新走审批卡 — 复用在线审批链路(await 用户决策)
                requestToolApprovalForSession(
                    sessionId = chatId,
                    toolName = pending.toolName,
                    toolCallId = pending.toolCallId,
                    argsPreview = pending.arguments.take(MAX_TOOL_APPROVAL_ARGS_CHARS),
                    args = args,
                )
            }
            is ToolApprovalState.Denied, is ToolApprovalState.Answered -> resolved
            is ToolApprovalState.Auto, is ToolApprovalState.Approved -> null
        }
    }

    /** P0-6: 解析工具参数 JSON 为 Map<String, String>(参数化策略只读字符串值)。 */
    private fun parseToolArgs(arguments: String): Map<String, Any?> = runCatching {
        val element = io.zer0.common.AppJson.parseToJsonElement(arguments)
        (element as? JsonObject)?.mapValues { (_, value) ->
            (value as? JsonPrimitive)?.contentOrNull ?: value.toString()
        } ?: emptyMap()
    }.getOrNull() ?: emptyMap()

    /**
     * v2.x 重构 S5: 待恢复工具调用已提取到 [io.zer0.muse.ui.chat.ChatToolResumeCoordinator]。
     * 原实现(4467-4657)原样搬入新类,此处保留委托 —— 纯抽取,行为不变。
     */
    fun resumePendingToolCalls(chatId: String) = toolResumeCoordinator.resumePendingToolCalls(chatId)

    /**
     * 断点续传:丢弃指定会话的全部未完成工具调用。
     *
     * 用户在 Banner 上点"丢弃"按钮时触发。清理 PendingToolCallStore 中该会话的记录,
     * 不执行任何工具,Banner 隐藏。已持久化的 ASSISTANT tool_calls 消息保留在 DB 中
     * (作为对话历史的一部分),LLM 下次回复时可能看到自己曾发出 tool_calls 但无对应
     * TOOL 响应 — 这是用户主动丢弃的预期行为,LLM 通常会自行换方案继续。
     *
     * @param chatId 会话 id(应等于 [_state.value.currentSessionId])
     */
    fun discardPendingToolCalls(chatId: String) {
        viewModelScope.launch {
            resultOf { PendingToolCallStore.clearForChat(chatId) }
                .onError { msg, t -> Logger.w("ChatVM", "discardPendingToolCalls 失败: $msg", t) }
            _state.update { it.copy(pendingToolCallCount = 0) }
        }
    }

    override fun onCleared() {
        super.onCleared()
        release()
    }

    /**
     * 释放 TTS/ASR 等资源。
     *
     * v1.92: ChatViewModel 改为 single{} 后 onCleared 永不调用,
     * 由 MuseApp 的 ProcessLifecycleOwner ON_STOP 观察者显式调用。
     */
    fun release() {
        releaseInternal(notifySessionEnd = true)
    }

    /**
     * 应用切后台时释放语音资源，但不把当前会话当作结束会话通知记忆 LLM。
     * 进程回到前台后仍可能继续生成，后台生命周期不应重复排队 completeText。
     */
    fun releaseForBackground() {
        releaseInternal(notifySessionEnd = false)
    }

    private fun releaseInternal(notifySessionEnd: Boolean) {
        // 语音对话模式:取消循环协程并释放 ASR/TTS 资源(避免后台继续录音/朗读)
        stopVoiceConversation()
        // Phase 8.7: ViewModel 销毁时停止 TTS(避免页面退出后继续朗读)
        stopTts()
        // v1.53: 清除 TTS 状态回调,避免单例 TtsManager 持有已销毁 ViewModel 的回调导致内存泄漏
        ttsManager.onStateChange = null
        if (notifySessionEnd) notifySessionEndForCurrent()
        // v1.91: 释放流式 ASR Controller(AudioRecord / WebSocket / 协程 scope)
        // v1.105: 委托至 ChatAudioCoordinator
        audioCoordinator.disposeAsr()
        // v1.x: 释放当前会话的引用计数(与 switchSession / createNewSession 中的 acquire 配对)
        currentSessionIdForApproval()?.let { sessionManager.release(it) }
    }

    /**
     * v1.0.29: 应用切到后台时调用。
     *
     * 如果当前有正在进行的流式生成,启动前台服务通知(让用户知道后台生成进度,
     * 同时保持进程前台优先级防止被系统回收)。前台时不显示通知(避免"正在生成"打扰)。
     */
    fun onAppBackground() {
        // v2.6.8: 退后台后错误横幅不在用户眼前,自动消失读秒必须挂起(见 [scheduleAutoDismiss])。
        appForegroundFlow.value = false
        val activeGenerations = chatGenerationManager.activeGenerations.value
        if (activeGenerations.isNotEmpty()) {
            val latest = activeGenerations.values.maxByOrNull { it.lastUpdatedAt }
            Logger.i(
                "ChatViewModel",
                "background keep-alive started | tasks=${activeGenerations.size} | " +
                    "latestSession=${latest?.sessionTitle ?: "unknown"}",
            )
            runCatching { ChatGenerationService.start(appContext) }
                .onFailure { Logger.w("ChatViewModel", "前台服务启动失败,切后台可能被回收", it) }
        }
    }

    /**
     * 应用切回前台时调用。
     *
     * 仍有生成任务时不能停止前台服务；服务是后台生成的保活身份，
     * 只会在全部任务结束后由 ChatGenerationService 自行退出。
     */
    fun onAppForeground() {
        // v2.6.8: 回前台后错误重新可见,挂起的自动消失读秒继续。
        appForegroundFlow.value = true
        if (chatGenerationManager.activeGenerations.value.isEmpty()) {
            runCatching { notificationManager.updateLiveProgress("", 0, false) }
                .onFailure { Logger.w("ChatVM", "清理进度通知失败: ${it.message}") }
        } else {
            Logger.i(
                "ChatViewModel",
                "foreground resumed; keep generation service alive, tasks=${chatGenerationManager.activeGenerations.value.size}",
            )
        }
        refreshDisplayedSessionFromDatabase()
    }

    /** 从 Room 刷新当前查看会话，不修改导航焦点，也不取消后台生成。 */
    private fun refreshDisplayedSessionFromDatabase() {
        val sessionId = displayedSessionId() ?: return
        val switchToken = switchGuard.begin()
        sessionMemoryCache.remove(sessionId)
        viewModelScope.launch {
            val loaded =
                runCatching {
                    withContext(Dispatchers.IO) { messageController.loadMessagesPaged(sessionId) }
                }.onFailure { Logger.w("ChatVM", "前台刷新会话失败: ${it.message}") }.getOrNull() ?: return@launch
            if (switchGuard.isStale(switchToken) || displayedSessionId() != sessionId) {
                return@launch
            }
            val (messages, hasMore) = loaded
            val isBackgroundStreaming = chatGenerationManager.isStreaming(sessionId)
            val restoredAgentPlans =
                messageController.restoreAgentPlansForSession(
                    sessionId,
                    messages,
                    settleUnfinished = !isBackgroundStreaming,
                )
            if (switchGuard.isStale(switchToken) || displayedSessionId() != sessionId) {
                return@launch
            }
            updateMessages { messages }
            _state.update { state ->
                if (displayedSessionId(state) != sessionId) {
                    state
                } else {
                    state.copy(
                        hasMoreHistory = hasMore,
                        isLoadingMore = false,
                        memoryCacheHit = false,
                        agentPlans = restoredAgentPlans,
                        isStreaming = isBackgroundStreaming,
                        isWaitingFirstToken =
                        isBackgroundStreaming && messages
                            .lastOrNull { it.role == MessageRole.ASSISTANT }
                            ?.let { it.content.isBlank() && it.toolCalls.isNullOrEmpty() }
                            == true,
                    )
                }
            }
            val treeSnapshot = withContext(Dispatchers.IO) { treeSnapshotStore?.load(sessionId) }
            if (displayedSessionId() == sessionId) {
                messageController.rebuildConversationTree(previousOverride = treeSnapshot)
            }
        }
    }

    /**
     * 通知 ticker 当前 session 结束(fire-and-forget)。
     *
     * Phase 8.5 修复: 原实现用 `runBlocking { settings.getSelectedModel() }` 在主线程阻塞,
     * onCleared / createNewSession / switchSession 调用时会 ANR。
     * 改为:model 传 null(MemoryTicker 内部 launchTracked 异步执行,能处理 null model
     * 的降级场景),完全去掉 runBlocking。
     */
    private fun notifySessionEndForCurrent() {
        // v1.0.52 P2-3: 会话结束/切换前触发 AI 记忆自动保存(非阻塞,后台执行)
        triggerMemoryAutoSaveIfNeeded()
        streamCoordinator.notifySessionEndForCurrent()
    }

    /**
     * v1.0.52 P2-3: 触发 AI 记忆自动保存(会话结束/切换时)。
     *
     * 把当前会话的对话历史交给 [MemoryAutoSaveScheduler],由其在后台 scope 中
     * 调 LLM 提取实体/关系/合并/分类,非阻塞,不影响 UI。
     *
     * 仅在 [memoryAutoSaveScheduler] 非空时触发;
     * 历史为空或过短(<2 条)时跳过。
     */
    private fun triggerMemoryAutoSaveIfNeeded() {
        val scheduler = memoryAutoSaveScheduler ?: return
        val sessionId = displayedSessionId() ?: return
        // v1.0.54: 30 秒内同会话去重 — 切 Tab/切会话/重启上下文会反复触发
        //   notifySessionEndForCurrent,每次排队一个 autoSave;网络慢时堆积十几次,
        //   用户感知"回复后一直不停下"(后台持续调用 completeText)。
        val now = System.currentTimeMillis()
        if (sessionId == lastAutoSaveSessionId && now - lastAutoSaveAt < 30_000L) return
        lastAutoSaveSessionId = sessionId
        lastAutoSaveAt = now
        val uiHistory = _messages.value
        if (uiHistory.size < 2) return
        val assistantId = _state.value.currentAssistant?.id ?: "default"
        val scope = if (assistantId == "default") "main" else assistantId
        val locale = "zh-CN"
        // 在排队前捕获当前空间，不能把后台提取永远写入 default；
        // 之后用户切换空间也不会改变这次 session 的归属。
        viewModelScope.launch(Dispatchers.IO) {
            // 记忆提取不能受聊天页首屏分页限制;优先读取完整持久历史,
            // 再补上尚未落库的 UI 消息(例如切换/进程边界上的最后一轮)。
            val dbHistory =
                if (settings.memoryConfigCache.conversationRecallEnabled) {
                    resultOf { sessionRepository.getAllMessagesForWarmup(sessionId) }
                        .onError { msg, t -> Logger.w("ChatVM", "memory full history load failed: $msg", t) }
                        .getOrNull()
                        .orEmpty()
                } else {
                    emptyList()
                }
            val dbIds = dbHistory.mapTo(HashSet()) { it.id }
            val history = if (dbHistory.isEmpty()) {
                uiHistory
            } else {
                dbHistory + uiHistory.filter { it.id !in dbIds }
            }
            if (history.size < 2) return@launch
            val spaceId = settings.currentSpaceIdFlow.firstOrNull().orEmpty().ifBlank { "default" }
            // model 传 null,MemoryLlmClient 实现侧用 Provider 配置的默认模型
            scheduler.scheduleAutoSave(
                sessionId = sessionId,
                history = history,
                assistantId = assistantId,
                spaceId = spaceId,
                scope = scope,
                model = null,
                locale = locale,
            )
        }
    }

    /**
     * v1.80 (M-CVM2): 标记当前 assistant 消息为 [已中断] 并把部分回复落盘。
     *
     * 在流式被取消(用户点停止/切会话)或异常中断时调用,确保已接收的内容不随 ViewModel 销毁丢失。
     * 持久化用 [NonCancellable] 包裹,保证协程被取消时仍能完成 DB 写入
     * (否则 suspend 调用在已取消协程中会立即抛 CancellationException,落盘失败)。
     */
    // A-12/A-14: 透传 expectedAssistantId — [已中断] 只允许标记本轮生成消息
    private suspend fun persistInterruptedAssistant(
        sessionId: String,
        partialMsg: UIMessage? = null,
        expectedAssistantId: Uuid? = null,
        durationMs: Long? = null,
    ) = streamCoordinator.persistInterruptedAssistant(sessionId, partialMsg, expectedAssistantId, durationMs)

    /**
     * v1.43: 周期性落盘 — 把当前 assistant 消息的流中进度持久化到数据库,
     * 让切页/后台后的新 ViewModel 能从 DB 恢复最新内容。
     * 不提取产物(产物只在流式结束后提取),也不附加 citation(流式中 pending)。
     *
     * v1.97 (P1-2): 周期性落盘用 skipFts=true 跳过 FTS 重建(toNgram 对长文本开销大)。
     * 流式结束后最终落盘(直接 upsertMessage)会同步 FTS;中断走 persistInterruptedAssistant 也同步。
     * 若 app 崩溃导致 FTS 漂移,下次启动 ensureFtsIndexConsistent 会自动 rebuild。
     */
    private suspend fun persistCurrentAssistant(sessionId: String, assistantId: Uuid, msg: UIMessage? = null) =
        streamCoordinator.persistCurrentAssistant(sessionId, assistantId, msg, ::addError)

    private fun updateAssistant(
        id: Uuid,
        content: String,
        reasoning: String? = null,
        imageBase64List: List<String>? = null,
        imageUrls: List<String>? = null,
        videoFileUri: String? = null,
        isStreaming: Boolean = false,
    ) = streamCoordinator.updateAssistant(id, content, reasoning, imageBase64List, imageUrls, videoFileUri, isStreaming)

    /**
     * B10: 流式 ThinkTag 实时剥离(轻量纯函数路径)。
     *
     * 只有缓冲内容含 `<think>` 标记时才做视觉转换,其余情况直接走原始
     * [updateAssistant] 快速路径 —— 不含标签的普通流式路径零行为变化。
     *
     * 性能契约(替代原 applyVisualTransform 全管道调用):
     *  - 短路: 先做一次 O(n) 的 `contains("<think>")`,绝大多数 chunk 不含标签,
     *    直接命中快速路径,不触达任何转换逻辑。
     *  - 轻量: 命中时调用 [splitThinkTagsForStreaming] 纯函数(单趟正则 + 单趟字符串拼接),
     *    不再跑 transformerPipeline.applyVisualTransform(那会遍历全部 Transformer
     *    并为每次节流 flush 构造临时消息列表)。
     *  - 触发频率: 每次节流 UI flush 一次(默认 50ms,长文本按 streamFlushIntervalMs 自适应放大),
     *    且仅在内容含 `<think>` 期间;一次生成通常只在开头 think 段落命中。
     *
     * 说明: 流式视觉转换当前唯一实现是 ThinkTag 剥离;若将来新增 visualTransform 钩子,
     * 需评估是否并入本轻量路径(而非无条件回退全管道)。
     */
    private suspend fun updateAssistantWithVisualTransform(assistantId: Uuid, content: String, reasoning: String?, isStreaming: Boolean) {
        val (visualReasoning, visualContent) =
            if (content.contains("<think>", ignoreCase = true)) {
                splitThinkTagsForStreaming(content, reasoning)
            } else {
                reasoning to content
            }
        updateAssistant(assistantId, visualContent, visualReasoning, isStreaming = isStreaming)
    }

    // ── v1.135 / P2-23: 媒体工具结果落盘(工具本体已迁至 MediaGenToolsImpl) ──────

    /**
     * 审计修复 (S-01): 工具执行成功后把含媒体的消息立即落盘。
     *
     * 工具实现见 [io.zer0.muse.tools.MediaGenToolsImpl](App 启动时注册),本方法由
     * [ChatMediaGenHost] 的 persistMediaMessage 回调在"当前会话仍显示中"时调用。
     *
     * 背景: 多轮 Agent Loop 中,工具轮消息 A1 在工具执行前已被
     * ToolOrchestrator.persistAssistantToolMsg 落盘(无媒体字段),此后没有任何代码
     * 重新 upsert A1 — 媒体只存在于内存 _messages,重启/切页后图片视频全部丢失。
     * 收尾合并只处理 finalAssistantMessage(A2),对 A1 是 no-op。
     *
     * 落盘对象取 _messages 中该 id 的当前消息(含 updateAssistant 写入的媒体),
     * 用 NonCancellable 包裹保证取消时也能完成写入。
     */
    private suspend fun persistToolMessageMedia(sessionId: String?, assistantId: Uuid) {
        if (sessionId.isNullOrBlank()) return
        val msg = _messages.value.firstOrNull { it.id == assistantId } ?: return
        // 语音消息只有 voiceUri 一个媒体字段，同样需要立即落盘：新起的语音消息（同一回合
        // 第二条及以后）除此之外没有别的落盘时机，跳过会让整条消息在重启/切页后消失。
        if (msg.imageUrls.isEmpty() && msg.imageBase64List.isEmpty() &&
            msg.videoFileUri == null && msg.voiceUri == null
        ) {
            return
        }
        withContext(Dispatchers.IO + NonCancellable) {
            // B-1: 会话已删除则跳过媒体消息落盘,防止删后"复活"。
            if (generationController.isSessionWritesSuppressed(sessionId).not()) {
                runCatching { sessionRepository.upsertMessage(sessionId, msg) }
                    .onFailure { Logger.e("ChatVM", "媒体消息落盘失败 | session=$sessionId | id=$assistantId", it) }
            }
        }
    }

    // ── Phase 10.1: 任务卡完整调度(v1.134 P1-5 转发到 taskCardCoordinator) ────

    /** 判断工具执行结果是否成功(转发到 taskCardCoordinator)。 */
    private fun isToolResultSuccess(result: String): Boolean = taskCardCoordinator.isToolResultSuccess(result)

    /** 更新任务卡阶段(转发到 taskCardCoordinator)。 */
    private fun updateTaskCardPhase(taskCardId: String, phase: io.zer0.muse.ui.taskcard.TaskCardPhase) =
        taskCardCoordinator.updateTaskCardPhase(taskCardId, phase)

    /** 精准更新单个 TaskStep(转发到 taskCardCoordinator)。 */
    private fun updateTaskCardStep(
        taskCardId: String,
        stepIndex: Int,
        transform: (io.zer0.muse.ui.taskcard.TaskStep) -> io.zer0.muse.ui.taskcard.TaskStep,
    ) = taskCardCoordinator.updateTaskCardStep(taskCardId, stepIndex, transform)

    /** 切换任务卡展开 / 折叠状态(转发到 taskCardCoordinator)。 */
    fun toggleTaskCardExpand(taskCardId: String) = taskCardCoordinator.toggleTaskCardExpand(taskCardId)

    /** 切换任务卡中单个尚未开始工具步骤的暂停意图。 */
    fun toggleTaskStepPause(taskCardId: String, stepId: String) = taskCardCoordinator.toggleTaskStepPause(taskCardId, stepId)

    /** 切换任务卡中所有尚未开始工具步骤的暂停意图。 */
    fun toggleTaskCardPause(taskCardId: String) = taskCardCoordinator.toggleTaskCardPause(taskCardId)

    /**
     * 重试任务卡中失败的步骤(转发到 taskCardCoordinator)。
     *
     * - stepId = "ALL_FAILED":重试全部失败步骤
     * - stepId = 具体 step id:重试单个失败步骤
     *
     * 注意:重试仅更新 UI 状态(FAILED → RUNNING → SUCCESS/FAILED),
     * 不重新请求 LLM(工具参数已在步骤中保留)。
     * 若需要让 LLM 基于新结果继续,用户应手动重生成。
     */
    fun retryFailedStep(taskCardId: String, stepId: String) = taskCardCoordinator.retryFailedStep(taskCardId, stepId)

    // ── Phase 8.2: Assistant 多人格管理 ─────────────────────────────────────

    /**
     * v1.0.54: Agent Tab 切换助手 = 切换该助手的 Agent 对话房间。
     *
     * 设计约束(吸取 8-01 污染教训):
     * - 仅 Agent 模式(isAgentMode=true)有效;任务 Tab 请用 [setSessionAssistant]
     * - 只操作 agentSessionId,绝不碰 currentSessionId(任务会话完全隔离)
     * - 不走 switchSession(绕开其缓存 put/get 与 currentSessionId 更新),
     *   直接 loadMessagesPaged 查 DB,天然避免缓存键污染/空缓存自命中
     * - 切换前停止全部后台生成(旧会话的 Agent Loop 不得继续跑)
     */
    fun switchAgentAssistant(assistantId: String) {
        if (!_state.value.isAgentMode) return
        val targetId = assistantId.ifBlank { "default" }
        // v2.x: 切换序号 — 过期(被更新的切换取代)的异步加载结果在提交前丢弃,防止串会话
        val switchToken = switchGuard.begin()
        // 停止所有后台生成 + 脱离 UI 流式 + 停 TTS/ASR,与 switchSession 一致
        chatGenerationManager.stop()
        runCatching { io.zer0.muse.schedule.ChatGenerationService.stop(appContext) }
        if (_state.value.isStreaming) detachStreaming()
        stopTts()
        disposeAsr()
        notifySessionEndForCurrent()
        viewModelScope.launch {
            // 取 2 条并排除当前会话:命中历史房间则恢复,否则新建
            val recent = sessionRepository.getRecentAgentByAssistant(targetId, 2)
            val current = _state.value.agentSessionId
            val target = recent.firstOrNull { it.id != current }
            val sessionId = target?.id ?: sessionRepository.createAgentSession(assistantId = targetId)
            if (target != null) {
                io.zer0.common.Logger.i("ChatVM", "switchAgentAssistant: 命中历史房间 ${target.id}(assistant=$targetId)")
            } else {
                io.zer0.common.Logger.i("ChatVM", "switchAgentAssistant: 新建房间 $sessionId(assistant=$targetId)")
            }
            // 不再静默篡改主动消息已显式绑定的发送助手，仅在主动消息未绑定任何助手时兜底同步
            runCatching {
                val cfg = settings.proactiveMessageConfigFlow.first()
                if (cfg.agentId.isBlank()) {
                    settings.saveProactiveMessageConfig(cfg.copy(agentId = targetId))
                }
            }
            // 切换会话引用计数(与 setAgentMode 一致)
            // v2.6.0 (AUD-UI-F4): 旧会话引用在**读取后立即快照并释放**,避免
            // “读旧值”与“释放”之间被另一次切换插入 —— 原实现两行紧邻但都在
            // 协程内,快速 A→B 连续切换时 B 可能 release 掉 A 刚 acquire 的新会话,
            // 引用计数被多减,5s idle reaper 会把仍在使用的会话资源清掉。
            val previousAgentSessionId = _state.value.agentSessionId
            sessionManager.acquire(sessionId)
            if (previousAgentSessionId != null && previousAgentSessionId != sessionId) {
                sessionManager.release(previousAgentSessionId)
            }
            // 预加载消息(直接查 DB,不读缓存),一次性更新状态
            val (messages, hasMore) = messageController.loadMessagesPaged(sessionId)
            if (switchGuard.isStale(switchToken)) {
                // 已被更新的切换取代:释放本次 acquire,丢弃加载结果
                sessionManager.release(sessionId)
                Logger.i("ChatVM", "switchAgentAssistant 结果过期,丢弃: $sessionId")
                return@launch
            }
            val permissionMode =
                sessionPermissionStore.getMode(
                    sessionId,
                    settings.defaultSessionPermissionModeFlow.first(),
                )
            val assistant =
                assistantRepository.getById(targetId)
                    ?: assistantRepository.getById("default")
            val restoredAgentPlans =
                messageController.restoreAgentPlansForSession(
                    sessionId,
                    messages,
                    // 切换助手已停止生成，旧计划应收尾，不要留下转圈卡。
                    settleUnfinished = true,
                )
            // 跨会话装载，新旧列表无可合并关系，禁止改成合并式；已有 SessionSwitchGuard 双检。
            _messages.value = messages
            _state.update {
                it.copy(
                    agentSessionId = sessionId,
                    currentAssistant = assistant,
                    errors = emptyList(),
                    hasMoreHistory = hasMore,
                    isLoadingMore = false,
                    lastHistoryLoadCount = 0,
                    isStreaming = false,
                    // v1.0.72 fix: 切换助手清空引用(防跨会话污染)
                    replyingTo = null,
                    replyQuoteOverride = null,
                    taskCards = emptyMap(),
                    toolCallHistory = emptyList(),
                    agentPlans = restoredAgentPlans,
                    visionAssistedMessageIds = emptySet(),
                    visionProgress = null,
                    sessionPermissionMode = permissionMode,
                    listFirstVisibleItemIndex = messages.lastIndex.coerceAtLeast(0),
                    listFirstVisibleItemScrollOffset = 0,
                )
            }
            refreshContextInfo()
        }
    }

    /**
     * 切换当前会话绑定的 Assistant。
     * - 持久化到 sessions.assistantId
     * - 更新 currentAssistant 状态(影响下一次 launchStream)
     * - 不重新发消息(避免误触发);用户可手动重生成
     */
    fun setSessionAssistant(assistantId: String) {
        val sessionId = displayedSessionId() ?: return
        viewModelScope.launch {
            sessionRepository.setSessionAssistant(sessionId, assistantId)
            val assistant =
                assistantRepository.getById(assistantId)
                    ?: assistantRepository.getById("default")
            _state.update { it.copy(currentAssistant = assistant) }
        }
    }

    /** 新增 Assistant。返回新 id。 */
    fun createAssistant(name: String, callback: (String) -> Unit = {}) {
        viewModelScope.launch {
            val id = "assistant-" + System.currentTimeMillis()
            val now = System.currentTimeMillis()
            assistantRepository.upsert(
                AssistantEntity(
                    id = id,
                    name = name.ifBlank { resolveAuditStateString(R.string.assistant_new_default_name, arrayOf()) },
                    avatarEmoji = "",
                    // v1.0.51: 新建助手预填默认 prompt(从 assets 加载,带 locale 回落)
                    systemPrompt = assistantRepository.loadDefaultPrompt(),
                    createdAt = now,
                    updatedAt = now,
                ),
            )
            callback(id)
        }
    }

    /** 更新 Assistant 字段(任意 subset)。 */
    fun saveAssistant(assistant: AssistantEntity) {
        val now = System.currentTimeMillis()
        val saved = assistant.copy(updatedAt = now)
        viewModelScope.launch {
            resultOf { assistantRepository.upsert(saved) }
                .onSuccess {
                    // Phase 8.5 修复: 用含新 updatedAt 的 saved 刷新 currentAssistant,避免 UI 拿到旧对象
                    if (_state.value.currentAssistant?.id == assistant.id) {
                        _state.update { it.copy(currentAssistant = saved) }
                    }
                }
                .onError { msg, t ->
                    Logger.e("ChatVM", "saveAssistant failed", t)
                    reportError(appContext.getString(R.string.err_chat_assistant_save_failed, msg))
                }
        }
    }

    /**
     * v2.x（用户反馈）: 删除 Assistant —— 默认助手也可删（条件保护）。
     *
     * 规则:
     *  - 至少保留 2 个助手才允许删除（删默认后必须有接替者）;
     *  - 不允许删当前会话绑定的助手（原保护保留）;
     *  - 删除的是默认助手（id=default 或默认指针指向的）时，
     *    自动把默认指针切到另一个助手。
     * @param onDeleteDefaultBlocked 删除被拒绝（只剩一个助手）时的回调，用于 UI 提示。
     */
    fun deleteAssistant(id: String, onDeleteDefaultBlocked: ((String) -> Unit)? = null) {
        if (_state.value.currentAssistant?.id == id) return
        viewModelScope.launch {
            val assistants = assistantRepository.getAll()
            if (assistants.size < 2) {
                onDeleteDefaultBlocked?.invoke(appContext.getString(R.string.err_chat_assistant_delete_last))
                return@launch
            }
            val defaultId = settings.getDefaultAssistantId()
            // 删除的是默认助手 → 先把指针切到另一个助手（保证任意时刻都有默认助手）
            if (id == defaultId || id == "default") {
                val successor = assistants.firstOrNull { it.id != id }
                if (successor == null) {
                    onDeleteDefaultBlocked?.invoke(appContext.getString(R.string.err_chat_assistant_delete_last))
                    return@launch
                }
                settings.saveDefaultAssistantId(successor.id)
                Logger.i("ChatVM", "deleteAssistant: 默认助手 $id 将被删除，默认指针切至 ${successor.id}")
            }
            resultOf { assistantRepository.delete(id) }
                .onError { msg, t ->
                    Logger.e("ChatVM", "deleteAssistant failed", t)
                    reportError(appContext.getString(R.string.err_chat_assistant_delete_failed, msg))
                }
        }
    }

    /**
     * Phase 8.3: 切换消息收藏状态。
     * - 同步 DB(乐观先改 UI 列表,DB 失败回滚)
     * - 同时更新 messages(当前会话)与 favoriteMessages(跨会话列表)两个 state 字段
     *
     * Phase 8.5 修复: 原实现只在 `messages`(当前会话)里找 target,跨会话取消收藏
     * (FavoritesScreen 点掉非当前会话的收藏)会因 target==null 直接 return,完全失效。
     * 改为:先查 currentSession messages,找不到再查 favoriteMessages(跨会话收藏列表)。
     */
    fun toggleFavorite(messageId: Uuid) {
        // v1.0.88 (S-4): 收藏变更同步失效内存缓存 — 否则会话缓存里消息的
        // favorite 状态陈旧(气泡收藏图标与收藏面板不一致)。
        displayedSessionId()?.let { sessionMemoryCache.remove(it) }
        miscCoordinator.toggleFavorite(messageId)
    }

    /**
     * 把收藏状态改成指定值（外部入口用：网页端长按菜单）。
     *
     * 与 [toggleFavorite] 共用同一套乐观更新与回滚，区别只是目标状态由调用方给定，
     * 重复设置到同一状态不会翻转。
     */
    fun setMessageFavorite(messageId: Uuid, favorite: Boolean) {
        displayedSessionId()?.let { sessionMemoryCache.remove(it) }
        miscCoordinator.setFavorite(messageId, favorite)
    }

    /**
     * 删除一批消息（外部入口用：网页端多选删除）。
     *
     * 与 [deleteMessage] 的区别：不停掉该会话的在途生成、不抑制后续落盘 ——
     * 外部删的是历史消息，不该顺手把手机端正在跑的回复掐了。逐条走
     * [ChatMiscCoordinator.deleteMessage]，消息列表、对话树与 DB 三处保持一致。
     */
    fun deleteMessages(messageIds: List<Uuid>) {
        if (messageIds.isEmpty()) return
        displayedSessionId()?.let { sessionMemoryCache.remove(it) }
        messageIds.forEach { id ->
            miscCoordinator.deleteMessage(id)
            _conversationTree.value = _conversationTree.value.removeMessage(id)
        }
    }

    /** 功能1: 设置消息表情回应(null = 取消)。 */
    fun setReaction(messageId: Uuid, reaction: String?) {
        val messageIdStr = messageId.toString()
        viewModelScope.launch {
            sessionRepository.setMessageReaction(messageIdStr, reaction?.takeIf { it.isNotEmpty() })
            // 乐观更新 UI
            updateMessages { list ->
                list.map { msg ->
                    if (msg.id == messageId) msg.copy(reaction = reaction?.takeIf { it.isNotEmpty() }) else msg
                }
            }
        }
    }

    /**
     * v1.104 U7: 设置收藏分组标签(null = 移到未分组)。
     *
     * 乐观更新 favoriteMessages(立即改 tag,UI 立即响应);
     * favoriteTags 列表由 DAO Flow 自动重新发射,无需手动维护。
     * DB 写失败时回滚 favoriteMessages 中的 tag 字段。
     */
    fun setMessageFavoriteTag(messageId: Uuid, tag: String?) = miscCoordinator.setMessageFavoriteTag(messageId, tag)

    /**
     * v1.104 U7: 设置当前收藏夹的分组筛选条件。
     *
     *  - null = 显示全部
     *  - 非空字符串 = 仅显示该 tag
     *  - [FAVORITE_TAG_UNGROUPED] = 仅显示未分组
     *
     * FavoritesScreen 顶部 FilterChip 点击时调用。
     */
    fun setFavoriteTagFilter(tag: String?) = miscCoordinator.setFavoriteTagFilter(tag)

    /**
     * v1.48: 删除单条消息(长按菜单"删除消息")。
     *
     * 乐观更新 UI,失败时回滚并提示。
     */
    fun deleteMessage(messageId: Uuid) {
        // v1.0.85 (T-2): 删除消息同步失效会话内存缓存 — 否则切走再切回时命中
        // 删除前的旧快照,已删消息"复活"(用户反馈:删了重进还在)。
        val sessionId =
            displayedSessionId()
        sessionId?.let { sessionMemoryCache.remove(it) }
        // B-1: 删除前停止该会话在途生成并禁止后续落盘,防止已删消息被流式"复活"。
        generationController.stopGenerationForSession(sessionId)
        generationController.suppressSessionWrites(sessionId)
        miscCoordinator.deleteMessage(messageId)
        // v1.0.80 (T-4): 同步对话树 — 删除后若树仍保留被删消息,切回会话时
        // rebuildConversationTree 会用 mergeRebuildMessages 把旧树消息合并回来,
        // 再经 healBranchCounts 写回 DB,导致已删消息"复活"且旧消息时序错乱。
        _conversationTree.value = _conversationTree.value.removeMessage(messageId)
        val tree = _conversationTree.value
        val sid = sessionId
        if (sid != null) {
            viewModelScope.launch(Dispatchers.IO) { treeSnapshotStore?.save(sid, tree) }
        }
    }

    /**
     * U-16: 删除目标消息及其后全部消息(截断语义)。
     * 文档 §4 承诺"只删这条,或连同后续一起删"。数据层走 sessionRepository.truncateFrom,
     * UI 层由 [ChatMiscCoordinator.deleteMessagesFrom] 乐观更新并于失败回滚。
     */
    fun deleteMessageWithFollowing(messageId: Uuid) {
        val sessionId =
            displayedSessionId() ?: return
        sessionMemoryCache.remove(sessionId)
        // B-1: 删除前停止该会话在途生成并禁止后续落盘,防止已删消息被流式"复活"。
        generationController.stopGenerationForSession(sessionId)
        generationController.suppressSessionWrites(sessionId)
        miscCoordinator.deleteMessagesFrom(messageId, sessionId)
        // 同步对话树:移除该消息节点(后续节点由 DB 截断,切回时 rebuild 纠正)
        _conversationTree.value = _conversationTree.value.removeMessage(messageId)
        val tree = _conversationTree.value
        viewModelScope.launch(Dispatchers.IO) { treeSnapshotStore?.save(sessionId, tree) }
    }

    // ── B7-01: 消息多选批量操作 ──────────────────────────────────────────

    fun setSelectionMode(enabled: Boolean) {
        _state.update {
            it.copy(
                selectionMode = enabled,
                selectedMessageIds = if (enabled) it.selectedMessageIds else emptySet(),
            )
        }
    }

    fun toggleMessageSelection(messageId: Uuid) {
        _state.update {
            val id = messageId.toString()
            it.copy(
                selectedMessageIds =
                if (id in it.selectedMessageIds) {
                    it.selectedMessageIds - id
                } else {
                    it.selectedMessageIds + id
                },
            )
        }
    }

    fun selectAllMessages(ids: Collection<String>) {
        _state.update { it.copy(selectedMessageIds = ids.toSet()) }
    }

    /** B7-03: 滚动到底部时标记当前会话已读。 */
    fun markSessionRead() {
        val sessionId = displayedSessionId() ?: return
        // 新会话消息可能尚未加载（_messages 为空），此时也必须按 messageCount 标记已读，
        // 否则 lastReadCount 一直为 0，messageCount - lastReadCount > 0，新会话永远显示“未读 1”。
        viewModelScope.launch {
            val session = _state.value.sessions.find { it.id == sessionId }
            val last = _messages.value.lastOrNull()
            val readCount = session?.messageCount?.coerceAtLeast(_messages.value.size) ?: _messages.value.size
            sessionRepository.updateLastReadMessage(sessionId, last?.id?.toString() ?: "", readCount)
        }
    }

    fun deleteSelectedMessages() {
        val ids = _state.value.selectedMessageIds
        if (ids.isEmpty()) return
        ids.forEach { id ->
            runCatching { Uuid.parse(id) }.getOrNull()?.let { deleteMessage(it) }
        }
        _state.update { it.copy(selectionMode = false, selectedMessageIds = emptySet()) }
    }

    /**
     * v2.6.9（用户反馈）: 批量收藏选中的消息。
     *
     * 用户原话：“那个选择对话我本来以为就是收藏，没想到居然是长按复制”。
     * 多选条以前只有全选/复制/删除/导出，确实没有收藏。
     *
     * P3-10: 写库收敛到 [ChatMiscCoordinator.favoriteMessages]（与单条 toggle
     * 同一套乐观更新 + 失败回滚），这里只负责选中态清理与结果反馈。
     */
    fun favoriteSelectedMessages() {
        val ids = _state.value.selectedMessageIds
        if (ids.isEmpty()) return
        _state.update { it.copy(selectionMode = false, selectedMessageIds = emptySet()) }
        val uuids = ids.mapNotNull { id -> runCatching { Uuid.parse(id) }.getOrNull() }
        // 收藏影响气泡星标与会话缓存，与 toggleFavorite 一致地让缓存失效。
        displayedSessionId()?.let { sessionMemoryCache.remove(it) }
        viewModelScope.launch {
            val added = miscCoordinator.favoriteMessages(uuids)
            miscCoordinator.reportBatchFavorite(added = added, total = ids.size)
        }
    }

    // ── Phase 9.1 (M13): 文件夹分组 CRUD ──────────────────────────────────

    /** 新建文件夹。 */
    fun createFolder(name: String) = miscCoordinator.createFolder(name, ::reportError)

    /** 重命名文件夹。 */
    fun renameFolder(id: String, name: String) = miscCoordinator.renameFolder(id, name, ::reportError)

    /** 删除文件夹(关联会话移到未分组)。 */
    fun deleteFolder(id: String) = miscCoordinator.deleteFolder(id, ::reportError)

    /** 切换文件夹展开/折叠状态。 */
    fun toggleFolderExpanded(id: String, expanded: Boolean) = miscCoordinator.toggleFolderExpanded(id, expanded)

    /** 移动会话到文件夹(folderId=null = 移到未分组)。 */
    fun moveSessionToFolder(sessionId: String, folderId: String?) = miscCoordinator.moveSessionToFolder(sessionId, folderId, ::reportError)

    /** P0-1 修复: 切换会话置顶状态。 */
    fun togglePinned(sessionId: String) = miscCoordinator.togglePinned(sessionId, ::reportError)

    /** B7-05: 持久化置顶会话拖拽后的新顺序。 */
    fun reorderPinnedSessions(ids: List<String>) = miscCoordinator.reorderPinnedSessions(ids, ::reportError)

    /**
     * Phase 8.4: 切换联网搜索开关(InputBar 上的图标按钮)。
     * 仅改 UI 即时反馈 + 持久化到 settings(下次启动恢复)。
     */
    fun toggleWebSearch() = settingsController.toggleWebSearch()

    /** v0.39: 切换深度思考开关(仅运行时状态,不持久化,下次进入会话恢复助手默认)。 */
    fun toggleDeepThinking() = settingsController.toggleDeepThinking()

    /**
     * v1.0.47 P5-6: 循环深度思考级别(LOW → MEDIUM → HIGH → XHIGH → LOW)。
     *
     * 仅在 [ChatUiState.deepThinkingEnabled]=true 时由 UI 级别胶囊调用。
     * 不含 OFF/OFF 由 toggleDeepThinking 负责;此处只调档位。
     */
    fun cycleDeepThinkingLevel() = settingsController.cycleDeepThinkingLevel()

    /** v1.43: 选中产物卡片,打开 ArtifactViewerDialog。 */
    fun selectArtifact(artifact: io.zer0.muse.data.artifact.ArtifactEntity) = mediaController.selectArtifact(artifact)

    /** v1.43: 关闭产物卡片查看弹窗。 */
    fun dismissArtifactViewer() = mediaController.dismissArtifactViewer()

    internal fun saveReplyChecklist(messageId: String) {
        val sessionId = displayedSessionId() ?: return
        viewModelScope.launch {
            resultOf {
                val source = sessionRepository.getMessageById(messageId)
                if (source == null || source.sessionId != sessionId || !source.role.equals(MessageRole.ASSISTANT.name, ignoreCase = true)) {
                    return@resultOf null
                }
                val reply = io.zer0.muse.transformer.InternalMarkupSanitizer.displayContent(source.content)
                artifactRepository.createChecklist(sessionId, messageId, appContext.getString(R.string.artifact_type_checklist), reply)
            }.onSuccess { artifact ->
                if (artifact == null) {
                    MuseToast.show(appContext.getString(R.string.artifact_checklist_empty_reply))
                } else if (displayedSessionId() == sessionId) {
                    selectArtifact(artifact)
                }
            }.onError { _, error ->
                Logger.w("ChatVM", "Could not create checklist: " + error?.javaClass?.simpleName)
                MuseToast.show(appContext.getString(R.string.artifact_checklist_save_error))
            }
        }
    }

    /** v1.43: 观察某条消息关联的产物卡片列表。 */
    fun observeArtifactsByMessage(messageId: String): kotlinx.coroutines.flow.Flow<List<io.zer0.muse.data.artifact.ArtifactEntity>> =
        mediaController.observeArtifactsByMessage(messageId)

    fun observeArtifactsByMessages(messageIds: List<String>): Flow<List<ArtifactEntity>> =
        mediaController.observeArtifactsByMessages(messageIds)

    /** v1.45: 缓存列表滚动位置,切页/后台后恢复。 */
    fun onListScrollPositionChanged(index: Int, offset: Int) = messageController.onListScrollPositionChanged(index, offset)

    /**
     * v2.6.7: 从聊天页横幅一键恢复工具执行。
     *
     * 用户打开「暂停工具执行」后，每个工具都只会回「已暂停、本轮未执行真实操作」，
     * 看上去很像联网/工具坏了。横幅给一个一键关掉的出口，不必再去翻设置。
     */
    fun resumeToolExecution() {
        viewModelScope.launch {
            resultOf { settings.updateChatPreferences { it.copy(pauseToolExecution = false) } }
                .onError { msg, _ -> Logger.w("ChatVM", "resumeToolExecution 失败: $msg") }
        }
    }

    /** v1.45: 切换指定消息 mood 块的展开/折叠状态。 */
    fun toggleMessageMoodExpanded(messageId: String) = messageController.toggleMessageMoodExpanded(messageId)

    /** v1.45: 切换指定消息 reasoning 块的展开/折叠状态。 */
    fun toggleMessageReasoningExpanded(messageId: String) = messageController.toggleMessageReasoningExpanded(messageId)

    /** v1.64: 切换指定消息 reflection 块的展开/折叠状态。 */
    fun toggleMessageReflectionExpanded(messageId: String) = messageController.toggleMessageReflectionExpanded(messageId)

    /** v2.4.6: 切换指定消息译文块的展开/折叠状态。 */
    fun toggleMessageTranslationExpanded(messageId: String) = messageController.toggleMessageTranslationExpanded(messageId)

    /**
     * Phase 8.7 / v3.0: 切换或合成微信式语音条。
     *
     *  - 若消息已绑定可用语音条 → 直接点按播放/暂停；
     *  - 若未绑定 → 后台合成为本地语音条后静默展示（默认点按才播，不再直接后台干念）。
     */
    fun toggleTts(messageId: Uuid, content: String) {
        val existingUri = _messages.value.firstOrNull { it.id == messageId }?.voiceUri?.takeIf { it.isNotBlank() }
        val resolvedExisting = existingUri?.let { voiceMessageStore?.resolve(it) }
        if (resolvedExisting == null && _state.value.speakingMessageId != messageId && !ttsManager.isEngineAvailable()) {
            MuseToast.show(
                appContext.getString(
                    if (ttsManager.initFailedState.value) {
                        R.string.speech_tts_init_failed
                    } else {
                        R.string.tts_not_ready
                    },
                ),
            )
            return
        }
        audioCoordinator.toggleTts(messageId, content, ::reportError)
    }

    /** 回复完成后若开启了「自动附带语音条」，在后台合成为点按才播的对话语音条。 */
    private fun maybeGenerateAutoVoiceBar(assistantId: String, sessionId: String, messageId: Uuid) {
        if (voiceMessageStore == null) return
        if (voiceState.state.value != VoiceConversationState.IDLE) return
        if (!ttsManager.isEngineAvailable()) return
        viewModelScope.launch {
            val enabled = runCatching {
                io.zer0.muse.data.assistant.VoiceReplyPolicyStore.of(appContext).autoVoiceBarFor(assistantId)
            }.getOrDefault(false)
            if (!enabled) return@launch
            val msg = _messages.value.firstOrNull { it.id == messageId }
                ?: sessionRepository.getMessageAsUiMessage(messageId.toString())
                ?: return@launch
            if (!msg.voiceUri.isNullOrBlank()) return@launch
            val speakable = io.zer0.muse.transformer.InternalMarkupSanitizer.exportContent(msg.content)
            if (speakable.isBlank()) return@launch
            audioCoordinator.synthesizeVoiceBarForMessage(
                sessionId = sessionId,
                messageId = messageId,
                rawContent = speakable,
                notifyReady = false,
            )
        }
    }

    /** 将本轮回复末尾模型判断需要主动跟进的 `<proactive_thought>` 写入牵挂账本（含可选定时唤醒）。 */
    private fun persistExtractedProactiveThoughts(assistantId: String, messageId: Uuid, rawContent: String) {
        val repo = proactiveThoughtRepository ?: return
        viewModelScope.launch(Dispatchers.IO) {
            val scheduler = org.koin.core.context.GlobalContext.getOrNull()
                ?.let { runCatching { it.get<io.zer0.muse.proactive.ProactiveScheduler>() }.getOrNull() }
            io.zer0.muse.proactive.ProactiveThoughtRecorder.persistFromModelOutput(
                repo = repo,
                scheduler = scheduler,
                assistantId = assistantId,
                sourceIdPrefix = "turn_$messageId",
                rawContent = rawContent,
            )
        }
    }

    /** Phase 8.7: 停止当前朗读(切换会话/退出页面时调用)。v1.105: 委托至 [ChatAudioCoordinator]。 */
    fun stopTts() {
        audioCoordinator.stopTts()
    }

    // ── v1.91: 流式 ASR(v1.105 委托至 ChatAudioCoordinator)─────────────

    /** v1.91: 开始流式录音识别。v1.105: 委托至 [ChatAudioCoordinator]。 */
    fun startStreamingAsr(): Boolean {
        val recipient = composerRecipient() ?: return false
        return audioCoordinator.startStreamingAsr { composerRecipient() == recipient }
    }

    /** v1.91: 停止流式录音,等待最后结果。v1.105: 委托至 [ChatAudioCoordinator]。 */
    fun stopStreamingAsr() {
        if (composerRecipient() == null) audioCoordinator.disposeAsr()
        else audioCoordinator.stopStreamingAsr()
    }

    /** v1.91: 取消流式录音(恢复原始输入框文本)。v1.105: 委托至 [ChatAudioCoordinator]。 */
    fun cancelStreamingAsr() {
        audioCoordinator.cancelStreamingAsr()
    }

    /** v1.91: 释放 ASR Controller(会话切换/ViewModel 销毁时)。v1.105: 委托至 [ChatAudioCoordinator]。 */
    fun disposeAsr() {
        audioCoordinator.disposeAsr()
    }

    /**
     * Phase 9.3 (M2): 保存 ASR 配置。v1.105: 委托至 [ChatAudioCoordinator]。
     *
     * ⚠️ 入参必须是用户编辑后的原始配置(来自 `settings.asrConfigFlow` 或设置页).
     * **不得传入 `state.asrConfig`** —— 那个副本可能已被供应商配置覆盖(跟随供应商时
     * baseUrl/apiKey/model 取供应商值),落盘会把供应商密钥写进 `asr_config_json`。
     */
    fun saveAsrConfig(config: io.zer0.muse.asr.AsrConfig) {
        audioCoordinator.saveAsrConfig(config)
    }

    /**
     * Phase 9.3 (M2): 判断当前是否应走 API 录音路径(而非系统 Intent)。
     * v1.105: 委托至 [ChatAudioCoordinator]。
     */
    fun shouldUseApiRecording(): Boolean {
        return audioCoordinator.shouldUseApiRecording()
    }

    // ── 语音对话模式(完整 ASR + AI + TTS 循环)──────────────────────────────

    /**
     * 进入语音对话模式:开始首轮 LISTENING 并启动状态机循环观察。
     *
     * 前置条件:
     *  - RECORD_AUDIO 权限已授予(UI 层负责检查/申请)
     *  - ASR API 已配置([shouldUseApiRecording] 返回 true),否则报错退出
     *
     * 状态流转:IDLE → LISTENING(启动 ASR)→ 用户点「结束」→ THINKING →
     * SPEAKING(TTS 朗读)→ LISTENING(连续对话)→ ...
     *
     * 本段输入何时结束由用户决定:ASR 不会把“录音结束”自动当成提交信号。
     */
    fun startVoiceConversation() = mediaController.startVoiceConversation()

    /**
     * 退出语音对话模式:停止 ASR/TTS,取消循环观察协程,状态归零。
     *
     * 调用时机:用户点击关闭按钮(X)、页面退出、ViewModel 销毁。
     */
    fun stopVoiceConversation() = mediaController.stopVoiceConversation()

    /**
     * 中断当前语音对话状态(用户点击主按钮)。
     *
     * 行为:
     *  - LISTENING:停止 ASR,丢弃当前转写
     *  - THINKING:停止 ASR + 停止 AI 生成
     *  - SPEAKING:停止 TTS 朗读
     *  - IDLE:无操作
     *
     * 中断后状态回到 IDLE,等待用户再次点击主按钮开始新一轮对话。
     */
    fun interruptVoiceConversation() = mediaController.interruptVoiceConversation()

    /**
     * 语音对话主按钮(非按住式 toggle)：
     *  - IDLE：开始一轮对话
     *  - LISTENING 且正在录音：结束本段输入并提交
     *  - LISTENING 但未在录音：重新开始录音
     *  - THINKING / SPEAKING：中断当前回复
     */
    fun toggleVoiceConversation() = mediaController.toggleVoiceConversation()

    /**
     * 启动一轮 ASR 录音,识别文本通过回调写入 [_voiceConversationTranscript]。
     *
     * 注意:不写入输入框字段(语音对话模式不走 InputBar 文本流),
     * 与 [io.zer0.muse.ui.chat.ChatAudioCoordinator.startStreamingAsr] 区分。
     */
    /** 语音对话循环观察协程已迁至 ChatMediaController。 */

    /**
     * 启动状态机循环观察协程:监听 ASR/流式/TTS 状态切换,自动驱动状态机循环。
     *
     * 三个观察点(单一 collect,内部分支处理):
     *  1. LISTENING 期间 ASR isRecording 由 true → false：仅当用户已显式结束本段输入(已先置
     *     pendingCommit)时取本轮累积文本提交 → THINKING；否则(Error / 服务端收尾 / 空文本)
     *     不发消息，已累积文本保留，回到 LISTENING 重新收音（累积为空才给「再说一次」轻提示）
     *  2. THINKING 状态下 isStreaming 由 true → false：AI 回复完成，取最后一条 assistant 消息调 TTS → SPEAKING
     *  3. SPEAKING 状态下 isSpeaking 由 true → false：TTS 朗读完成，恢复录音 → LISTENING(连续对话)
     *
     * THINKING / SPEAKING 期间麦克风保持关闭(TTS 不自录)，只在回到 LISTENING 时重开。
     *
     * 协程在 [stopVoiceConversation] / [interruptVoiceConversation] 时被 cancel。
     */
    /** 语音对话状态机循环观察协程已迁至 ChatMediaController。 */

    /** 查询系统 TTS 可用声音列表(切换语音 Bottom Sheet 用)。 */
    fun getAvailableTtsVoices(): List<android.speech.tts.Voice> = mediaController.getAvailableTtsVoices()

    /** 当前生效的 TTS 声音名称(用于切换语音 Sheet 标记选中项)。 */
    fun currentTtsVoiceName(): String = mediaController.currentTtsVoiceName()

    /**
     * 切换 TTS 声音:立即应用到 TtsManager,并持久化到 Settings(下次启动仍生效)。
     *
     * @param voiceName 系统 TTS Voice 的 name(来自 [getAvailableTtsVoices])
     */
    fun setTtsVoice(voiceName: String) = mediaController.setTtsVoice(voiceName)

    /**
     * Phase 8.4: 保存 Web 搜索配置(Settings 页编辑后调用)。
     * Phase 8.5 修复:同步调用 CompositeWebSearchService.updateConfig 使运行时切换立即生效。
     */
    fun saveWebSearchConfig(config: WebSearchConfig) {
        viewModelScope.launch {
            // v1.117: 改用 resultOf 避免吞 CancellationException(saveWebSearchConfig 是 suspend)
            resultOf { settings.saveWebSearchConfig(config) }
            // 同步刷新运行时 service,避免下次 search 仍用启动时旧 config
            (webSearchService as? io.zer0.muse.web.CompositeWebSearchService)?.updateConfig(config)
        }
    }

    // ── Phase 8.5: QuickMessages / Lorebook / PromptInjection ────────────

    /**
     * Phase 8.5: 切换当前模式(用于 PromptInjection)。
     * "default" 表示无注入;其他模式触发对应 PromptInjection 条目。
     */
    fun setMode(mode: String) {
        // v1.80 (M-CVM5): 原子更新
        _state.update { it.copy(currentMode = mode) }
    }

    /** Phase 8.5: 取当前可用的模式列表(预置 + 数据库中已有的)。 */
    fun getAvailableModes(): List<Pair<String, String>> = promptInjectionRepository.presetModes

    /**
     * Phase 8.5: 插入快捷消息到输入框。
     * 支持 {{input}} / {{clipboard}} / {{date}} 模板变量替换。
     * 若模板包含 {{input}},替换为当前输入框内容;否则追加到输入框末尾。
     */
    fun insertQuickMessage(quickMessage: QuickMessageEntity, clipboardText: String = "") {
        val currentInput = _state.value.input
        val rendered =
            quickMessageRepository.renderTemplate(
                template = quickMessage.content,
                currentInput = currentInput,
                clipboard = clipboardText,
            )
        // 若模板原文包含 {{input}},rendered 已替换;否则把渲染结果作为新输入
        val newInput =
            if (quickMessage.content.contains("{{input}}")) {
                rendered
            } else if (currentInput.isBlank()) {
                rendered
            } else {
                "$currentInput\n\n$rendered"
            }
        // v1.80 (M-CVM5): 原子更新
        _state.update { it.copy(input = newInput) }
    }

    internal fun applyChatDraft(
        content: String,
        sessionId: String?,
        isAgentMode: Boolean,
        replaceInput: String?,
        imageBase64: String? = null,
    ): Boolean {
        val current = _state.value
        if (current.isAgentMode != isAgentMode || displayedSessionId(current) != sessionId) return false
        if (replaceInput != null && current.input != replaceInput) return false
        if (content.isBlank()) return false
        val input = if (replaceInput != null || current.input.isBlank()) content else "${current.input}\n\n$content"
        updateInput(input, imageBase64)
        return true
    }

    /** Phase 8.5: 解析 Assistant.quickMessageIdsJson / lorebookIdsJson / modeInjectionIdsJson。 */
    private fun parseIdList(json: String): List<String> = runCatching { idListJson.decodeFromString<List<String>>(json) }
        .getOrDefault(emptyList())

    // ── Phase 8.5: Lorebook / PromptInjection / QuickMessage CRUD(管理页用) ──

    /**
     * v1.97 (P1-1): 懒加载全部 Lorebook 条目(管理页进入时调用)。
     * 替代原 init 中的常驻 Flow 收集器,减少聊天主流程的无谓 DB 观察开销。
     */
    fun refreshLorebooks() = miscCoordinator.refreshLorebooks()

    /** ST-01: 收藏列表加载失败后的重试入口。 */
    fun retryLoadFavorites() = loadFavorites()

    /** ST-01: 归档会话列表加载失败后的重试入口。 */
    fun retryLoadArchivedSessions() = loadArchivedSessions()

    /** ST-01: 世界书列表加载失败后的重试入口。 */
    fun retryLoadLorebooks() = miscCoordinator.refreshLorebooks()

    /** ST-01: 观察跨会话收藏消息,失败时记录 [favoritesError] 供收藏页错误态展示。 */
    private fun loadFavorites() {
        viewModelScope.launch {
            try {
                sessionRepository.observeAllFavorites().collect { favs ->
                    _state.update { it.copy(favoriteMessages = favs, isFavoritesLoading = false, favoritesError = null) }
                    // §11-4: 标注旧版本收藏(重新生成后收藏指向旧行)。查询失败不能拖垮列表展示。
                    _staleFavoriteIds.value = runCatching { sessionRepository.staleFavoriteIds(favs) }
                        .getOrDefault(emptySet())
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.update {
                    it.copy(
                        isFavoritesLoading = false,
                        favoritesError = e.message ?: appContext.getString(R.string.common_load_failed),
                    )
                }
            }
        }
    }

    /** ST-01: 观察已归档会话,失败时记录 [archivedSessionsError] 供归档页错误态展示。 */
    private fun loadArchivedSessions() {
        viewModelScope.launch {
            try {
                sessionRepository.observeArchived().collect { archived ->
                    _state.update { it.copy(archivedSessions = archived, archivedSessionsError = null) }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.update { it.copy(archivedSessionsError = e.message ?: appContext.getString(R.string.common_load_failed)) }
            }
        }
    }

    /** Lorebook: 新增或更新。 */
    fun saveLorebook(entity: LorebookEntity) = miscCoordinator.saveLorebook(entity)

    /** Lorebook: 删除。 */
    fun deleteLorebook(id: String) = miscCoordinator.deleteLorebook(id)

    /**
     * v1.97 (P1-1): 懒加载全部 PromptInjection 条目(管理页进入时调用)。
     */
    fun refreshPromptInjections() = miscCoordinator.refreshPromptInjections()

    /** PromptInjection: 新增或更新。 */
    fun savePromptInjection(entity: PromptInjectionEntity) = miscCoordinator.savePromptInjection(entity)

    /** PromptInjection: 删除。 */
    fun deletePromptInjection(id: String) = miscCoordinator.deletePromptInjection(id)

    /**
     * v1.97 (P1-1): 懒加载全部 QuickMessage 条目(管理页进入时调用)。
     */
    fun refreshAllQuickMessages() = miscCoordinator.refreshAllQuickMessages()

    /** QuickMessage: 新增或更新。 */
    fun saveQuickMessage(entity: QuickMessageEntity) = miscCoordinator.saveQuickMessage(entity)

    /** QuickMessage: 删除。 */
    fun deleteQuickMessage(id: String) = miscCoordinator.deleteQuickMessage(id)
    private suspend fun persistCheckpointAndReleaseOutbox(
        state: StreamRunState,
        sessionId: String,
        userMessageId: String,
        assistantMessageId: String,
        content: String,
        createdAt: Long,
    ) {
        val pendingOutboxId = state.outboxId
        val checkpointPersisted = resultOf {
            if (pendingOutboxId != null) {
                sessionRepository.upsertGenerationCheckpointAndDeleteOutbox(
                    sessionId = sessionId,
                    userMessageId = userMessageId,
                    assistantMessageId = assistantMessageId,
                    content = content,
                    createdAt = createdAt,
                    outboxId = pendingOutboxId,
                )
            } else {
                sessionRepository.upsertGenerationCheckpoint(
                    sessionId = sessionId,
                    userMessageId = userMessageId,
                    assistantMessageId = assistantMessageId,
                    content = content,
                    createdAt = createdAt,
                )
            }
        }.onError { msg, _ -> Logger.w("ChatVM", "generation checkpoint 写入失败: $msg") }.isSuccess
        if (checkpointPersisted && pendingOutboxId != null) {
            state.outboxId = null
        }
    }
}
