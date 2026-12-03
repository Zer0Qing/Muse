package io.zer0.ai.core

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 流式推理过程中产生的增量事件。
 * UI 层消费这些事件来更新气泡内容、推理过程、错误提示。
 */
sealed class ChatStreamEvent {
    /**
     * 推理过程增量(o1 / thinking 模型)。
     *
     * v1.80 (M-ANT4): [signature] 携带 Anthropic thinking 块的签名(可选),
     * 用于多轮 thinking 对话回放(signature_delta 事件发出)。
     * 非 thinking 模型 / OpenAI 等其他 Provider 该字段为 null。
     * 消费方(如 ChatViewModel)应将其存入 [UIMessage.thinkingSignature],
     * 并在下一轮请求时回传给 Anthropic(否则多轮 thinking 会失败)。
     */
    data class ReasoningDelta(
        val delta: String,
        val signature: String? = null,
        /** B5-03: OpenAI Responses reasoning item 的 encrypted_content(回放关键)。 */
        val encryptedContent: String? = null,
    ) : ChatStreamEvent()

    /** 正文增量。 */
    data class ContentDelta(val delta: String) : ChatStreamEvent()

    /**
     * Phase 8.6: 图片增量(Gemini 绘图返回的 inlineData)。
     *
     * @param imageBase64 图片 base64 数据(无 data: 前缀)
     * @param mimeType MIME 类型,如 "image/png"
     */
    data class ImageDelta(val imageBase64: String, val mimeType: String = "image/png") : ChatStreamEvent()

    /**
     * 工具调用增量(Phase 7 function calling)。
     *
     * OpenAI 流式协议中,tool_calls 是数组,每个元素有 index/id/function{name/arguments}。
     * 同一个 tool_call 可能跨多个 SSE chunk 发送(arguments 分片),需按 index 累积。
     *
     * @param index 工具调用在数组中的下标(用于累积)
     * @param id 工具调用 id(首个 chunk 携带,后续片段为 null)
     * @param name 函数名(首个 chunk 携带,后续片段为 null)
     * @param argumentsDelta 参数 JSON 增量片段
     * @param isSnapshot v1.0.81: true 表示 argumentsDelta 是完整参数快照(而非增量),
     *   消费者应替换而非追加。用于模型把 arguments 拆成多个完整 JSON 对象分片、
     *   提供方已在源头合并的场景(如 DeepSeek V4)。
     */
    data class ToolCallDelta(
        val index: Int,
        val id: String? = null,
        val name: String? = null,
        val argumentsDelta: String? = null,
        val isSnapshot: Boolean = false,
    ) : ChatStreamEvent()

    /** 一轮正常结束,带可选的停止原因。 */
    data class Done(val finishReason: String? = null) : ChatStreamEvent()

    /** 出错,流被中断。 */
    data class Error(val message: String, val throwable: Throwable? = null) : ChatStreamEvent()

    /**
     * v1.0.15: 流式连接被中断(网络切换/后台 Doze/服务端中途断开),但已收到部分内容。
     *
     * 与 [Error] 的区别:
     *  - [Error]: 还没收到任何内容(anyDeltaSent=false)就失败,UI 应显示错误并允许重试
     *  - [StreamInterrupted]: 已收到部分内容(anyDeltaSent=true)后连接断开,
     *    UI 应保留已收内容并提示"网络中断,正在尝试恢复",网络恢复后可自动重连
     *
     * 消费方(ChatViewModel)应:
     *  1. 不清空已收的 ContentDelta/ReasoningDelta,保留已生成的部分回复
     *  2. 显示"网络中断"提示(非致命错误,不弹错误对话框)
     *  3. 监听 NetworkMonitor,网络恢复后自动重新发起请求续生成
     */
    data class StreamInterrupted(
        val message: String,
        val throwable: Throwable? = null,
    ) : ChatStreamEvent()

    /**
     * B3-01: SSE 建立后长时间无首事件,已自动降级为非流式重试。
     * UI 可据此显示一次性提示。
     */
    data class FallbackNotice(val message: String) : ChatStreamEvent()

