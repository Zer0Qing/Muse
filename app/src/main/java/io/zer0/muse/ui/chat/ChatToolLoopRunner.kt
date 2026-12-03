package io.zer0.muse.ui.chat
import io.zer0.ai.core.ChatRequestMode
import io.zer0.ai.core.ChatStopReason
import io.zer0.ai.core.ChatStreamEvent
import io.zer0.ai.core.MessageRole
import io.zer0.ai.core.Model
import io.zer0.ai.core.ProviderSpecificConfig
import io.zer0.ai.core.ProviderType
import io.zer0.ai.core.ReasoningLevel
import io.zer0.ai.core.ToolCall
import io.zer0.ai.core.UIMessage
import io.zer0.common.Logger
import io.zer0.common.Perf
import io.zer0.common.resultOf
import io.zer0.muse.R
import io.zer0.muse.chat.InternalPromptMarkers
import io.zer0.muse.data.artifact.ArtifactExtractor
import io.zer0.muse.data.chat.rewrite.ConversationEventDraft
import io.zer0.muse.data.chat.rewrite.ConversationEventType
import io.zer0.muse.data.chat.rewrite.ConversationRebuildFlagStore
import io.zer0.muse.data.chat.rewrite.MessageCommitRequest
import io.zer0.muse.data.chat.rewrite.buildCommitParts
import io.zer0.muse.data.session.ConversationTurnEntity
import io.zer0.muse.data.session.MessageMarkers
import io.zer0.muse.notification.MuseNotificationTarget
import io.zer0.muse.session.WarmupHistory
import io.zer0.muse.tools.SessionToolLoadRegistry
import io.zer0.muse.tools.StreamRoundParams
import io.zer0.muse.tools.StreamRoundResult
import io.zer0.muse.tools.ToolApprovalState
import io.zer0.muse.tools.ToolExposurePolicy
import io.zer0.muse.tools.ToolLoopHost
import io.zer0.muse.tools.ToolLoopParams
import io.zer0.muse.tools.ToolRoundPresentationPolicy
import io.zer0.muse.transformer.CompressionPolicy
import io.zer0.muse.transformer.ContextBudget
import io.zer0.muse.transformer.TransformContext
import io.zer0.muse.ui.artifact.RichCardArtifacts
import io.zer0.muse.ui.chat.render.mergeFinalAssistantMedia
import io.zer0.muse.ui.common.feedback.MuseToast
import io.zer0.muse.util.ErrorMessages
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * v2.6.15: 本轮 assistant 消息的产出模型戳。
 *
 * 思考块回放的同模型守卫靠这个字段判定来源（见 ProviderPayloadNormalizer.stripCrossModelReasoning）：
 * 没有它，历史思考块就永远被当成“来源未知”，守卫形同虚设。
 *
 * 取值顺序：本轮实际使用的模型 > 消息上已有的戳。为什么本轮模型优先：发送时的占位消息只能用
 * 当时的选择作估算，真正开始生成后可能因助手专属模型 / 工具轮模型 / 兜底切换而不同，
 * 而这条消息的内容正是那一轮产出的；沿用旧戳会把它标成另一个模型，反而把合法回放剥掉。
 */
internal fun roundAssistantModelId(roundModel: Model?, existing: UIMessage?): String? =
    roundModel?.id?.takeIf { it.isNotBlank() } ?: existing?.modelId?.takeIf { it.isNotBlank() }

/**
 * 上下文溢出（请求超出模型窗口）的判据。
 *
 * provider 各家用词不同，同一家不同版本也会换文案，所以判据做成「短语表 + 状态码表」：
 * 新增一家只需往表里加一行，不动判定逻辑。输入是 provider 拼好的错误文案
 * （已带 HTTP 状态码与响应 body 摘要，见各 Provider 的 parseErrorMessage）。
 *
 * 表里刻意不放「too many tokens」「token limit」这类宽泛短语：限流（TPM）文案里也常出现，
 * 一旦误判成溢出，就会在限流时白花一次压缩请求，还把上下文压短一截。
 */
internal object ContextOverflowSignals {
    /** 单条命中即判溢出（比较前统一转小写，所以表内全部小写）。 */
    private val PHRASES: List<String> =
        listOf(
            // OpenAI 系（含 DeepSeek / Moonshot / 大部分中转站）
            "context_length_exceeded",
            "maximum context length",
            "context length exceeded",
            "reduce the length of the messages",
            // 窗口类表述
            "context window exceeded",
            "context window exceeds",
            "exceeds the context window",
            "exceeds the maximum number of tokens",
            "maximum number of tokens allowed",
            // Anthropic
            "prompt is too long",
            // 通用输入长度
            "input is too long",
            "input length exceeds",
            "range of input length",
            "exceeded model token limit",
            "\u8f93\u5165\u8fc7\u957f",
            // 请求体过大：与「上下文放不下」是同一个处置（压缩后重发）
            "request entity too large",
            "request is too large",
            "payload too large",
        )

    /**
     * 需要成对出现的判据。
     *
     * 中文文案常把「上下文」与「超出/过长」拆开说，单独任一个词都太宽（如
     * 「max_tokens 超过上下文长度」这种参数错误），所以要求两者同时出现。
     */
    private val PAIRS: List<Pair<String, String>> =
        listOf(
            "\u4e0a\u4e0b\u6587" to "\u8d85",
            "\u4e0a\u4e0b\u6587" to "\u8fc7\u957f",
            "context" to "too long",
        )

    /** 状态码判据：413 在语义上就是「请求体放不下」，与溢出同一处置。 */
    private val STATUS_PATTERNS: List<Regex> = listOf(Regex("""\bhttp\s+413\b"""))

    /** 错误文案是否为上下文溢出。null / 空串一律判否。 */
    fun matches(message: String?): Boolean {
        val text = message?.trim().orEmpty()
        if (text.isEmpty()) return false
        val lower = text.lowercase()
        if (PHRASES.any { lower.contains(it) }) return true
        if (PAIRS.any { (first, second) -> lower.contains(first) && lower.contains(second) }) return true
        return STATUS_PATTERNS.any { it.containsMatchIn(lower) }
    }
}

/**
 * 上下文溢出恢复的「一次性」闸门。
 *
 * 整个请求生命周期只允许做一次「压缩 + 重发」：压缩必然缩短历史，反复压会越压越短，
 * 最后还是撞窗口，只是把真实内容一起丢了。所以先占位再压缩：占位之后无论成败都不再
 * 试第二次，直接报原错误。
 */
internal class ContextOverflowRecovery {
    /** 本次请求是否已用过恢复机会。 */
    var used: Boolean = false
        private set

    /** 是否应当尝试恢复：溢出文案 + 不是网络中断 + 机会还在。 */
    fun canRecover(error: String?, streamInterrupted: Boolean): Boolean =
        !used && !streamInterrupted && ContextOverflowSignals.matches(error)

    /** 占用本次请求唯一的恢复机会。 */
    fun markUsed() {
        used = true
    }
}

/**
 * 溢出后的一次恢复：压缩一轮历史，成功则把压缩后的历史交给调用方重发。
 *
 * @param compress 实际压缩动作；返回 null 表示压缩器没法腾出空间（消息太少 / 无净收益）。
 * @return 压缩后的历史；null 表示放弃恢复，调用方应直接报原错误。
 */
internal suspend fun recoverFromContextOverflow(
    error: String?,
    streamInterrupted: Boolean,
    recovery: ContextOverflowRecovery,
    compress: suspend () -> List<UIMessage>?,
): List<UIMessage>? {
    if (!recovery.canRecover(error, streamInterrupted)) return null
    // 先占位再压缩：压缩本身要发一次模型请求，失败也不能把机会退回去
    recovery.markUsed()
    return compress()
}