    /**
     * A5: 流式过程中的 token 用量(provider 实测值)。
     *
     * 各 Provider 在流式结束前的 usage 事件里解析并发出:
     *  - OpenAI Responses: response.completed 事件 / usage 字段(需 stream_options.include_usage)
     *  - Anthropic: message_delta.usage(输出 token) + message_start.message.usage(输入 token)
     *  - Gemini: 最后一个 SSE chunk 的 usageMetadata
     *
     * 可能多次发出(如 Anthropic 输入/输出分两次),消费方应取最后一次(总量)。
     * provider 未返回 usage 时不发该事件(消费方回退本地估算)。
     */
    data class UsageDelta(val usage: UsageTokens) : ChatStreamEvent()

    /** Provider 原生搜索返回的引用 URL；顺序与正文引用标记保持稳定。 */
    data class CitationDelta(val urls: List<String>) : ChatStreamEvent()
}

/**
 * v1.0.7: 聊天请求模式(mode: "chat" | "utility")。
 *
 * - [CHAT]:用户对话路径,reasoningLevel 由用户偏好/session 决定,可开可关
 * - [UTILITY]:后台短文本生成路径(memory 摘要 / fact 抽取 / 视觉辅助 / skill 执行 /
 *   上下文压缩 / 主动消息 / 定时任务等),强制 reasoningLevel = OFF
 *   (短输出不需要思考链 + 省 token + 降延迟),且不注入 ProviderPromptPatches
 *
 * 设计原则:
 *  - UTILITY 模式下,Provider 内部把 effectiveReasoningLevel 强制为 OFF,
 *    调用方传入的 reasoningLevel 被覆盖(utility 模式注入 reasoningLevel: "off")
 *  - 各 Provider 在 buildRequestBody 时按 mode 决定是否跳过 thinkingFormat 注入
 */
enum class ChatRequestMode {
    CHAT,
    UTILITY,
}

/**
 * 一次聊天请求的入参。
 *
 * @param messages 完整对话历史(含 system / user / assistant),由调用方裁剪
 * @param model 目标模型
 * @param temperature 采样温度,null 表示走服务端默认
 * @param maxTokens 输出上限,null 表示走服务端默认
 * @param abortSignal 由调用方持有的取消标志,置 true 后尽快中断流
 * @param tools 可选的工具定义列表(Phase 7 function calling),null 表示不启用工具调用
 * @param toolChoice 工具选择策略("auto" / "required" / "none"),null 表示由 Provider 默认处理
 * @param reasoningLevel 推理等级(Phase 8.1 M11),null 表示用 [ReasoningLevel.DEFAULT]
 *   各 Provider 根据 [Model.supportsReasoning] 和此字段决定是否发 thinking 字段
 *   v1.0.7: 当 [mode]=[ChatRequestMode.UTILITY] 时,此字段被强制覆盖为 OFF
 * @param mode v1.0.7: 请求模式,默认 [ChatRequestMode.CHAT];
 *   UTILITY 模式强制关思考(memory 摘要 / fact 抽取 / 视觉辅助等后台任务)
 */
data class ChatRequest(
    val messages: List<UIMessage>,
    val model: Model,
    val temperature: Float? = null,
    /** 已按 [ModelOutputPolicy.resolve] 约束到模型能力范围的输出上限。 */
    val maxTokens: Int? = null,
    val abortSignal: AbortSignal = AbortSignal(),
    val tools: List<ToolDefinition>? = null,
    val toolChoice: String? = null,
    /** 原生联网搜索：由具体 Provider 使用自己的搜索工具协议实现。 */
    val nativeWebSearch: Boolean = false,
    val reasoningLevel: ReasoningLevel = ReasoningLevel.DEFAULT,
    val mode: ChatRequestMode = ChatRequestMode.CHAT,
    /** 采样核概率,由助手级 topP 配置传入; null 时由 Provider/服务端默认。 */
    val topP: Float? = null,
    /**
     * v2.6.2: 当前会话 id。供中转站强制会话头（如 OpenCode Go 的
     * `x-opencode-session`）按会话派生稳定值；后台任务无会话上下文时可为 null，
     * 此时由 [RelayRequiredHeaders] 退化为 provider 粒度稳定值。
     */
    val sessionId: String? = null,
)

/**
 * 工具定义(Provider 无关的中间表示)。
 *
 * @param name 函数名
 * @param description 描述(LLM 据此决定是否调用)
 * @param parametersJsonSchema 参数的 JSON Schema 字符串(OpenAI 兼容格式)
 */
data class ToolDefinition(
    val name: String,
    val description: String,
    val parametersJsonSchema: String,
)

/** 协作式取消信号。UI 点"停止"时把 [aborted] 置 true。 */
class AbortSignal {
    @Volatile
    var aborted: Boolean = false
        private set

    private val lock = Any()
    private val listeners = LinkedHashSet<() -> Unit>()

    /**
     * 当前仍注册的监听器数量，仅供 ai 模块生命周期回归测试断言清理完成。
     */
    internal val listenerCount: Int
        get() = synchronized(lock) { listeners.size }

    /**
     * 注册一次性取消回调。返回的句柄可在请求完成时关闭，避免持有底层 HTTP 资源。
     * 若信号已经取消，回调会立即执行且不会被保存。
     */
    fun addAbortListener(listener: () -> Unit): AutoCloseable {
        var invokeImmediately = false
        synchronized(lock) {
            if (aborted) invokeImmediately = true else listeners += listener
        }
        if (invokeImmediately) listener()
        return AutoCloseable { synchronized(lock) { listeners.remove(listener) } }
    }

    fun abort() {
        val pending: List<() -> Unit>
        synchronized(lock) {
            if (aborted) return
            aborted = true
            pending = listeners.toList()
            listeners.clear()
        }
        pending.forEach { listener -> runCatching { listener() } }
    }
}

/**
 * 非流式调用的结果。memory 模块等后台任务用 [completeText] 拿完整文本,
 * 不需要逐步消费增量事件。
 *
 * Phase 7: [toolCalls] 用于非流式场景的工具调用结果。
 *
 * v1.80 (M-OAI8): 新增 [reasoningContent] 字段,承载推理模型的推理内容。
 * 部分推理模型(o1/DeepSeek-R1 等)在非流式响应中可能只返回 reasoning_content
 * 而 content 为空,此时调用方需据此判断响应是否有效,避免误报"空文本"错误。
 */
data class ChatCompletion(
    val text: String,
    val finishReason: String? = null,
    val toolCalls: List<ToolCall>? = null,
    val reasoningContent: String? = null,
    /** v1.0.53 Phase 3: token 用量(prompt + completion + reasoning 合计)。null 表示上游未返回。 */
    val usageTokens: UsageTokens? = null,
    /** B5-03: thinking 签名(Anthropic / OpenAI reasoning item id)。 */
    val thinkingSignature: String? = null,
    /** B5-03: OpenAI Responses reasoning encrypted_content。 */
    val thinkingEncryptedContent: String? = null,
    /** 原生搜索返回的引用 URL。 */
    val citationUrls: List<String> = emptyList(),
)

/**
 * v1.0.53 Phase 3: token 用量明细(对齐 OpenAI usage 字段)。
 *
 * Provider 未返回 usage 时为 null,AgentTokenBudget 跳过累加(避免误判耗尽)。
 *
 * A5: 新增 [cachedTokens] — prompt 缓存 token。仅用于信息展示与成本估算,不计入 [total]
 * (保持既有 budget 语义不变:Anthropic 缓存 token 原本就不参与消耗累加)。
 *
 * 缓存读/写拆分:两者单价不同(写入通常更贵),混在一个字段里会让成本估算漏掉写入部分,
 * 因此显式分列缓存读 [cachedTokens] 与缓存写 [cacheWriteTokens]。
 */