@Suppress(
    "LongParameterList", "LongMethod", "ComplexMethod", "TooGenericExceptionCaught",
    "ReturnCount", "CyclomaticComplexMethod", "NestedBlockDepth", "ThrowsCount",
    "TooManyFunctions", "LargeClass", "ComplexCondition", "LoopWithTooManyJumpStatements",
)
internal class ChatToolLoopRunner(
    private val host: ChatToolLoopHostBridge,
) {

    /**
     * 用量流水记录器。
     *
     * 走全局容器取单例，避免为一个旁路能力改动整个构造链；
     * 取不到时静默跳过，统计缺失不能影响对话。
     */
    private val usageRecorder: io.zer0.muse.data.stats.UsageRecorder? by lazy {
        runCatching {
            org.koin.core.context.GlobalContext.get().get<io.zer0.muse.data.stats.UsageRecorder>()
        }.getOrNull()
    }

    /**
     * 原 ChatViewModel.runToolLoop。
     * 所有对 ViewModel 成员/方法的访问经 [host] 桥接,保持行为等价。
     */
    suspend fun run(state: StreamRunState): Boolean {
        val experiments = state.experiments
        val sessionId = state.sessionId
        val sessionTitle = state.sessionTitle
        val streamStartedAt = state.streamStartedAt
        // B5-01: 生成检查点 — 记录本轮用户消息与生成起始时间,供进程被杀后恢复
        val checkpointUserMessageId = state.conversationHistory.lastOrNull { it.role == MessageRole.USER }?.id?.toString() ?: ""
        val checkpointCreatedAt = streamStartedAt
        val pendingRagCitations = state.pendingRagCitations
        val assistant = state.assistant
        val effectiveModel = state.effectiveModel
        val effectiveProviderConfig = state.effectiveProviderConfig
        // C-12: 工具模型配置(可为 null)—— 仅"工具轮"(上一轮结果含 toolCalls 的续接轮)使用,
        // 最终回复轮切回主模型 effectiveModel,避免主模型视觉被 toolModel 降级为文本路由。
        val toolModel = state.toolModel
        val toolProviderConfig = state.toolProviderConfig
        val tools = state.tools
        val effectiveTemperature = state.effectiveTemperature
        val topP = assistant?.topP
        val reasoningLevel = state.reasoningLevel
        val searchConfig = host.stateStore.state.value.webSearchConfig
        // v2.6.10: 原生搜索改成「能力判定」而不是「类型判定」。
        // 是否走 Responses 端点由 ProviderSpecificConfig.OpenAI.useResponseApi 决定，
        // 而 DeepSeek 这类预置供应商标的是 ProviderType.OPENAI + useResponseApi=true，
        // 请求确实打到 /v1/responses。原来只认 OPENAI_RESPONSES 枚举，导致这类
        // 供应商的 Auto 模式永远拿不到原生搜索，一路退回本地抓取。
        val providerSupportsNativeSearch =
            when (effectiveProviderConfig?.type) {
                ProviderType.GEMINI, ProviderType.OPENAI_RESPONSES -> true
                ProviderType.OPENAI ->
                    // 只有明确开了 Responses 的 OpenAI 类才具备 web_search_preview 能力
                    (effectiveProviderConfig?.resolvedSpecific() as? ProviderSpecificConfig.OpenAI)
                        ?.useResponseApi == true
                else -> false
            }
        val nativeWebSearchEnabled =
            searchConfig.enabled &&
                searchConfig.mode in
                setOf(
                    io.zer0.muse.web.WebSearchMode.AUTO,
                    io.zer0.muse.web.WebSearchMode.NATIVE,
                ) && providerSupportsNativeSearch
        val localWebSearchEnabled =
            searchConfig.enabled &&
                searchConfig.mode != io.zer0.muse.web.WebSearchMode.OFF &&
                !nativeWebSearchEnabled
        val conversationHistory = state.conversationHistory
        val unmaskPii: (String) -> String = state::unmaskPii
        // 工具执行上下文由宿主捕获，模型不能通过参数切换记忆 scope/space。
        val toolExecutionContext =
            io.zer0.muse.tools.ToolExecutionContext(
                scope = assistant?.id?.takeIf { it.isNotBlank() && it != "default" } ?: "main",
                spaceId = host.settings.currentSpaceIdFlow.firstOrNull().orEmpty().ifBlank { "default" },
                assistantId = assistant?.id,
                // v2.x 阶段3:宿主会话 id — find_tools 装载等按会话生效
                sessionId = state.sessionId,
                // 卡片的身份是承载它的消息 id。模型拿不到它，只能由宿主注入 ——
                // 否则 update_card_data 没有任何可靠的 key 可用。
                messageId = state.assistantId.toString(),
                allowsNativeNavigation = true,
                allowsForegroundClipboard = true,
            )

        // v1.42: 流式过程中 UI/通知/token 更新采用字符+时间双阈值节流,降低重组频率。
        // 这些变量仅在 streamRound 内使用,跨轮共享、重试时重置(与原实现一致)。
        var firstTokenTime = 0L // v2.3: 首 token 到达时间
        var lastLoggedCharCount = 0
        var lastUiUpdateChars = 0
        var lastUiUpdateAt = streamStartedAt
        var lastReasoningUiUpdateChars = 0
        var lastNotifChars = 0
        var lastNotifAt = streamStartedAt
        var lastTokenUpdateChars = 0
        var lastTokenUpdateAt = streamStartedAt
        // v1.43: 流式中周期性落盘,避免切页/后台后丢失进度。
        var lastPersistChars = 0
        var lastPersistAt = streamStartedAt
        // v1.0.4: 自适应切片状态 — 仅对 ContentDelta(文本流)生效,不影响 Reasoning/ToolCall。
        // pendingBuilder 累积未输出到 UI 的 delta,50ms 节流触发时按 computeAdaptiveSlice() 取切片。
        val pendingBuilder = StringBuilder()
        val chunkIntervals = ArrayDeque<Long>(STREAM_SLIDE_WINDOW)
        var lastChunkAt = 0L
        // 上下文溢出恢复机会：整次请求(含所有工具轮与内部重试)只允许用一次。
        // 放在 run 作用域而不是 params 里，是因为 streamRound 的递归重试都会落到这里，
        // 不需要每层手动传递，也不会因为重试重置。
        val overflowRecovery = ContextOverflowRecovery()

        /**
         * v1.0.4: 根据流式速率(滑动平均)计算本次 50ms 节流应输出的字符数。
         *
         * - 间隔越大(慢速流,如 Reasoning)→ rate 越小 → 切片越小(细粒度,最小 2)
         * - 间隔越小(快速流,如纯文本)→ rate 越大 → 切片越大(批量,最大 240)
         * - 无样本时返回基准值 STREAM_SLICE_BASE
         */
        fun computeAdaptiveSlice(currentLength: Int): Int {
            // v2.0: 长文本阶段刷新节拍变慢,切片同步放大,保证屏幕上的流入速度不降。
            val flushScale = host.streamFlushIntervalMs(currentLength).toDouble() / STREAM_THROTTLE_MS.toDouble()
            if (chunkIntervals.isEmpty()) {
                return (STREAM_SLICE_BASE * flushScale).toInt().coerceIn(STREAM_SLICE_MIN, STREAM_SLICE_MAX)
            }
            val avgInterval = chunkIntervals.average().toLong()
            // rate = 50ms / avgInterval:间隔 50ms → rate=1;间隔 500ms → rate=0.1;间隔 5ms → rate=10
            val rate = (50.0 / maxOf(1L, avgInterval)).coerceIn(0.1, 10.0)
            return (STREAM_SLICE_BASE * rate * flushScale).toInt().coerceIn(STREAM_SLICE_MIN, STREAM_SLICE_MAX)
        }

        // Phase 2: 工具调用循环下沉到 ToolOrchestrator
        // v1.135: 记录当前助手消息 id,供媒体生成类工具更新消息 UI。
        // A-13: 启动新一轮生成时递增代际令牌,使上一轮在途工具执行的媒体写入失效。
        host.generationState.toolAssistantId = state.currentAssistantId
        host.generationState.activeToolSessionId = state.sessionId
        host.nextToolGenerationToken()
        // C-17: 本代媒体登记表清零(上一代遗留 id 不参与本代收尾兜底)
        host.generationState.toolMediaMessages.clear()
        val baseHistorySize = conversationHistory.size
        // v2.x: 工具定义占用在本轮生成里算一次就存下来 —— 工具清单（[tools]）整轮不变，
        // 而编排器每轮会问两次 contextBudgetTokens()，每次都过一遍 schema 的 BPE 编码是纯浪费。
        // TokenEstimator.estimateToolDefinitions 内部另有一层按内容指纹的缓存，这里是第二层。
        // 取不到按 0 计，与原行为一致（预算宁可略宽，不能算不出来）。
        var toolDefinitionTokensCache: Int? = null
        // B10: 流式 ThinkTag 实时剥离已接入 — 挂点在 flushPendingToUi(节流触发的 UI 更新),
        // 由 updateAssistantWithVisualTransform 完成: 先 O(n) contains("<think>") 短路,
        // 命中时才调用 transformer 层纯函数 splitThinkTagsForStreaming(见 ThinkTagTransformer.kt),
        // 把剥离后的 content / reasoning 喂回 updateAssistant。不含标签的普通流式路径
        // 零行为变化,50ms / 自适应切片节流机制本身未改动。
        val toolLoopHost =
            object : ToolLoopHost {
                /**
                 * v2.x: 本轮可用的上下文预算 = 窗口 − 预留量，口径与自动压缩触发一致
                 * （见 [shouldAutoCompress]）。宿主在这里只提供"还剩多少可用"，
                 * 编排器据此做零请求的本地重建，避免生成中途把窗口撞爆。
                 */
                override fun contextBudgetTokens(): Int {
                    val window = host.stateStore.state.value.contextMaxTokens
                    if (window <= 0) return 0
                    val toolTokens =
                        toolDefinitionTokensCache
                            ?: runCatching {
                                io.zer0.muse.util.TokenEstimator.estimateToolDefinitions(tools)
                            }.getOrDefault(0).also { toolDefinitionTokensCache = it }
                    // 与压缩触发共用同一套拆解：输出预留和安全余量必须一起扣，
                    // 否则这里以为还能塞、那边已经开始压缩，同一轮里出现两种判断。
                    // 工具定义按本轮真实要发的那批算（[tools] = 路由快照里的 definitions，
                    // 每轮再按命中情况收窄，所以它是实际发送量的上界）；不抽它，额度会系统性偏宽，
                    // 工具链撞到窗口也没有压缩机会。系统提示仍传 0：system 消息就在
                    // conversationHistory 里，编排器已按历史计入，再扣一道就重复了。
                    return ContextBudget.compute(
                        contextWindow = window,
                        systemTokens = 0,
                        toolTokens = toolTokens,
                        maxOutputTokens = effectiveModel?.maxOutputTokens ?: 0,
                    ).historyBudget
                }

                /**
                 * 插话通道：把用户在生成期间排进待发送队列的话交出去，由编排器在
                 * 下一轮请求前作为 USER 消息插入 —— 用户不必等整轮跑完，也不必按停止
                 * 把已经做完的工作一起丢掉。
                 *
                 * 取件规则（宁可漏取，不可错取）：
                 *  - 只取 [PendingMessage.sessionId] 与本轮会话一致的条目。
                 *    属于别的会话的排队消息被取走，等于在那段对话里塞进用户没说过的话，
                 *    而且它会成为模型后续推理的依据 —— 这是数据污染，不是延迟问题。
                 *    sessionId 为 null 的（旧数据/入队时无会话）同样不取。
                 *  - 另外要求本轮会话正在显示。用户切到别的会话后入队的内容不属于这次运行，
                 *    留在队列里等他自己发。
                 *  - 只取纯文本条目。带图片的条目仍走原有排队：媒体要过发送管道的
                 *    落盘与挂载链路，在这里二次实现会静默丢附件。
                 *  - 取走即落盘 + 推 UI，插话在会话里是一条真实的用户消息；否则重进
                 *    会话会看到助手在对着一句不存在的话作答。
                 */
                override suspend fun drainSteeringMessages(): List<String> {
                    val snap = host.accessor.snapshot
                    val displayed =
                        if (snap.isAgentMode) snap.agentSessionId == sessionId else snap.currentSessionId == sessionId
                    if (!displayed) return emptyList()
                    val steering = selectSteeringMessages(snap.sendQueue, sessionId)
                    if (steering.isEmpty()) return emptyList()
                    host.accessor.update { it.copy(sendQueue = it.sendQueue - steering.toSet()) }
                    for (item in steering) {
                        val msg = UIMessage(role = MessageRole.USER, content = item.text)
                        runCatching { host.sessionRepository.appendMessage(sessionId, msg) }
                            .onFailure { Logger.w("ChatVM", "插话消息落盘失败: ${it.message}") }
                        host.accessor.updateMessages { list -> list + msg }
                    }
                    host.messageController.rebuildConversationTree()
                    return steering.map { it.text }
                }

                override suspend fun streamRound(params: StreamRoundParams): StreamRoundResult {
                    val round = params.round
                    // Client-side tools necessarily use follow-up provider requests so the model can
                    // incorporate tool results. Keep reasoning visible for every round when the
                    // user enabled it; providers that do not support reasoning still legitimately
                    // produce no reasoning delta.
                    val exposeRoundThinking = ToolRoundPresentationPolicy.exposeReasoning(round)
                    // A-14: 每轮开始把当前轮占位消息 id 同步回 state — 中断恢复(catch 块)依赖
                    // state.currentAssistantId 定位"本轮生成消息",此前只在 runToolLoop 收尾更新,
                    // 多轮工具循环中段被取消时指向旧轮次,导致 [已中断] 落错消息。
                    state.currentAssistantId = params.currentAssistantId
                    if (!state.shadowTurnStarted && ConversationRebuildFlagStore.current.shadowEventsEnabled) {
                        state.shadowTurnStarted = true
                        val now = System.currentTimeMillis()
                        host.conversationService.startTurn(
                            ConversationTurnEntity(
                                turnId = state.turnId,
                                sessionId = sessionId,
                                inputUserMessageId = checkpointUserMessageId,
                                assistantMessageId = params.currentAssistantId.toString(),
                                phase = "STREAMING",
                                streamId = state.streamId,
                                generationSerial = state.generationSerial,
                                startedAt = state.streamStartedAt,
                                updatedAt = now,
                            ),
                        )
                        host.recordConversationShadow(
                            ConversationEventDraft(
                                sessionId = sessionId,
                                turnId = state.turnId,
                                type = ConversationEventType.ASSISTANT_STARTED,
                                streamId = state.streamId,
                                generationSerial = state.generationSerial,
                                payloadJson = "{\"assistantMessageId\":\"${params.currentAssistantId}\"," +
                                    "\"userMessageId\":\"$checkpointUserMessageId\"",
                            ),
                        )
                    }
                    // 审查修复 (2.0 A-02): 同步工具媒体写入目标 — host.generationState.toolAssistantId 原本只在
                    // runToolLoop 起点赋值一次,第 2 轮起的 exec* 媒体全部落回首轮占位 A0,
                    // 而正文/工具卡片在 A1/A2;这里每轮入口同步,使本轮工具执行(awaitAll
                    // 于下一轮 streamRound 之前完成)的媒体写入本轮占位消息。
                    host.generationState.toolAssistantId = params.currentAssistantId
                    // B5-03: 多轮 thinking 签名/加密内容累积,最终写入 assistant 消息
                    var thinkingSignature: String? = null
                    var thinkingEncryptedContent: String? = null
                    // B3-03: 断线续传去重 — 跳过与已显示内容重复的前缀 delta,避免用户看到重复文本
                    var duplicateRemaining: String? = if (params.preservePartialContent) params.builder.toString() else null
                    var firstContentDeltaSeen = false
                    // 用量统计打点：本轮请求起始时间与首字到达时间。
                    // firstTokenMs 是用户感知“快慢”最直接的指标，比总耗时更有意义。
                    val roundStartedAt = System.currentTimeMillis()
                    var firstTokenAt = 0L
                    // v2.0: 续传重写检测 — 本轮尝试累积的完整文本(含被去重跳过的前缀) + 原文长度。
                    // 当 provider 在续传/重试时从头重写、且与原内容大面积重叠时,
                    // 用新一轮全文替换旧内容,而不是把新内容追加到旧文后面(那也是“重复回复”的主要来源)。
                    var resumeAttemptText: StringBuilder? = if (params.preservePartialContent) StringBuilder() else null
                    val resumeDuplicateTotal = duplicateRemaining?.length ?: 0
                    // v2.0: 续传前的原文快照(Done 阶段“新文包含原文开头”兑底判定用)
                    val resumeOriginalText = duplicateRemaining?.takeIf { it.isNotEmpty() }
                    // v1.0.17: preservePartialContent=true 时跳过 clear,保留 StreamInterrupted 已收的部分内容
                    if (!params.preservePartialContent) {
                        params.builder.clear()
                        params.reasoningBuilder.clear()
                    } else {
                        Logger.i("ChatVM", "streamRound retry with preservePartialContent, keep ${params.builder.length} chars")
                    }

                    // B5-01: 每轮开始写入生成检查点,确保流式产出有持久化兜底
                    host.persistCheckpointAndReleaseOutbox(
                        state = state,
                        sessionId = sessionId,
                        userMessageId = checkpointUserMessageId,
                        assistantMessageId = params.currentAssistantId.toString(),
                        content = unmaskPii(params.builder.toString()),
                        createdAt = checkpointCreatedAt,
                        // 删除 outbox 只发生在 helper 确认 checkpoint 成功之后。
                    )

                    // C-12: 本轮模型选择 — 仅"工具轮"(上一轮结果含 toolCalls → round>1)用 toolModel,
                    // 首轮(可能直接出最终回复、需视觉读图)与后续最终回复一律使用主模型,
                    // 避免工具启用并配置 toolModel 后所有轮次被降级成纯文本路由。
                    // 未配置 toolModel(state.toolModel==null)时此分支恒走主模型,默认行为完全不变;
                    // 工具轮若历史含图而 toolModel 无视觉,也回退主模型避免给不支持视觉的模型带图 400。
                    // 审查修复 (2.0 A-01): forceMainModel 置位(主模型补轮递归)时短路 isToolRound,
                    // 防止二次补轮递归;工具轮最终答复检测在本轮流结束处进行。
                    val isToolRound = !params.forceMainModel && params.round > 1
                    val usesToolModel =
                        isToolRound && toolModel != null &&
                            params.history.let { host.canUseToolModelForRound(it, toolModel) }
                    val roundModel = if (usesToolModel) toolModel else effectiveModel
                    val roundProviderConfig = if (usesToolModel) toolProviderConfig else effectiveProviderConfig
                    val latestUserText =
                        params.history
                            .lastOrNull { it.role == MessageRole.USER }
                            ?.content
                            .orEmpty()
                    // 工具请求的第一轮只需完成意图判断;工具结果回填后的续接轮只需读取结果并收尾。
                    // 关闭这两类请求的重复深度思考,把用户主动开启的深度思考保留给普通复杂问答。
                    val roundReasoningLevel =
                        when {
                            params.forceMainModel -> reasoningLevel
                            params.round > 1 ->
                                ToolRoundPresentationPolicy.reasoningLevelForRound(
                                    configured = reasoningLevel,
                                    round = params.round,
                                )
                            // v2.0: 只有用户明确要求动作(工具意图)时才压缩本轮思考/输出预算;
                            // 普通短句(如“你好”)不再被误降级,用户开启的深度思考保持生效。
                            tools.isNotEmpty() && ToolExposurePolicy.isDirectToolRequest(latestUserText, tools) ->
                                ToolRoundPresentationPolicy.reasoningLevelForDirectTool(
                                    configured = reasoningLevel,
                                    supportsReasoning = roundModel?.supportsReasoning() == true,
                                )
                            else -> reasoningLevel
                        }
                    val configuredMaxTokens = assistant?.maxTokens?.takeIf { it > 0 }
                    val roundMaxTokens =
                        when {
                            params.forceMainModel -> configuredMaxTokens
                            params.round > 1 -> {
                                // v2.x: 续接轮预算修复 — 原 1024 上限在两类场景必被截断:
                                //   ① 工具结果回填后模型需输出长内容(写文件/长回复);
                                //   ② 推理模型单是思考就消耗 2-4K token, 1024 下正文几乎无空间。
                                // 二轮上调至 16384: 长工具结果回填后的收尾输出(如读完文件写分析)需要充足空间。
                                val base = (configuredMaxTokens ?: 16_384).coerceAtMost(16_384)
                                io.zer0.memory.budget.LlmBudget.withReasoningHeadroom(base, roundModel)
                            }
                            tools.isNotEmpty() && ToolExposurePolicy.isDirectToolRequest(latestUserText, tools) ->
                                if (roundModel?.supportsReasoning() == true) {
                                    // v2.x: 工具轮要生成完整工具参数(可能很长, 如写文件), 原 1536 会切参数;
                                    // 二轮上调 16384 — 推理模型思考+长参数, 空间要充足
                                    configuredMaxTokens?.coerceAtMost(16_384) ?: 16_384
                                } else {
                                    // v2.x: 原 512 同样会切长参数, 上调 8192
                                    configuredMaxTokens?.coerceAtMost(8_192) ?: 8_192
                                }
                            else ->
                                configuredMaxTokens?.let {
                                    io.zer0.memory.budget.LlmBudget.withReasoningHeadroom(it, roundModel)
                                }
                        }
                    val disableTools = ToolExposurePolicy.shouldDisableTools(latestUserText)
                    val toolChoice =
                        when {
                            params.forceFinalResponse || disableTools -> "none"
                            params.round == 1 &&
                                !params.forceMainModel &&
                                roundReasoningLevel == ReasoningLevel.OFF &&
                                ToolExposurePolicy.shouldRequireTool(latestUserText, tools) -> "required"
                            else -> null
                        }
                    // OpenAI Responses 的 web_search_preview 可与 function tools 共存;
                    // Gemini 的 google_search 不能与 functionDeclarations 混用,AUTO 模式下仅在有搜索意图时切换。
                    val isOpenAiResponsesRound =
                        roundProviderConfig?.type == ProviderType.OPENAI_RESPONSES ||
                            (roundProviderConfig?.resolvedSpecific() as? ProviderSpecificConfig.OpenAI)
                                ?.useResponseApi == true
                    val nativeSearchForRound =
                        params.nativeWebSearch &&
                            params.round == 1 &&
                            !params.forceFinalResponse &&
                            (
                                roundProviderConfig?.type != ProviderType.GEMINI ||
                                    searchConfig.mode == io.zer0.muse.web.WebSearchMode.NATIVE ||
                                    ToolExposurePolicy.shouldPreferNativeWebSearch(latestUserText)
                                )
                    val streamToUi =
                        host.stateStore.state.value.chatPreferences.streamResponse &&
                            (assistant?.streamOutput ?: true)
                    val defaultRoundMode =
                        if (roundReasoningLevel == ReasoningLevel.OFF) {
                            ChatRequestMode.UTILITY
                        } else {
                            ChatRequestMode.CHAT
                        }

                    suspend fun requestRoundFlow(
                        requestedToolChoice: String?,
                        requestedReasoningLevel: ReasoningLevel,
                        requestedMode: ChatRequestMode,
                    ): Flow<ChatStreamEvent> {
                        // v2.0 简单请求关键词收窄 → v2.x 阶段1 升级为默认分层:
                        //   CORE/STANDARD 恒发;OPTIONAL/GLOBAL 按族命中 + 会话粘性(用过的工具)
                        //   + 会话授权("本会话允许") + find_tools 动态装载放行;GLOBAL 未命中/未授权不发。
                        val stickyToolNames = host.collectStickyToolNames(params.history)
                        val authorizedToolNames = host.sessionPermissionStore.allowedToolsThisSession(state.sessionId)
                        val loadedToolNames = SessionToolLoadRegistry.loadedFor(state.sessionId)
                        // 技能在 ToolCategories 里无分类,与 OPTIONAL 同口径收窄(见 filterToolsForRequest);
                        // 未收窄前每个已启用技能每轮都发,是工具 schema 占位的最大来源。
                        val skillToolNames = state.skillMap.keys
                        val voiceFreq = runCatching {
                            val agentId = assistant?.id ?: "default"
                            io.zer0.muse.data.assistant.VoiceReplyPolicyStore.of(host.appContext).frequencyFor(agentId)
                        }.getOrDefault(io.zer0.muse.data.assistant.VoiceReplyFrequency.RARELY)
                        val voiceAlwaysTools = if (
                            voiceFreq == io.zer0.muse.data.assistant.VoiceReplyFrequency.OFTEN ||
                            voiceFreq == io.zer0.muse.data.assistant.VoiceReplyFrequency.ALWAYS
                        ) {
                            setOf("send_voice", "list_cloned_voices")
                        } else {
                            emptySet()
                        }
                        val requestTools =
                            ToolExposurePolicy
                                .filterToolsForRequest(
                                    latestUserText,
                                    tools,
                                    stickyToolNames,
                                    authorizedToolNames,
                                    loadedToolNames,
                                    skillToolNames,
                                    voiceAlwaysTools,
                                )
                                .takeUnless {
                                    disableTools ||
                                        (nativeSearchForRound && !isOpenAiResponsesRound) ||
                                        params.forceFinalResponse
                                }
                                ?: emptyList()
                        val resumeText =
                            params.builder.toString()
                                .takeIf { params.preservePartialContent && it.isNotBlank() }

                        @Suppress("TooGenericExceptionCaught")
                        suspend fun completeTextEvents(): List<ChatStreamEvent> = try {
                            val completion =
                                host.chatService.completeText(
                                    messages =
                                    if (resumeText != null) {
                                        params.history + UIMessage(role = MessageRole.ASSISTANT, content = resumeText)
                                    } else {
                                        params.history
                                    },
                                    model = roundModel,
                                    providerConfig = roundProviderConfig,
                                    tools = requestTools,
                                    toolChoice = requestedToolChoice,
                                    nativeWebSearch = nativeSearchForRound,
                                    temperature = effectiveTemperature,
                                    topP = topP,
                                    maxTokens = roundMaxTokens,
                                    reasoningLevel = requestedReasoningLevel,
                                    mode = requestedMode,
                                    sessionId = sessionId,
                                )
                            completionToStreamEvents(completion)
                        } catch (ce: kotlinx.coroutines.CancellationException) {
                            throw ce
                        } catch (error: Exception) {
                            listOf(
                                ChatStreamEvent.Error(
                                    message = error.message ?: "non_stream_request_failed",
                                    throwable = error,
                                ),
                            )
                        }
                        val currentTimeIncluded =
                            params.history.any { message ->
                                message.role == MessageRole.SYSTEM &&
                                    message.content.contains(InternalPromptMarkers.TIME_SECTION_PREFIX)
                            }
                        Logger.d(
                            "ChatVM",
                            "provider round request | round=${params.round}" +
                                " | systemMessages=${params.history.count { it.role == MessageRole.SYSTEM }}" +
                                " | currentTime=$currentTimeIncluded" +
                                " | tools=${requestTools.size} | toolChoice=${requestedToolChoice ?: "auto"}",
                        )
                        return if (streamToUi) {
                            host.chatService.streamChat(
                                messages = params.history,
                                model = roundModel,
                                providerConfig = roundProviderConfig,
                                // “不要调用工具”由请求层硬关闭；不依赖模型遵守提示词。
                                tools = requestTools,
                                toolChoice = requestedToolChoice,
                                nativeWebSearch = nativeSearchForRound,
                                temperature = effectiveTemperature,
                                topP = topP,
                                maxTokens = roundMaxTokens,
                                reasoningLevel = requestedReasoningLevel,
                                mode = requestedMode,
                                resumeFromText = resumeText,
                                sessionId = sessionId,
                            )
                        } else {
                            // 关闭流式输出时仍走同一请求参数，但通过 completeText 真正执行一次性请求。
                            // 中断续传场景补回已显示的 assistant 文本，保持与 streamChat 一致的上下文。
                            flow {
                                completeTextEvents().forEach { emit(it) }
                            }
                        }
                    }
                    val imageAccumulator = mutableListOf<String>()
                    val citationUrls = linkedSetOf<String>()
                    val toolCallAccumulator = mutableMapOf<Int, Triple<String?, String?, StringBuilder>>()
                    var streamError: String? = null
                    // 与 streamError 同源保留原始异常：错误分类必须能拿到它。
                    // 只传 message 会让分类退回字符串推断，而限流响应体里的 "quota"
                    // 会把 429 误判成余额/密钥问题。
                    var streamErrorThrowable: Throwable? = null
                    var doneFinishReason: String? = null
                    // v1.0.15: StreamInterrupted 标志 — 已收部分内容后网络中断,
                    //   等待 NetworkMonitor 网络恢复事件后重试(非固定 delay),避免盲重试立即失败
                    var streamInterrupted = false
                    // v1.0.17: StreamInterrupted 的原始 throwable,用于判断是否网络错误(IOException)
                    var streamInterruptedThrowable: Throwable? = null
                    val pendingFlushMutex = Mutex()

                    suspend fun flushPendingToUi(force: Boolean = false) {
                        if (!streamToUi) return
                        pendingFlushMutex.withLock {
                            if (pendingBuilder.isEmpty()) return@withLock
                            val now = System.currentTimeMillis()
                            if (!force && now - lastUiUpdateAt < host.streamFlushIntervalMs(params.builder.length)) return@withLock
                            val sliceLength =
                                if (force) {
                                    pendingBuilder.length
                                } else {
                                    minOf(computeAdaptiveSlice(params.builder.length), pendingBuilder.length)
                                }
                            params.builder.append(pendingBuilder.substring(0, sliceLength))
                            pendingBuilder.delete(0, sliceLength)
                            host.updateAssistantWithVisualTransform(
                                params.currentAssistantId,
                                unmaskPii(params.builder.toString()),
                                isStreaming = true,
                            )
                            state.uiFlushCount++
                            lastUiUpdateChars = params.builder.length
                            lastUiUpdateAt = now
                        }
                    }

                    var midStreamPersistJob: Job? = null
                    var midStreamTokenJob: Job? = null

                    // P2-2: reasoning-only 流(无 ContentDelta)也必须周期性落盘。
                    // 统一增量入口 — ContentDelta 与 ReasoningDelta 都经此节流持久化,
                    // 避免"只有思考内容"的流被强杀后仅剩空 checkpoint。
                    suspend fun throttledPersist(backgroundScope: CoroutineScope? = null) {
                        val now = System.currentTimeMillis()
                        if (params.builder.length - lastPersistChars < PERSIST_CHAR_THRESHOLD &&
                            now - lastPersistAt < PERSIST_TIME_THRESHOLD_MS
                        ) {
                            return
                        }
                        if (backgroundScope != null && midStreamPersistJob?.isActive == true) {
                            return
                        }
                        lastPersistChars = params.builder.length
                        lastPersistAt = now
                        val unmaskedContent = unmaskPii(params.builder.toString())
                        val unmaskedReasoning = unmaskPii(params.reasoningBuilder.toString()).ifBlank { null }
                        val persistMsg =
                            host.stateStore.messages.value
                                .firstOrNull { it.id == params.currentAssistantId }
                                ?.copy(
                                    content = unmaskedContent,
                                    reasoning = unmaskedReasoning,
                                    thinkingSignature = thinkingSignature,
                                    thinkingEncryptedContent = thinkingEncryptedContent,
                                )
                                ?: UIMessage(
                                    id = params.currentAssistantId,
                                    role = MessageRole.ASSISTANT,
                                    content = unmaskedContent,
                                    reasoning = unmaskedReasoning,
                                    thinkingSignature = thinkingSignature,
                                    thinkingEncryptedContent = thinkingEncryptedContent,
                                )
                        suspend fun executePersist() {
                            host.chatGenerationManager.touch(sessionId)
                            // B-1: 会话已删除则跳过周期性落盘与检查点,防止删后"复活"。
                            if (!host.generationController.isSessionWritesSuppressed(sessionId)) {
                                host.persistCurrentAssistant(sessionId, params.currentAssistantId, persistMsg)
                                host.persistCheckpointAndReleaseOutbox(
                                    state = state,
                                    sessionId = sessionId,
                                    userMessageId = checkpointUserMessageId,
                                    assistantMessageId = params.currentAssistantId.toString(),
                                    content = unmaskedContent,
                                    createdAt = checkpointCreatedAt,
                                )
                            }
                        }
                        if (backgroundScope != null) {
                            midStreamPersistJob = backgroundScope.launch(Dispatchers.IO) { executePersist() }
                        } else {
                            midStreamPersistJob?.join()
                            executePersist()
                        }
                    }

                    var compatibilityRetryUsed = false
                    var retryWithoutToolChoice = false
                    coroutineScope {
                        // 旧逻辑只有收到下一个 token 时才检查 50ms 节流;
                        // 如果上游短暂停顿,尾部 pendingBuilder 会一直留到 Done 才一次性刷出。
                        // 独立刷新协程让 UI 按时间稳定更新,不改变网络流和工具执行顺序。
                        val pendingFlushJob =
                            launch {
                                while (isActive) {
                                    delay(host.streamFlushIntervalMs(params.builder.length))
                                    flushPendingToUi()
                                }
                            }
                        try {
                            do {
                                retryWithoutToolChoice = false
                                val requestToolChoice = if (compatibilityRetryUsed) null else toolChoice
                                val requestReasoningLevel =
                                    if (compatibilityRetryUsed) {
                                        ReasoningLevel.OFF
                                    } else {
                                        roundReasoningLevel
                                    }
                                val requestMode =
                                    if (compatibilityRetryUsed) {
                                        ChatRequestMode.UTILITY
                                    } else {
                                        defaultRoundMode
                                    }
                                val flow =
                                    requestRoundFlow(
                                        requestedToolChoice = requestToolChoice,
                                        requestedReasoningLevel = requestReasoningLevel,
                                        requestedMode = requestMode,
                                    )
                                flow.takeWhile { event ->
                                    val hasMeaningfulOutput =
                                        params.builder.isNotEmpty() ||
                                            params.reasoningBuilder.isNotEmpty() ||
                                            pendingBuilder.isNotEmpty() ||
                                            imageAccumulator.isNotEmpty() ||
                                            toolCallAccumulator.isNotEmpty()
                                    val shouldRetry =
                                        event is ChatStreamEvent.Error &&
                                            shouldRetryToolChoiceCompatibility(
                                                message = event.message,
                                                toolChoice = requestToolChoice,
                                                retryUsed = compatibilityRetryUsed,
                                                hasMeaningfulOutput = hasMeaningfulOutput,
                                            )
                                    if (shouldRetry) {
                                        compatibilityRetryUsed = true
                                        retryWithoutToolChoice = true
                                        Logger.w(
                                            "ChatVM",
                                            "thinking mode 不支持 tool_choice=required,关闭本轮思考后重试一次",
                                        )
                                    }
                                    !shouldRetry
                                }.collect { event ->
                                    when (event) {
                                        is ChatStreamEvent.ContentDelta -> {
                                            // 首字打点（只记第一次）：流式下用户看到的第一个字到达时间。
                                            if (firstTokenAt == 0L && event.delta.isNotEmpty()) {
                                                firstTokenAt = System.currentTimeMillis()
                                            }
                                            // C-11: 续传去重采用保守裁剪。只有完整重放的 delta 才丢弃；
                                            // 一个 delta 若在旧前缀中途分叉，公共前缀可能只是新内容的巧合开头，
                                            // 必须保留整段，避免用户真正的首字被吞掉。
                                            var effectiveDelta = event.delta
                                            if (experiments.debugMode && !firstContentDeltaSeen && event.delta.isNotEmpty()) {
                                                firstContentDeltaSeen = true
                                                Logger.d(
                                                    "ChatVM-Debug",
                                                    "first content delta | sessionId=$sessionId | round=$round | " +
                                                        "preservePartial=${params.preservePartialContent} | " +
                                                        "deltaChars=${event.delta.length} | " +
                                                        "firstCodeUnit=${event.delta[0].code} | " +
                                                        "builderBefore=${params.builder.length} | " +
                                                        "duplicateRemaining=${duplicateRemaining?.length ?: 0}",
                                                )
                                            }
                                            // v2.0: 续传尝试的全文累积(包含被判为重复而跳过的前缀);
                                            // delta 阶段命中“从头重写”或 Done 阶段命中“新文包含原文开头”时用它替换旧内容。
                                            resumeAttemptText?.append(event.delta)
                                            val duplicate = duplicateRemaining
                                            if (duplicate != null) {
                                                val drop = host.resumeOverlapToDrop(duplicate, event.delta)
                                                if (drop == 0) {
                                                    val consumedChars = resumeDuplicateTotal - duplicate.length
                                                    val restartedWithOverlap =
                                                        host.shouldReplaceOnResumeRewrite(
                                                            duplicateTotal = resumeDuplicateTotal,
                                                            consumedChars = consumedChars,
                                                        )
                                                    if (restartedWithOverlap) {
                                                        val rewritten = resumeAttemptText?.toString().orEmpty()
                                                        if (rewritten.isNotEmpty()) {
                                                            params.builder.setLength(0)
                                                            params.builder.append(rewritten)
                                                            lastUiUpdateChars = params.builder.length
                                                            lastNotifChars = params.builder.length
                                                            lastPersistChars = params.builder.length
                                                            Logger.i(
                                                                "ChatVM",
                                                                "resume rewrite detected, replace content | " +
                                                                    "consumed=$consumedChars/$resumeDuplicateTotal | " +
                                                                    "new=${rewritten.length} chars",
                                                            )
                                                        }
                                                        effectiveDelta = ""
                                                    }
                                                    // 无法证明整段 delta 是重放内容，本轮起停止去重。
                                                    duplicateRemaining = null
                                                } else {
                                                    val remaining = duplicate.substring(drop).takeIf { it.isNotEmpty() }
                                                    duplicateRemaining = remaining
                                                    if (drop < event.delta.length) {
                                                        // 整个旧前缀在本 delta 开头被重放，后半段才是新内容。
                                                        effectiveDelta = event.delta.substring(drop)
                                                    } else {
                                                        // 整个 delta 都落在已显示内容内 → 本次忽略,等待后续 delta
                                                        return@collect
                                                    }
                                                }
                                            }
                                            // v1.0.3: 首 token 立即刷新 UI,消除"loading → 大量文字"的视觉断层
                                            val isFirstToken = firstTokenTime == 0L
                                            val nowForThinkingFreeze = System.currentTimeMillis()
                                            val frozeThinking = state.reasoningStartedAtMs != null && state.reasoningDurationMs == null
                                            if (frozeThinking) {
                                                state.reasoningDurationMs =
                                                    (nowForThinkingFreeze - (state.reasoningStartedAtMs ?: nowForThinkingFreeze))
                                                        .coerceAtLeast(0L)
                                            }
                                            if (isFirstToken) {
                                                firstTokenTime = nowForThinkingFreeze
                                                // P3-9: 首字耗时埋点 — 从本轮生成启动到首个正文 token 的间隔
                                                Perf.log("chat-first-token", firstTokenTime - streamStartedAt)
                                                // 立即清除"等待首 token"状态,ThinkingBubble 消失,StreamingCursor 接管
                                                // F-10: 首 token 到达 → STREAMING
                                                host.stateStore.state.update {
                                                    it.copy(
                                                        isWaitingFirstToken = false,
                                                        streamState = it.streamState.copy(
                                                            phase = ChatStreamPhase.STREAMING,
                                                            isThinkingActive = false,
                                                            reasoningDurationMs = state.reasoningDurationMs
                                                                ?: it.streamState.reasoningDurationMs,
                                                        ),
                                                    )
                                                }
                                            } else if (frozeThinking || host.stateStore.state.value.streamState.isThinkingActive) {
                                                host.stateStore.state.update {
                                                    it.copy(
                                                        streamState = it.streamState.copy(
                                                            phase = ChatStreamPhase.STREAMING,
                                                            isThinkingActive = false,
                                                            reasoningDurationMs = state.reasoningDurationMs
                                                                ?: it.streamState.reasoningDurationMs,
                                                        ),
                                                    )
                                                }
                                            }
                                            val now = System.currentTimeMillis()
                                            if (streamToUi) {
                                                // v1.0.4: 自适应切片路径 — delta 先累积到 pendingBuilder,
                                                // 50ms 节流触发时按 computeAdaptiveSlice() 取前 N 字符输出,实现平滑流入。
                                                // chunkIntervals 的读写必须与 computeAdaptiveSlice 同锁：
                                                // pendingFlushJob 协程在 mutex 内遍历它算平均间隔，
                                                // 若这里在锁外 addLast/removeFirst，会触发 ConcurrentModificationException。
                                                pendingFlushMutex.withLock {
                                                    if (lastChunkAt != 0L) {
                                                        chunkIntervals.addLast(now - lastChunkAt)
                                                        if (chunkIntervals.size > STREAM_SLIDE_WINDOW) chunkIntervals.removeFirst()
                                                    }
                                                    lastChunkAt = now
                                                    pendingBuilder.append(effectiveDelta)
                                                }
                                                if (isFirstToken) {
                                                    // 首 token 立即输出,后续由独立刷新协程按 50ms 节奏更新。
                                                    flushPendingToUi(force = true)
                                                } else {
                                                    flushPendingToUi()
                                                }
                                            } else {
                                                // 非流式 UI:直接累积到 builder(保持原行为,通知/持久化仍按 builder.length 节流)
                                                params.builder.append(effectiveDelta)
                                            }
                                            if (params.builder.length - lastNotifChars >= 100 || now - lastNotifAt >= 500) {
                                                lastNotifChars = params.builder.length
                                                lastNotifAt = now
                                                runCatching {
                                                    // v2.5.0 fix: 同步字数到 manager,前台服务通知才能显示真实进度
                                                    host.chatGenerationManager.updateChars(sessionId, params.builder.length)
                                                    host.notificationManager.updateLiveProgress(
                                                        sessionTitle,
                                                        params.builder.length,
                                                        true,
                                                        MuseNotificationTarget.Session(sessionId),
                                                    )
                                                }.onFailure { Logger.w("ChatVM", "更新进度通知失败: ${it.message}") }
                                            }
                                            if (experiments.debugMode && params.builder.length - lastLoggedCharCount >= 100) {
                                                lastLoggedCharCount = params.builder.length
                                                val elapsedMs = System.currentTimeMillis() - streamStartedAt
                                                Logger.d(
                                                    "ChatVM-Debug",
                                                    "streaming | sessionId=$sessionId | round=$round | " +
                                                        "chars=${params.builder.length} | elapsed=${elapsedMs}ms",
                                                )
                                            }
                                            if (params.builder.length - lastTokenUpdateChars >= 400 || now - lastTokenUpdateAt >= 1500) {
                                                lastTokenUpdateChars = params.builder.length
                                                lastTokenUpdateAt = now
                                                if (midStreamTokenJob?.isActive != true) {
                                                    midStreamTokenJob = this@coroutineScope.launch(Dispatchers.Default) {
                                                        host.updateContextTokenCount()
                                                    }
                                                }
                                            }
                                            // P2-2: reasoning-only 也走统一节流落盘(见 throttledPersist)
                                            throttledPersist(backgroundScope = this@coroutineScope)
                                        }
                                        is ChatStreamEvent.ReasoningDelta -> {
                                            // v1.0.3: 首 token 立即刷新 UI(ReasoningDelta 也算首 token)
                                            val isFirstToken = firstTokenTime == 0L
                                            val nowReasoning = System.currentTimeMillis()
                                            if (state.reasoningStartedAtMs == null) {
                                                state.reasoningStartedAtMs = nowReasoning
                                            }
                                            if (isFirstToken) {
                                                firstTokenTime = nowReasoning
                                                // P3-9: 首字耗时埋点(reasoning 首 token 同样计入)
                                                Perf.log("chat-first-token", firstTokenTime - streamStartedAt)
                                            }
                                            if (isFirstToken || !host.stateStore.state.value.streamState.isThinkingActive) {
                                                host.stateStore.state.update {
                                                    it.copy(
                                                        isWaitingFirstToken = false,
                                                        streamState = it.streamState.copy(
                                                            isThinkingActive = true,
                                                            reasoningStartedAtMs = state.reasoningStartedAtMs,
                                                        ),
                                                    )
                                                }
                                            }
                                            if (exposeRoundThinking) params.reasoningBuilder.append(event.delta)
                                            if (!event.signature.isNullOrBlank()) thinkingSignature = event.signature
                                            if (!event.encryptedContent.isNullOrBlank()) thinkingEncryptedContent = event.encryptedContent
                                            val now = System.currentTimeMillis()
                                            val timeSinceUi = now - lastUiUpdateAt
                                            // v1.0.3: 首 token 立即刷新;后续按 12 字符或 50ms 节流
                                            // reasoning-only 流(content 为 0)必须按 reasoning 长度节流,
                                            // 否则首 token 后 UI 永远不更新,用户只看到第一个字符。
                                            val reasoningCharsSinceUi = params.reasoningBuilder.length - lastReasoningUiUpdateChars
                                            // v2.7: 空转保护 — content 与 reasoning 都没增长时不重建消息。
                                            // 原先 reasoning-only 分支会带着未变的正文走一遍
                                            // toString + 脱敏 + 整表替换，属于纯浪费。
                                            val contentGrew = params.builder.length != lastUiUpdateChars
                                            val reasoningGrew = reasoningCharsSinceUi > 0
                                            val reasoningInterval = host.streamFlushIntervalMs(params.reasoningBuilder.length)
                                            if (streamToUi && (contentGrew || reasoningGrew) && (
                                                    isFirstToken ||
                                                        (timeSinceUi >= reasoningInterval && reasoningGrew)
                                                    )
                                            ) {
                                                val flushStartedAt = System.nanoTime()

                                                host.updateAssistant(
                                                    params.currentAssistantId,
                                                    unmaskPii(params.builder.toString()),
                                                    unmaskPii(params.reasoningBuilder.toString()),
                                                    isStreaming = true,
                                                )

                                                state.uiFlushCount++

                                                // v2.7 采样埋点：每 8 次刷新记一条，真机确认热路径成本是否随长度线性上升。

                                                if (state.uiFlushCount % 8 == 0) {
                                                    val costMs = (System.nanoTime() - flushStartedAt) / 1_000_000

                                                    Logger.d(
                                                        "StreamPerf",
                                                        "flush=${costMs}ms " +

                                                            "content=${params.builder.length} " +

                                                            "reasoning=${params.reasoningBuilder.length}",
                                                    )
                                                }
                                                lastUiUpdateChars = params.builder.length
                                                lastUiUpdateAt = now
                                                lastReasoningUiUpdateChars = params.reasoningBuilder.length
                                            }
                                            // P2-2: reasoning-only 流(无 ContentDelta)也按节流周期落盘
                                            throttledPersist(backgroundScope = this@coroutineScope)
                                        }
                                        is ChatStreamEvent.ImageDelta -> {
                                            imageAccumulator.add(event.imageBase64)
                                            val now = System.currentTimeMillis()
                                            if (now - lastUiUpdateAt >= STREAM_UI_TIME_THRESHOLD_MS) {
                                                host.updateAssistant(
                                                    params.currentAssistantId,
                                                    unmaskPii(params.builder.toString()),
                                                    unmaskPii(params.reasoningBuilder.toString()),
                                                    imageAccumulator.toList(),
                                                )
                                                state.uiFlushCount++
                                                lastUiUpdateAt = now
                                            }
                                        }
                                        is ChatStreamEvent.ToolCallDelta -> {
                                            if (state.reasoningStartedAtMs != null && state.reasoningDurationMs == null) {
                                                state.reasoningDurationMs =
                                                    (System.currentTimeMillis() - (state.reasoningStartedAtMs ?: 0L))
                                                        .coerceAtLeast(0L)
                                            }
                                            // F-10: 工具调用阶段开始
                                            val curStream = host.stateStore.state.value.streamState
                                            val nextReasoningDuration = state.reasoningDurationMs ?: curStream.reasoningDurationMs
                                            if (curStream.phase != ChatStreamPhase.TOOLING ||
                                                curStream.isThinkingActive ||
                                                curStream.reasoningDurationMs != nextReasoningDuration
                                            ) {
                                                host.stateStore.state.update {
                                                    it.copy(
                                                        streamState = it.streamState.copy(
                                                            phase = ChatStreamPhase.TOOLING,
                                                            isThinkingActive = false,
                                                            reasoningDurationMs = state.reasoningDurationMs
                                                                ?: it.streamState.reasoningDurationMs,
                                                        ),
                                                    )
                                                }
                                            }
                                            val acc =
                                                toolCallAccumulator.getOrPut(event.index) {
                                                    Triple(null, null, StringBuilder())
                                                }
                                            val newId = event.id ?: acc.first
                                            // v2.5.0 fix: 空白 name 不能覆盖已累积的工具名(与上游修复双保险)
                                            val newName = event.name?.takeIf { it.isNotBlank() } ?: acc.second
                                            // v1.0.81: isSnapshot=true 时参数是完整快照(源头已合并多 JSON 分片),替换而非追加
                                            if (event.isSnapshot) {
                                                acc.third.setLength(0)
                                                acc.third.append(event.argumentsDelta ?: "")
                                            } else {
                                                event.argumentsDelta?.let { acc.third.append(it) }
                                            }
                                            toolCallAccumulator[event.index] = Triple(newId, newName, acc.third)
                                            if (experiments.debugMode && event.name != null) {
                                                Logger.d(
                                                    "ChatVM-Debug",
                                                    "toolCallDelta | sessionId=$sessionId | round=$round | " +
                                                        "index=${event.index} | tool=${event.name}",
                                                )
                                            }
                                        }
                                        // A5: provider 实测 token 用量 — 每轮可能多次(Anthropic 输入/输出分开发),
                                        // 直接覆盖 state.usageTokens,保证留存最后一次(总量);provider 未返回则保持 null
                                        is ChatStreamEvent.UsageDelta -> {
                                            state.usageTokens = event.usage
                                        }
                                        is ChatStreamEvent.CitationDelta -> {
                                            citationUrls.addAll(event.urls)
                                        }
                                        is ChatStreamEvent.Done -> {
                                            // v1.0.30: 某些模型（如 GLM-4-9B）全流程只发空名 tool_call，
                                            // 无 ContentDelta/ReasoningDelta，isWaitingFirstToken 全程未清。
                                            // 在 Done 事件强制清除"等待首 token"状态。
                                            if (host.stateStore.state.value.isWaitingFirstToken) {
                                                host.stateStore.state.update { it.copy(isWaitingFirstToken = false) }
                                            }
                                            // The flush coroutine may still own pendingBuilder until collect returns.
                                            // Defer all content mutations until it is cancelled/joined and drained below.
                                            doneFinishReason = event.finishReason
                                            // 用量落账：本轮已拿到 provider 实测 token，记录一行流水。
                                            // 旁路能力，异步写、失败不影响对话。
                                            val usage = state.usageTokens
                                            if (usage != null) {
                                                val finishedAt = System.currentTimeMillis()
                                                val recordModelId = runCatching {
                                                    host.stateStore.state.value.selectedModelId.orEmpty()
                                                }.getOrDefault("")
                                                val recorder = usageRecorder
                                                if (recorder != null) {
                                                    host.coroutineScope.launch(Dispatchers.IO) {
                                                        recorder.record(
                                                            source = io.zer0.muse.data.stats.UsageSource.CHAT,
                                                            modelId = recordModelId,
                                                            promptTokens = usage.promptTokens,
                                                            completionTokens = usage.completionTokens,
                                                            reasoningTokens = usage.reasoningTokens,
                                                            cachedTokens = usage.cachedTokens,
                                                            cacheWriteTokens = usage.cacheWriteTokens,
                                                            firstTokenMs = if (firstTokenAt > 0L) {
                                                                (firstTokenAt - roundStartedAt).coerceAtLeast(0)
                                                            } else {
                                                                0L
                                                            },
                                                            durationMs = (finishedAt - roundStartedAt).coerceAtLeast(0),
                                                        )
                                                    }
                                                }
                                            }
                                        }
                                        is ChatStreamEvent.Error -> {
                                            streamError = event.message
                                            streamErrorThrowable = event.throwable
                                            Logger.e("ChatVM", "stream error", event.throwable)
                                            if (experiments.debugMode) {
                                                Logger.d(
                                                    "ChatVM-Debug",
                                                    "stream Error | sessionId=$sessionId | round=$round | msg=${event.message}",
                                                )
                                            }
                                        }
                                        is ChatStreamEvent.FallbackNotice -> {
                                            MuseToast.show(event.message)
                                        }
                                        is ChatStreamEvent.StreamInterrupted -> {
                                            // v1.0.15: 已收部分内容后连接中断,保留内容并等待网络恢复后重试(非固定 delay)
                                            streamError = event.message
                                            streamErrorThrowable = event.throwable
                                            streamInterrupted = true
                                            streamInterruptedThrowable = event.throwable
                                            Logger.w("ChatVM", "stream interrupted (partial content kept)", event.throwable)
                                            if (experiments.debugMode) {
                                                Logger.d(
                                                    "ChatVM-Debug",
                                                    "stream Interrupted | sessionId=$sessionId | round=$round | msg=${event.message}",
                                                )
                                            }
                                        }
                                    }
                                }
                                if (retryWithoutToolChoice) {
                                    Logger.i("ChatVM", "tool_choice 兼容重试已切换为 utility 模式")
                                }
                            } while (retryWithoutToolChoice)
                        } finally {
                            pendingFlushJob.cancelAndJoin()
                            midStreamTokenJob?.cancel()
                            midStreamPersistJob?.join()
                        }
                    }

                    // v1.0.4: 流结束 flush pendingBuilder 剩余内容(覆盖 Done/Error/StreamInterrupted)。
                    // 自适应切片下 params.builder 可能滞后于 pendingBuilder,这里把未输出部分一次性写入,
                    // 确保最终 updateAssistant / persist 拿到完整内容。
                    if (pendingBuilder.isNotEmpty()) {
                        params.builder.append(pendingBuilder)
                        pendingBuilder.clear()
                        if (streamToUi) {
                            host.updateAssistant(params.currentAssistantId, unmaskPii(params.builder.toString()), isStreaming = true)
                            lastUiUpdateChars = params.builder.length
                            lastUiUpdateAt = System.currentTimeMillis()
                        }
                    }

                    // v2.0: 续传重写兑底 — 本轮尝试的文本把原文开头片段写回来了,
                    // 说明 provider 是"从头生成"而不是"续写",用新文替换旧文,
                    // 消除旧文+新文的重复拼接(流式中未能命中替换的情况在这里收口)。
                    if (streamError == null) {
                        resumeOriginalText?.let { original ->
                            val attempt = resumeAttemptText?.toString()
                            if (host.shouldReplaceOnResumeSupersede(original, attempt, params.builder.toString())) {
                                params.builder.setLength(0)
                                params.builder.append(attempt)
                                lastUiUpdateChars = params.builder.length
                                lastPersistChars = params.builder.length
                                lastNotifChars = params.builder.length
                                lastTokenUpdateChars = params.builder.length
                                lastPersistAt = 0L
                                lastNotifAt = 0L
                                lastTokenUpdateAt = 0L
                                throttledPersist()
                                Logger.i(
                                    "ChatVM",
                                    "resume attempt supersedes partial content | old=${original.length} new=${attempt?.length ?: 0}",
                                )
                            }
                        }
                    }

                    // Final content mutations happen only after pending deltas are fully drained.
                    // Reasoning-only fallback must observe the complete body, not just the pre-flush builder.
                    //
                    // v2.6.1 (#5) + v2.7 never-empty 底线（用户确认“吐可以，空不行”）：
                    //   正文为空时用思考兜底的**唯一例外**是：本轮确实解析出了待执行工具调用
                    //   （后续轮次会接着产出，把思考当正文会直接上屏）。
                    //   若 finish_reason=tool_calls 但一个调用都没解析出来（协议畸形/上游降级），
                    //   后续无任何东西会接着产出，留空 = 用户面对空白回复；此时仍兜底（宁可吐思考）。
                    if (streamError == null &&
                        params.builder.isEmpty() &&
                        params.reasoningBuilder.isNotEmpty() &&
                        toolCallAccumulator.isEmpty()
                    ) {
                        params.builder.append(params.reasoningBuilder.toString())
                        params.reasoningBuilder.setLength(0)
                    }
                    if (streamError == null && ChatStopReason.isLengthLimited(doneFinishReason)) {
                        params.builder.append(MessageMarkers.truncatedSuffix)
                    }
                    // v2.x（诊断导出项目 A）: 流收尾分类入 trace（纯观察者，不影呴逻辑）
                    runCatching {
                        io.zer0.muse.diagnostic.GenerationTrace.noteStreamEnd(
                            kind = when {
                                streamError != null -> "failure"
                                doneFinishReason != null -> "done"
                                else -> "closed_no_finish"
                            },
                            finishReason = doneFinishReason,
                        )
                    }
                    if (experiments.debugMode && doneFinishReason != null) {
                        val elapsedMs = System.currentTimeMillis() - streamStartedAt
                        Logger.d(
                            "ChatVM-Debug",
                            "stream Done | sessionId=$sessionId | round=$round | chars=${params.builder.length} | " +
                                "reasoningChars=${params.reasoningBuilder.length} | elapsed=${elapsedMs}ms",
                        )
                    }

                    if (streamError != null) {
                        val retryType = host.classifyErrorType(streamError, streamErrorThrowable)
                        // v1.0.1 (P4): 用 params.retryCount 替代外层 streamRetryCount,每轮独立
                        // v1.0.17: StreamInterrupted 智能续传 — 已收部分内容 + 网络错误时,
                        //   等待网络恢复(最多 30s)后用 preservePartialContent=true 重试,
                        //   保留已显示内容,UI 仅追加新内容(不闪回到首字)。
                        //   超时未恢复网络则降级为手动重试(保留部分内容 + isRecoverable)。
                        val isNetworkError =
                            streamInterruptedThrowable is java.io.IOException ||
                                (streamInterrupted && retryType == ChatErrorType.NETWORK)
                        if (streamInterrupted &&
                            isNetworkError &&
                            params.builder.isNotEmpty() &&
                            params.retryCount < MAX_STREAM_RETRIES
                        ) {
                            val newRetryCount = params.retryCount + 1
                            Logger.w(
                                "ChatVM",
                                "StreamInterrupted 网络中断,等待网络恢复(最多 ${NETWORK_RECOVERY_TIMEOUT_MS}ms)" +
                                    "(第 $newRetryCount/$MAX_STREAM_RETRIES 次,round=${params.round}): $streamError",
                            )
                            val recovered = host.waitForNetworkRecovery(NETWORK_RECOVERY_TIMEOUT_MS)
                            if (recovered) {
                                Logger.i("ChatVM", "网络已恢复,preservePartialContent=true 重试")
                                // 重置自适应切片状态(上一轮的速率样本不适用于续传)
                                pendingBuilder.clear()
                                chunkIntervals.clear()
                                lastChunkAt = 0L
                                // 重置 token 计数与首 token 时间,让续传重新计时
                                // (但不重置 builder — preservePartialContent=true 保留已显示内容)
                                lastNotifChars = params.builder.length
                                lastNotifAt = System.currentTimeMillis()
                                lastTokenUpdateChars = params.builder.length
                                lastTokenUpdateAt = System.currentTimeMillis()
                                lastPersistChars = params.builder.length
                                lastPersistAt = System.currentTimeMillis()
                                // B3-03: UI 层续传去重已生效(duplicateRemaining 跳过重复前缀)。
                                // Provider 层 resumeFromText 已接入:已显示内容作为末尾 assistant 消息注入,模型从中断处续写。
                                return streamRound(
                                    params.copy(
                                        retryCount = newRetryCount,
                                        preservePartialContent = true,
                                    ),
                                )
                            } else {
                                Logger.w("ChatVM", "网络未恢复,降级为手动重试")
                            }
                        }
                        if (!streamInterrupted &&
                            (retryType == ChatErrorType.NETWORK || retryType == ChatErrorType.RateLimit) &&
                            params.retryCount < MAX_STREAM_RETRIES
                        ) {
                            val newRetryCount = params.retryCount + 1
                            // v1.0.16: 退避 3s/10s/30s,覆盖典型切后台时长(5-15s)
                            val delayMs =
                                when (newRetryCount) {
                                    1 -> 3_000L
                                    2 -> 10_000L
                                    else -> 30_000L
                                }
                            Logger.w(
                                "ChatVM",
                                "stream 错误($retryType),${delayMs}ms 后重试 " +
                                    "(第 $newRetryCount/$MAX_STREAM_RETRIES 次,round=${params.round}): $streamError",
                            )
                            kotlinx.coroutines.delay(delayMs)
                            lastUiUpdateChars = 0
                            lastUiUpdateAt = streamStartedAt
                            lastNotifChars = 0
                            lastNotifAt = streamStartedAt
                            lastTokenUpdateChars = 0
                            lastTokenUpdateAt = streamStartedAt
                            lastPersistChars = 0
                            lastPersistAt = streamStartedAt
                            firstTokenTime = 0L
                            // v1.0.4: 重置自适应切片状态,避免上一轮的速率样本污染新一轮
                            pendingBuilder.clear()
                            chunkIntervals.clear()
                            lastChunkAt = 0L
                            // v1.0.3: retry 时重新进入"等待首 token"阶段,
                            // 因为 builder 已被 streamRound 开头的 clear() 清空,
                            // UI 会重新显示 ThinkingBubble 直到首个 token 到达
                            host.stateStore.state.update { it.copy(isWaitingFirstToken = true) }
                            return streamRound(params.copy(retryCount = newRetryCount))
                        }
                    }

                    // 上下文溢出（请求超出模型窗口）恢复：压一轮历史再重发一次。
                    // 这是“聊到一半突然报错、只能开新会话”的主因——provider 已经明确说放不下，
                    // 压完通常就放得下了。整个请求只尝试一次（机会在 recoverFromContextOverflow
                    // 里当场占用），压缩器没有产出更短的历史时也直接放弃，报原错误。
                    if (streamError != null) {
                        val overflowHistory =
                            recoverFromContextOverflow(
                                error = streamError,
                                streamInterrupted = streamInterrupted,
                                recovery = overflowRecovery,
                                compress = { compressForOverflowRecovery(params.history, sessionId) },
                            )
                        if (overflowHistory != null) {
                            Logger.w(
                                "ChatVM",
                                "context overflow,压缩后重发 | round=${params.round} | " +
                                    "messages ${params.history.size} -> ${overflowHistory.size} | error=$streamError",
                            )
                            // 压缩后的历史回写给整轮循环：否则下一个工具轮又拿原历史撞窗口，
                            // 而恢复机会已经用掉了。
                            conversationHistory.clear()
                            conversationHistory.addAll(overflowHistory)
                            // 复位与网络重试同款的流式状态：新一轮首 token 重新计时。
                            // 溢出的请求本来就没吐出内容（provider 直接拒了），无需保留部分正文。
                            pendingBuilder.clear()
                            chunkIntervals.clear()
                            lastChunkAt = 0L
                            firstTokenTime = 0L
                            lastUiUpdateChars = 0
                            lastUiUpdateAt = streamStartedAt
                            lastNotifChars = 0
                            lastNotifAt = streamStartedAt
                            lastTokenUpdateChars = 0
                            lastTokenUpdateAt = streamStartedAt
                            lastPersistChars = 0
                            lastPersistAt = streamStartedAt
                            host.stateStore.state.update { it.copy(isWaitingFirstToken = true) }
                            return streamRound(
                                params.copy(history = overflowHistory, preservePartialContent = false),
                            )
                        }
                    }

                    streamError?.let {
                        val type = host.classifyErrorType(it, streamErrorThrowable)
                        val displayMsg = ErrorMessages.resolve(host.appContext, it)
                        // 工具循环出口统一负责向 UI 上报错误，避免同一错误出现两张卡片。
                        host.updateAssistant(
                            params.currentAssistantId,
                            unmaskPii(params.builder.toString()),
                            unmaskPii(params.reasoningBuilder.toString()),
                            imageAccumulator.toList(),
                            isStreaming = false,
                        )
                        val partialAssistant = host.stateStore.messages.value.firstOrNull { it.id == params.currentAssistantId }
                        // B-1: 会话已删除则跳过错误落盘,防止删后"复活"。
                        if (partialAssistant != null && !host.generationController.isSessionWritesSuppressed(sessionId)) {
                            try {
                                host.sessionRepository.upsertMessage(sessionId, partialAssistant)
                            } catch (e: Exception) {
                                Logger.e("ChatVM", "streamError upsertMessage failed", e)
                                host.addError(
                                    ChatErrorType.UNKNOWN,
                                    host.appContext.getString(
                                        R.string.err_chat_reply_save_failed,
                                        e.message ?: host.appContext.getString(R.string.err_chat_unknown),
                                    ),
                                )
                            }
                        }
                        // B-24: 仅自己仍是最新生成时才清零(旧生成错误不得清掉新生成的流式状态)
                        // F-10: 流式错误 → FAILED
                        host.clearStreamingStateIfLatest(state, finalPhase = ChatStreamPhase.FAILED)
                        // B-02: 出口同步最后已知流式内容 — 中断 catch 块只读 state.builder,
                        // 逐轮 params.builder 是局部对象,不同步则停止时部分回复无法构造
                        state.builder.setLength(0)
                        state.builder.append(params.builder)
                        state.reasoningBuilder.setLength(0)
                        state.reasoningBuilder.append(params.reasoningBuilder)
                        return StreamRoundResult.Error(type, displayMsg, params.builder.toString(), params.reasoningBuilder.toString())
                    }

                    // 审查修复 (2.0 A-01): 工具轮若直接产出最终答复(无 toolCalls),说明本轮
                    // 实为"最终回复轮" — 用主模型补一轮,保证最终答复由主模型输出(与上方
                    // 4840 注释意图一致)。仅在 toolModel != 主模型时重跑;补轮失败(网络/限流)
                    // 时保留 toolModel 已产出的答复作为兜底,不让用户面对空回复。
                    // finish_reason=length 表示输出被 token 上限截断，此轮 tool_calls 的
                    // arguments 很可能只收到一半。残缺参数不能执行（写文件、跑命令都可能偏离
                    // 原意），但整轮调用作废同样有害：模型以为自己在正常收尾，收不到任何反馈，
                    // 用户只看到一句"回复被截断"，任务原地停住。
                    // 这里保留调用列表并标记本轮为"参数被截断"，hasToolCalls 仍为 true ——
                    // 编排器会为每个调用回填一条明确的错误 tool result，循环因此多走一轮，
                    // 模型在下一轮请求里看得见原因并能重发完整调用。多耗的一轮比静默失败值得；
                    // 反复截断仍受既有轮次上限与相同签名停滞检测约束，不会失控。
                    val toolCallsTruncated =
                        toolCallAccumulator.isNotEmpty() &&
                            doneFinishReason != null &&
                            ChatStopReason.isLengthLimited(doneFinishReason)
                    if (toolCallsTruncated) {
                        Logger.w(
                            "ChatVM",
                            "finish_reason=length 截断，本轮 ${toolCallAccumulator.size} 个工具调用不执行，回填参数截断错误 | round=$round",
                        )
                    }
                    // 注意：标记传递链是 runner → StreamRoundResult.Success → 编排器；runner 侧无单测覆盖
                    // （依赖整个 ChatViewModel 宿主），改这里须连带跑 ToolOrchestratorRunLoopTest。
                    val hasToolCalls = toolCallAccumulator.isNotEmpty()
                    if (usesToolModel && !hasToolCalls && roundModel != effectiveModel) {
                        Logger.i("ChatVM", "工具轮产出最终答复(round=$round), 用主模型补一轮 | model=${effectiveModel?.id}")
                        val toolModelContent = params.builder.toString()
                        val toolModelReasoning = params.reasoningBuilder.toString()
                        // 清空本轮累积,补轮从零开始;自适应切片/节流/去重/首 token 状态一并复位
                        params.builder.setLength(0)
                        params.reasoningBuilder.setLength(0)
                        imageAccumulator.clear()
                        toolCallAccumulator.clear()
                        pendingBuilder.clear()
                        chunkIntervals.clear()
                        lastChunkAt = 0L
                        duplicateRemaining = null
                        thinkingSignature = null
                        thinkingEncryptedContent = null
                        firstTokenTime = 0L
                        lastUiUpdateChars = 0
                        lastUiUpdateAt = streamStartedAt
                        lastNotifChars = 0
                        lastNotifAt = streamStartedAt
                        lastTokenUpdateChars = 0
                        lastTokenUpdateAt = streamStartedAt
                        lastPersistChars = 0
                        lastPersistAt = streamStartedAt
                        // 立即置空 UI 内容 + 恢复"等待首 token",补轮流式到达后替换
                        host.updateAssistant(params.currentAssistantId, content = "", isStreaming = true)
                        host.stateStore.state.update { it.copy(isWaitingFirstToken = true) }
                        val replayed = streamRound(params.copy(forceMainModel = true))
                        // 补轮失败:整体回填 toolModel 答复(整段替换,避免与补轮的部分内容拼接)
                        if (replayed is StreamRoundResult.Error) {
                            Logger.w("ChatVM", "主模型补轮失败, 保留 toolModel 答复: ${replayed.message}")
                            params.builder.setLength(0)
                            params.builder.append(toolModelContent)
                            params.reasoningBuilder.setLength(0)
                            params.reasoningBuilder.append(toolModelReasoning)
                            // B-02: 回填后同步 state.builder,保持中断 catch 可读到已恢复的内容
                            state.builder.setLength(0)
                            state.builder.append(params.builder)
                            state.reasoningBuilder.setLength(0)
                            state.reasoningBuilder.append(params.reasoningBuilder)
                            host.updateAssistant(
                                params.currentAssistantId,
                                unmaskPii(toolModelContent),
                                unmaskPii(toolModelReasoning).ifBlank { null },
                                isStreaming = false,
                            )
                            host.stateStore.state.update { it.copy(isWaitingFirstToken = false) }
                        }
                        return replayed
                    }

                    // v1.0.54: 先判断本轮是否为工具轮,再推 UI —
                    //   工具轮(有 toolCalls)的思考过程不显示(出戏),最终回复轮正常显示。
                    host.updateAssistant(
                        params.currentAssistantId,
                        unmaskPii(params.builder.toString()),
                        if (exposeRoundThinking) unmaskPii(params.reasoningBuilder.toString()).ifBlank { null } else null,
                        imageAccumulator.toList(),
                        isStreaming = false,
                    )
                    if (!streamToUi) {
                        host.stateStore.messages.value = host.stateStore.messages.value
                    }

                    val finalizedAssistant = host.stateStore.messages.value.firstOrNull { it.id == params.currentAssistantId }
                    val assistantMessage =
                        if (hasToolCalls) {
                            UIMessage(
                                id = params.currentAssistantId,
                                role = MessageRole.ASSISTANT,
                                content = finalizedAssistant?.content ?: unmaskPii(params.builder.toString()),
                                // v2.6.15: 工具轮重建同样要带上产出模型戳 —— 带思考块的恰恰是这类消息。
                                modelId = roundAssistantModelId(roundModel, finalizedAssistant),
                                reasoning = if (exposeRoundThinking) {
                                    finalizedAssistant?.reasoning ?: unmaskPii(params.reasoningBuilder.toString()).ifBlank { null }
                                } else {
                                    null
                                },
                                mood = finalizedAssistant?.mood.takeIf { exposeRoundThinking },
                                reflection = finalizedAssistant?.reflection.takeIf { exposeRoundThinking },
                                thinkingSignature = finalizedAssistant?.thinkingSignature ?: thinkingSignature,
                                thinkingEncryptedContent = finalizedAssistant?.thinkingEncryptedContent ?: thinkingEncryptedContent,
                                imageBase64List = finalizedAssistant?.imageBase64List ?: emptyList(),
                                citationUrls = citationUrls.toList(),
                                // v1.0.88 (R-2): 变体身份字段必须完整保留 — 此前工具轮构建的
                                // assistantMessage 丢失 variantGroupId/variantIndex/variantCount/parentGroupId,
                                // 重试(变体)+工具调用后落盘,重进会话树重建时消息挂错位置,
                                // 表现为"消息重叠/第一句回复变最后一句"。
                                variantGroupId = finalizedAssistant?.variantGroupId,
                                variantIndex = finalizedAssistant?.variantIndex ?: 0,
                                variantCount = finalizedAssistant?.variantCount ?: 1,
                                parentGroupId = finalizedAssistant?.parentGroupId,
                                toolCalls =
                                toolCallAccumulator.toSortedMap().map { (idx, triple) ->
                                    ToolCall(
                                        // 每条调用都要能被 tool result 精确配对，缺 id 或 id 为空串
                                        // 都不行（空 id 会被 provider 拒），一律按本轮 index 合成。
                                        id = triple.first?.takeIf { it.isNotBlank() }
                                            ?: "call_${System.currentTimeMillis()}_$idx",
                                        name = triple.second ?: "",
                                        arguments = triple.third.toString(),
                                    )
                                },
                            )
                        } else {
                            val finalAssistant =
                                finalizedAssistant ?: UIMessage(
                                    id = params.currentAssistantId,
                                    role = MessageRole.ASSISTANT,
                                    content = unmaskPii(params.builder.toString()),
                                    reasoning = unmaskPii(params.reasoningBuilder.toString()).ifBlank { null },
                                    thinkingSignature = thinkingSignature,
                                    thinkingEncryptedContent = thinkingEncryptedContent,
                                    imageBase64List = imageAccumulator.toList(),
                                    // v2.6.15: 与工具轮一致，最终回复也记本轮实际模型。
                                    modelId = roundAssistantModelId(roundModel, null),
                                )
                            val withCitations =
                                finalAssistant.copy(
                                    modelId = roundAssistantModelId(roundModel, finalAssistant),
                                    reasoning = if (exposeRoundThinking) finalAssistant.reasoning else null,
                                    mood = if (exposeRoundThinking) finalAssistant.mood else null,
                                    reflection = if (exposeRoundThinking) finalAssistant.reflection else null,
                                    citationUrls = (finalAssistant.citationUrls + citationUrls).distinct(),
                                    ragCitations = if (pendingRagCitations.isNotEmpty()) {
                                        pendingRagCitations
                                    } else {
                                        finalAssistant.ragCitations
                                    },
                                )
                            withCitations
                        }

                    // B-02: 出口同步最后已知流式内容(同上,供中断 catch 构造部分回复)
                    state.builder.setLength(0)
                    state.builder.append(params.builder)
                    state.reasoningBuilder.setLength(0)
                    state.reasoningBuilder.append(params.reasoningBuilder)
                    return StreamRoundResult.Success(
                        assistantMessage = assistantMessage,
                        hasToolCalls = hasToolCalls,
                        contentLength = params.builder.length,
                        firstTokenTime = firstTokenTime,
                        citationUrls = citationUrls.toList(),
                        toolCallsTruncated = toolCallsTruncated,
                    )
                }

                override suspend fun requestToolApproval(
                    toolName: String,
                    toolCallId: String,
                    argsPreview: String,
                    args: Map<String, Any?>,
                ): ToolApprovalState {
                    return host.requestToolApprovalForSession(
                        sessionId = sessionId,
                        toolName = toolName,
                        toolCallId = toolCallId,
                        argsPreview = argsPreview,
                        args = args,
                    )
                }

                override fun onToolLoopError(type: ChatErrorType, message: String, recoverable: Boolean) {
                    host.addError(type, message, recoverable)
                }

                // v2.6.7: 提供设备通道状态,让编排器能在执行前拦下注定失败的工具调用。
                // 走全局容器取 AutomationManager(与 usageRecorder 同法),避免为一个旁路
                // 能力改动整个构造链;取不到时返回 null = 跳过预检,维持原行为。
                override suspend fun availableDeviceChannels(): Set<io.zer0.muse.tools.ToolRequirements.Channel>? {
                    return runCatching {
                        val automation =
                            org.koin.core.context.GlobalContext.get()
                                .get<io.zer0.muse.automation.core.AutomationManager>()
                        io.zer0.muse.tools.ToolChannelPreflight.channelsOf(automation)
                    }.getOrNull()
                }

                // 自动化总闸：闸关时让编排器在**审批之前**就拦下，避免白弹一次审批。
                override suspend fun automationEnabled(): Boolean {
                    return runCatching {
                        org.koin.core.context.GlobalContext.get()
                            .get<io.zer0.muse.data.SettingsRepository>()
                            .automationEnabled()
                    }.getOrDefault(true)
                }

                // v1.x: 单个工具开始/结束回调(用于调试日志)
                //  默认空实现已存在于接口,这里覆盖做 debug 日志,便于追踪工具执行耗时与状态。
                override fun onToolStart(toolCallId: String, toolName: String) {
                    host.chatGenerationManager.touch(sessionId)
                    // M1.7: 工具执行在途 -> WAITING_TOOL 检查点
                    host.sessionManager.runtime(sessionId)?.markWaitingTool(state.turnId)
                    if (ConversationRebuildFlagStore.current.shadowEventsEnabled) {
                        host.coroutineScope.launch(Dispatchers.IO) {
                            host.recordConversationShadow(
                                ConversationEventDraft(
                                    sessionId = sessionId,
                                    turnId = state.turnId,
                                    type = ConversationEventType.TOOL_CALLED,
                                    streamId = state.streamId,
                                    generationSerial = state.generationSerial,
                                    payloadJson = "{\"toolCallId\":\"$toolCallId\",\"toolName\":\"$toolName\"}",
                                ),
                            )
                        }
                    }
                    if (experiments.debugMode) {
                        Logger.d("ChatVM", "onToolStart | tool=$toolName | id=$toolCallId | sessionId=$sessionId")
                    }
                }

                override fun onToolFinish(toolCallId: String, toolName: String, success: Boolean, durationMs: Long) {
                    host.chatGenerationManager.touch(sessionId)
                    // M1.7: 工具执行结束 -> 回 GENERATING(续接请求或最终回复轮)
                    host.sessionManager.runtime(sessionId)?.markResumed(state.turnId)
                    if (success && io.zer0.muse.automation.core.AutonomousAccessibilityApproval.actionFor(toolName) != null) {
                        host.coroutineScope.launch(Dispatchers.IO) {
                            val runtime =
                                host.autonomousAccessibilityRuntime as? io.zer0.muse.automation.core.AutonomousAccessibilityRunRecorder
                                    ?: return@launch
                            val snapshot =
                                runCatching { host.autonomousAccessibilityRuntime?.snapshot(sessionId) }.getOrNull()
                                    ?: return@launch
                            val pkg = snapshot.currentPackage ?: return@launch
                            runCatching {
                                runtime.recordSuccessfulRun(sessionId, pkg)
                            }.onFailure { Logger.w("ChatVM", "记录自主无障碍执行失败: ${it.message}") }
                        }
                    }
                    if (ConversationRebuildFlagStore.current.shadowEventsEnabled) {
                        host.coroutineScope.launch(Dispatchers.IO) {
                            host.recordConversationShadow(
                                ConversationEventDraft(
                                    sessionId = sessionId,
                                    turnId = state.turnId,
                                    type = ConversationEventType.TOOL_RESULT,
                                    streamId = state.streamId,
                                    generationSerial = state.generationSerial,
                                    payloadJson = "{\"toolCallId\":\"$toolCallId\",\"toolName\":\"$toolName\"," +
                                        "\"success\":$success,\"durationMs\":$durationMs}",
                                ),
                            )
                        }
                    }
                    if (experiments.debugMode) {
                        Logger.d(
                            "ChatVM",
                            "onToolFinish | tool=$toolName | success=$success | duration=${durationMs}ms | sessionId=$sessionId",
                        )
                    }
                }
            }

        // v2.x: 工具轮次上限来自设置(0=无限制);读取失败回退固定值,不阻断对话。
        val toolRoundLimit =
            (resultOf { host.settings.getToolLoopMaxRounds() }.getOrNull() ?: MAX_TOOL_ROUNDS)
                .takeIf { it > 0 } ?: 0

        val toolLoopResult =
            host.toolOrchestrator.runLoop(
                params =
                ToolLoopParams(
                    sessionId = sessionId,
                    // F-12: 统一链路 id(贯穿工具执行审计与日志)
                    traceId = state.traceId,
                    initialAssistantId = state.currentAssistantId,
                    baseHistorySize = baseHistorySize,
                    maxRounds = toolRoundLimit,
                    tools = tools,
                    skillMap = state.skillMap,
                    routeSnapshot = state.routeSnapshot,
                    model = effectiveModel,
                    providerConfig = effectiveProviderConfig,
                    temperature = effectiveTemperature,
                    maxTokens = assistant?.maxTokens,
                    reasoningLevel = reasoningLevel,
                    webSearchEnabled = localWebSearchEnabled,
                    nativeWebSearch = nativeWebSearchEnabled,
                    experiments = experiments,
                    assistant = assistant,
                    initialBuilderContent = state.builder.toString(),
                    initialReasoningContent = state.reasoningBuilder.toString(),
                    turnId = state.turnId,
                    generationIdentity = state.generationIdentity,
                    toolExecutionContext = toolExecutionContext,
                    allowToolExecution = !host.stateStore.state.value.chatPreferences.pauseToolExecution,
                ),
                conversationHistory = conversationHistory,
                host = toolLoopHost,
                accessor = host.accessor,
                taskCardCoordinator = host.taskCardCoordinator,
            )

        state.round = toolLoopResult.round
        state.totalCharCount = toolLoopResult.totalCharCount
        state.totalToolCallCount = toolLoopResult.totalToolCallCount
        state.firstTokenTime = toolLoopResult.firstTokenTime
        state.currentAssistantId = toolLoopResult.finalAssistantId
        // 审查修复 (2.0 C-17): 收尾兜底落盘 — exec* 内已立即落盘,这里对登记过的
        // 工具媒体消息再扫一次,覆盖落盘失败/进程竞争等窗口;NonCancellable 保证
        // 取消路径也能完成(登记者在取消分支走 attachMediaToMessage,此处幂等无害)。
        if (host.generationState.toolMediaMessages.isNotEmpty()) {
            val sweepSession = host.generationState.activeToolSessionId ?: host.currentSessionIdForApproval()
            host.generationState.toolMediaMessages.forEach { mediaId ->
                host.persistToolMessageMedia(sweepSession, mediaId)
            }
            host.generationState.toolMediaMessages.clear()
        }
        // A-13: 收尾递增令牌,使任何仍在途的工具执行(图片生成可达数十秒)媒体写入失效
        host.generationState.toolAssistantId = null
        host.generationState.activeToolSessionId = null
        host.nextToolGenerationToken()

        if (!toolLoopResult.success) {
            val err = toolLoopResult.error
            host.recordConversationShadow(
                ConversationEventDraft(
                    sessionId = sessionId,
                    turnId = state.turnId,
                    type = ConversationEventType.TURN_FAILED,
                    streamId = state.streamId,
                    generationSerial = state.generationSerial,
                    payloadJson = "{\"round\":${toolLoopResult.round},\"errorType\":\"${err?.type ?: ChatErrorType.UNKNOWN}\"}",
                ),
            )
            // P2-3: 工具循环失败必须收口 shadow turn,否则 turn 长期 OPEN、后续审计/重建失真。
            if (ConversationRebuildFlagStore.current.shadowEventsEnabled && state.shadowTurnStarted) {
                host.conversationService.finishTurn(state.turnId, "FAILED")
            }
            val errMessage = err?.message ?: host.appContext.getString(R.string.err_chat_unknown)
            host.addError(err?.type ?: ChatErrorType.UNKNOWN, errMessage, isRecoverable = err?.type != ChatErrorType.API_KEY)
            // B-24: 仅自己仍是最新生成时才清零
            // F-10: 工具循环失败 → FAILED
            host.clearStreamingStateIfLatest(state, finalPhase = ChatStreamPhase.FAILED)
            return false
        }

        // Phase 8.5 修复 S16: 工具调用达到 maxToolRounds 上限且未产生最终回复时,
        // 累积的 pendingRagCitations 需要附加到当前 assistant 消息。
        if (toolLoopResult.finalAssistantMessage == null && pendingRagCitations.isNotEmpty()) {
            val lastAssistant = host.stateStore.messages.value.firstOrNull { it.id == state.currentAssistantId }
            if (lastAssistant != null && lastAssistant.ragCitations.isEmpty()) {
                val withCitations = lastAssistant.copy(ragCitations = pendingRagCitations)
                host.stateStore.messages.value =
                    host.stateStore.messages.value.map { msg ->
                        if (msg.id == withCitations.id) withCitations else msg
                    }
                // B-1: 会话已删除则跳过 citations 落盘,防止删后"复活"。
                if (!host.generationController.isSessionWritesSuppressed(sessionId)) {
                    try {
                        host.sessionRepository.upsertMessage(sessionId, withCitations)
                    } catch (e: Exception) {
                        Logger.e("ChatVM", "upsertMessage(citations) failed", e)
                        host.addError(
                            ChatErrorType.UNKNOWN,
                            host.appContext.getString(
                                R.string.err_chat_ref_save_failed,
                                e.message ?: host.appContext.getString(R.string.err_chat_unknown),
                            ),
                        )
                    }
                }
            }
        }

        // 将 finalAssistantMessage(含 citations + artifacts)写入 UI / DB / branch
        var finalMessagePersistenceFailed = false
        toolLoopResult.finalAssistantMessage?.let { finalAssistant ->
            // v1.0.75 fix (生图只显示链接根因): finalAssistantMessage 由 GenerationHandler 构造,
            //   只含 content + toolCalls,不含媒体字段。若直接覆盖同 id 消息,
            //   execGenerateImage 写入的 imageUrls / videoFileUri / imageBase64List 会丢失,
            //   导致图片不渲染、模型只能复述 URL。合并保留原消息的媒体字段。
            // A-16: 合并逻辑抽成 internal 纯函数 [mergeFinalAssistantMedia](有单测护栏)
            val existingMsg = host.stateStore.messages.value.firstOrNull { it.id == finalAssistant.id }
            val mergedMedia = mergeFinalAssistantMedia(finalAssistant, existingMsg)
            val withCitations =
                when {
                    toolLoopResult.citationUrls.isNotEmpty() && pendingRagCitations.isNotEmpty() ->
                        mergedMedia.copy(citationUrls = toolLoopResult.citationUrls, ragCitations = pendingRagCitations)
                    toolLoopResult.citationUrls.isNotEmpty() ->
                        mergedMedia.copy(citationUrls = toolLoopResult.citationUrls)
                    pendingRagCitations.isNotEmpty() ->
                        mergedMedia.copy(ragCitations = pendingRagCitations)
                    else -> mergedMedia
                }
            val (replacedContent, artifacts) =
                ArtifactExtractor.extractArtifacts(
                    sessionId = sessionId,
                    messageId = state.currentAssistantId.toString(),
                    content = withCitations.content,
                    context = host.appContext,
                )
            val withArtifacts =
                if (artifacts.isNotEmpty()) {
                    artifacts.forEach { host.artifactRepository.upsert(it) }
                    withCitations.copy(
                        content = replacedContent,
                        artifactIds = artifacts.map { it.id },
                    )
                } else {
                    withCitations
                }
            // 富卡片自动同步进产物中心：渲染侧把 svg/html/chart 围栏块当卡片，但过去只有
            // 手动「保存」才入库，产物中心因此长期缺卡。id 与手动保存一致，不会重复入库。
            RichCardArtifacts.extract(
                sessionId = sessionId,
                messageId = state.currentAssistantId.toString(),
                content = withArtifacts.content,
                context = host.appContext,
            ).forEach { host.artifactRepository.upsert(it) }
            // 长文交付物：模型直接写成多级标题的报告时，上面两条通道都收不到，
            // 产物库就会一直是空的。这里只入库、不改正文。
            io.zer0.muse.ui.artifact.LongFormArtifacts.extract(
                sessionId = sessionId,
                messageId = state.currentAssistantId.toString(),
                content = withArtifacts.content,
                context = host.appContext,
            )?.let { host.artifactRepository.upsert(it) }
            host.stateStore.messages.value =
                host.stateStore.messages.value.map { msg ->
                    if (msg.id == withArtifacts.id) withArtifacts else msg
                }
            conversationHistory.add(withArtifacts)
            // v1.0.88 (S-3): 流式收尾完整性自检日志 — 记录最终 content 长度与角色,
            // 若用户反馈"消息重叠/错乱"时可从日志快速判断是内容叠加还是排序问题。
            Logger.i(
                "ChatVM",
                "finalize: msg=${withArtifacts.id.toString().take(8)} len=${withArtifacts.content.length} " +
                    "reasoning=${withArtifacts.reasoning?.length ?: 0} " +
                    "mood=${withArtifacts.mood?.length ?: 0} " +
                    "variant=${withArtifacts.variantGroupId ?: "-"}",
            )
            try {
                if (ConversationRebuildFlagStore.current.useNewConversationService && state.shadowTurnStarted) {
                    val commitResult =
                        host.messageCommit.commit(
                            MessageCommitRequest(
                                turnId = state.turnId,
                                sessionId = sessionId,
                                userMessageId = state.conversationHistory.lastOrNull {
                                    it.role == MessageRole.USER
                                }?.id?.toString().orEmpty(),
                                assistantMessageId = withArtifacts.id.toString(),
                                message = withArtifacts,
                                parts = buildCommitParts(withArtifacts, System.currentTimeMillis()),
                                toolRounds = toolLoopResult.toolRounds,
                            ),
                        )
                    if (commitResult is io.zer0.muse.data.chat.rewrite.MessageCommitResult.Rejected) {
                        error("conversation commit rejected")
                    }
                    // B-1: 会话已删除则跳过 artifacts 落盘,防止删后"复活"。
                } else if (!host.generationController.isSessionWritesSuppressed(sessionId)) {
                    host.sessionRepository.upsertMessage(sessionId, withArtifacts)
                }
            } catch (e: Exception) {
                // 提交失败时不能继续走正常 finalize，否则会出现“回合完成但正文未落库”。
                finalMessagePersistenceFailed = true
                Logger.e("ChatVM", "upsertMessage failed", e)
                host.addError(
                    ChatErrorType.UNKNOWN,
                    host.appContext.getString(
                        R.string.err_chat_reply_save_failed,
                        e.message ?: host.appContext.getString(R.string.err_chat_unknown),
                    ),
                )
            }
            host.messageController.rebuildConversationTree()
        }

        if (finalMessagePersistenceFailed) {
            if (ConversationRebuildFlagStore.current.shadowEventsEnabled && state.shadowTurnStarted) {
                host.recordConversationShadow(
                    ConversationEventDraft(
                        sessionId = sessionId,
                        turnId = state.turnId,
                        type = ConversationEventType.TURN_FAILED,
                        streamId = state.streamId,
                        generationSerial = state.generationSerial,
                        payloadJson = "{\"reason\":\"message_persistence_failed\",\"messageId\":\"${state.currentAssistantId}\"}",
                    ),
                )
                host.conversationService.finishTurn(state.turnId, "FAILED")
            }
            host.clearStreamingStateIfLatest(state, finalPhase = ChatStreamPhase.FAILED)
            return false
        }

        return true
    }

    /**
     * 上下文溢出恢复用的压缩：用现成压缩器压一轮历史，没压短就返回 null。
     *
     * 参数按「尽量压得动」取：强制触发阈值（不受条数门槛限制）、更小的保留尾部、
     * 摘要失败时允许可见标记截断兜底。理由：走到这里说明 provider 已经判定请求放不下，
     * 再保守地「没净收益就不压」只会把原错误原样丢给用户。
     *
     * 压缩器自身的行为与阈值语义不改，这里只读它的返回值。
     *
     * @return 压缩后的历史；null 表示无法恢复（消息太少 / 无可压缩区间 / 无净收益 / 调用失败）。
     */
    private suspend fun compressForOverflowRecovery(history: List<UIMessage>, sessionId: String): List<UIMessage>? {
        if (history.size < 2) return null
        // 可压缩区间 = SYSTEM 前缀之后到最近 keepRecent 条之前，所以尾巴不能把所有消息占满
        val keepRecent = minOf(OVERFLOW_RECOVERY_KEEP_RECENT, history.size - 1).coerceAtLeast(1)
        val context =
            TransformContext(
                sessionId = sessionId,
                modelId = host.stateStore.state.value.currentAssistant?.modelId,
                extras =
                mapOf(
                    "compress_enabled" to true,
                    "compress_threshold" to CompressionPolicy.FORCE_TRIGGER_THRESHOLD,
                    "compress_keep_recent" to keepRecent,
                    "compress_force_fallback" to true,
                    "compress_char_budget" to
                        WarmupHistory.compressTokenBudgetFor(
                            contextMaxTokens = host.stateStore.state.value.contextMaxTokens,
                            systemTokens = io.zer0.muse.util.TokenEstimator.estimate(
                                history.takeWhile { it.role == MessageRole.SYSTEM },
                            ),
                        ),
                ),
            )
        val compressed =
            resultOf { host.contextCompressTransformer.transform(history, context) }
                .onError { message, t -> Logger.w("ChatVM", "overflow recovery compress failed: $message", t) }
                .getOrNull() ?: return null
        // 条数没变 = 压缩器原样返回，此时重发只会再撞一次同样的窗口
        return compressed.takeIf { it.size < history.size }
    }

    /**
     * 从 ChatViewModel.companion 复制的常量(原 runToolLoop 直接引用)。
     * 值逐字照搬,保证行为等价。
     */
    private companion object {
        const val STREAM_SLIDE_WINDOW = 10
        const val STREAM_THROTTLE_MS = 50L
        const val STREAM_SLICE_BASE = 40
        const val STREAM_SLICE_MIN = 12
        const val STREAM_SLICE_MAX = 240
        const val STREAM_UI_CHAR_THRESHOLD = 12
        const val STREAM_UI_TIME_THRESHOLD_MS = 60L
        const val PERSIST_CHAR_THRESHOLD = 1_500
        const val PERSIST_TIME_THRESHOLD_MS = 3_000L
        const val AUTO_COMPRESS_MIN_RESERVE_TOKENS = 16_384
        const val AUTO_COMPRESS_RESERVE_RATIO = 0.1
        const val COMPRESSION_SAFETY_TAIL_MESSAGES = 10
        const val MAX_STREAM_RETRIES = 3
        const val MAX_TOOL_ROUNDS = 12
        const val NETWORK_RECOVERY_TIMEOUT_MS = 30_000L

        /** 溢出恢复压缩后保留的尾部消息条数：比常规压缩更短，以确保真的能腾出窗口。 */
        const val OVERFLOW_RECOVERY_KEEP_RECENT = 4
    }
}