data class UsageTokens(
    val promptTokens: Int = 0,
    val completionTokens: Int = 0,
    /** 推理 token(部分模型单独计入,如 OpenAI o1 的 completion_tokens_details.reasoning_tokens)。 */
    val reasoningTokens: Int = 0,
    /**
     * prompt 缓存**读取** token。
     *
     * 字段名沿用拆分前的 [cachedTokens] 以兼容既有调用点与持久化列,语义固定为「读」:
     *  - OpenAI `prompt_tokens_details.cached_tokens`
     *  - Gemini `usageMetadata.cachedContentTokenCount`
     *  - Anthropic `usage.cache_read_input_tokens`
     *
     * 仅展示与计价用,不参与 [total]。
     */
    val cachedTokens: Int = 0,
    /**
     * prompt 缓存**写入** token(Anthropic `usage.cache_creation_input_tokens`)。
     *
     * OpenAI / Gemini 没有独立的缓存写入计费项,恒为 0。
     * 缓存写入单价通常高于普通输入(Anthropic 5 分钟 TTL 为输入价的 1.25 倍),
     * 计价时必须单独计入,不能与 [cacheReadTokens] 混算。仅展示与计价用,不参与 [total]。
     */
    val cacheWriteTokens: Int = 0,
    /**
     * [promptTokens] 是否**包含**缓存部分——即该 provider 的 prompt 计价口径。
     *
     * 两家协议给的不是同一个东西,拿错会让计价算反:
     *  - OpenAI / Gemini:`prompt_tokens` / `promptTokenCount` **含**缓存命中部分
     *    ([cachedTokens] 是其子集)→ 默认 true,计价时要从 prompt 里减掉
     *  - Anthropic:`input_tokens` **就是**非缓存输入,缓存读/写分列在
     *    `cache_read_input_tokens` / `cache_creation_input_tokens` → 由 AnthropicProvider 置 false,
     *    计价时绝不能相减(否则缓存量大时普通输入会被夹到 0,输入费直接漏算)
     *
     * 仅影响计价,不改变 [promptTokens] / [total] 本身的取值口径。
     */
    val promptTokensIncludeCache: Boolean = true,
) {
    /** [cachedTokens] 的显式命名视图:缓存读取 token。 */
    val cacheReadTokens: Int get() = cachedTokens

    /** 缓存读 + 写合计(拆分前 [cachedTokens] 单个字段承载的就是这个和)。 */
    val cachedTokensTotal: Int get() = cachedTokens + cacheWriteTokens

    /** 总消耗 = prompt + completion(已含 reasoning,不重复加)。 */
    val total: Int get() = promptTokens + completionTokens
}

/**
 * Provider 抽象。每个具体厂商(OpenAI / Google / Anthropic)实现一份,
 * 负责把统一 [ChatRequest] 翻译成自家 HTTP API 调用并以 [Flow] 形式返回流式事件。
 */
interface Provider {
    val id: String
    val displayName: String

    /** 流式聊天。返回的 Flow 在收集时执行网络请求,完成或出错时关闭。 */
    fun streamChat(request: ChatRequest): Flow<ChatStreamEvent>

    /**
     * 非流式聊天。一次性返回完整结果,适用于 memory 编译、fact 抽取等后台任务。
     * 默认抛 [UnsupportedOperationException],由具体 Provider 按需实现。
     */
    suspend fun completeText(request: ChatRequest): ChatCompletion =
        throw UnsupportedOperationException("$displayName does not implement completeText")

    /**
     * 拉取上游模型列表。
     *
     * 各具体 Provider 调用上游 /models 接口返回可用模型,供 UI 编辑页"拉取上游模型"使用。
     * [config] 由调用方传入(可能含未保存的编辑值),实现按其解析 baseUrl/apiKey。
     * 默认返回空列表,表示该 Provider 未实现拉取(如自定义中转可走 OpenAI 兼容)。
     */
    suspend fun listModels(config: ProviderConfig): List<Model> = emptyList()

    /**
     * v1.0.8 (7.6): 模型健康检查 — 用真实 LLM 调用验证 apiKey / baseUrl / model 是否可用。
     *
     * 实现:向 [model] 发送一条 "Reply exactly OK." 的 user 消息,
     *  15s 超时内若拿到非空响应即视为健康(返回 success=true)。
     *  适用于:
     *   - 设置页"测试"按钮:用户改完 apiKey/baseUrl 后一键验证连通性
     *   - 启动时自动检查默认 Provider 是否可用
     *
     *  与 [listModels] 的区别:
     *   - listModels 仅验证 /models 端点(轻量,但不保证 chat 接口可用)
     *   - healthCheck 验证完整 chat 链路(发真实消息,能检测出 model id 错误 / 余额不足等)
     *
     *  默认实现走 [completeText],具体 Provider 如需特殊处理可覆盖。
     *
     * @param model 待测试的模型(必填,决定请求的 model 字段)
     * @return [HealthCheckResult] 含 success 标志 + 失败时的提示消息
     */
    suspend fun healthCheck(model: Model): HealthCheckResult {
        return try {
            val result = withTimeoutOrNull(HEALTH_CHECK_TIMEOUT_MS) {
                val request = ChatRequest(
                    messages = listOf(
                        UIMessage(role = MessageRole.USER, content = "Reply exactly OK."),
                    ),
                    model = model,
                    // issue #3.2: 从 16 提到 256。
                    // 原值 16 对思维链模型(DeepSeek Flash / o 系列等)根本不够:
                    // 额度全被 reasoning 吃掉,content 为空 → 误判 empty response,
                    // 而实际聊天完全正常。用户看到「几乎所有模型测试都失败」即源于此。
                    maxTokens = 256,
                    // 后台任务模式:关思考,降延迟
                    mode = ChatRequestMode.UTILITY,
                )
                completeText(request)
            }
            when {
                result == null -> HealthCheckResult(
                    success = false,
                    message = "timeout (15s)",
                    error = ProviderError.Network("timeout", java.net.SocketTimeoutException()),
                )
                // issue #3.2: 有工具调用也算链路通 —— 说明模型服务正常响应了。
                // 旧逻辑还会把「只回 toolCalls 不回正文」判为失败,属误报。
                !result.toolCalls.isNullOrEmpty() ->
                    HealthCheckResult(success = true, message = result.text.take(80).ifBlank { "tool_calls ok" })
                // issue #3.2: 正文为空但思考链非空 → 也算通(思维链模型常态)。
                result.text.isBlank() && result.reasoningContent.isNullOrBlank() ->
                    HealthCheckResult(success = false, message = "empty response")
                result.text.isBlank() ->
                    HealthCheckResult(success = true, message = "reasoning ok")
                else -> HealthCheckResult(success = true, message = result.text.take(80))
            }
        } catch (t: Throwable) {
            if (t is kotlinx.coroutines.CancellationException) throw t
            // issue #3.2: 失败时必须给出可操作原因,不能只丢一句上游原文。
            // 用户反馈「提示 unexpected 但实际能用」——上游原文对排查毫无帮助。
            val error = (t as? ProviderException)?.providerError ?: ProviderError.from(t)
            HealthCheckResult(success = false, message = describeHealthCheckFailure(t), error = error)
        }
    }

    /** issue #3.2: 把健康检查异常翻译成用户能行动的原因。 */
    private fun describeHealthCheckFailure(t: Throwable): String {
        val raw = t.message?.take(120).orEmpty()
        val lower = raw.lowercase()
        val hint = when {
            "401" in lower || "unauthorized" in lower || "invalid api key" in lower ->
                "API Key 无效或已过期"
            "403" in lower || "forbidden" in lower -> "无访问权限(检查 Key 权限/地区限制)"
            "404" in lower || "model not found" in lower || "does not exist" in lower ->
                "模型不存在或 Base URL 路径错误"
            "429" in lower || "rate limit" in lower -> "触发限流,稍后重试"
            "insufficient" in lower || "quota" in lower || "balance" in lower -> "余额或额度不足"
            "timeout" in lower || "timed out" in lower -> "请求超时(15s),检查网络或 Base URL"
            "connect" in lower || "unable to resolve" in lower || "unknownhost" in lower ->
                "无法连接(检查网络 / Base URL / 代理)"
            "unexpected" in lower -> "上游返回了非预期格式(多为中转站兼容性问题,聊天可能仍可用)"
            raw.isBlank() -> "未知错误(${t::class.simpleName ?: "Throwable"})"
            else -> raw
        }
        return if (raw.isNotBlank() && hint != raw) "$hint — $raw" else hint
    }

    companion object {
        /** 健康检查超时时间(毫秒),15s 兼顾慢网络与用户体验。 */
        const val HEALTH_CHECK_TIMEOUT_MS: Long = 15_000L
    }
}

/**
 * v1.0.8 (7.6): 健康检查结果。
 *
 * @param success 是否通过(真实 LLM 调用拿到非空响应)
 * @param message 成功时为模型回复摘要(供 UI 展示);失败时为错误提示
 */
data class HealthCheckResult(
    val success: Boolean,
    val message: String?,
    val error: ProviderError? = null,
)
