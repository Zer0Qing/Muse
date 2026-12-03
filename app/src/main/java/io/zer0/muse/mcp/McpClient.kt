package io.zer0.muse.mcp

import io.zer0.common.AppJson
import io.zer0.common.Logger
import io.zer0.muse.runtime.classifyProcessExit
import io.zer0.muse.util.GlobalCoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.sse.EventSource
import okhttp3.sse.EventSourceListener
import okhttp3.sse.EventSources
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.resume

/**
 * Phase 9.5 (M3): MCP 协议数据类。
 *
 * 按 MCP 规范:
 * - 2024-11-05: https://spec.modelcontextprotocol.io/spec/2024-11-05/
 * - 2025-03-26: https://spec.modelcontextprotocol.io/spec/2025-03-26/
 *
 * JSON-RPC 2.0 协议:
 * - 请求: {jsonrpc:"2.0", id, method, params?}
 * - 响应: {jsonrpc:"2.0", id, result? | error?}
 * - 通知: {jsonrpc:"2.0", method, params?}(无 id)
 */

@Serializable
data class McpTool(
    val name: String,
    val description: String? = null,
    val inputSchema: JsonElement? = null,
)

@Serializable
data class McpToolCallResult(
    val content: List<JsonElement> = emptyList(),
    val isError: Boolean = false,
    /** MCP 2025-03-26 可选的结构化工具结果,部分 server 只在这里返回业务数据。 */
    val structuredContent: JsonElement? = null,
)

/**
 * Phase 11.1.2: MCP Resource(MCP 2025-03-26 spec § Resources)。
 *
 * Resource 是 server 暴露的被动资源(带 URI),由用户/客户端选择注入对话 context。
 * 与 Tool 的区别:Tool 是 LLM 主动调用,Resource 是用户被动选择。
 *
 * @param uri 资源唯一标识(如 file:///doc.md / db://schema/users)
 * @param name 资源名(用户可读)
 * @param description 描述(可选)
 * @param mimeType MIME 类型(可选,如 text/markdown / application/json)
 */
@Serializable
data class McpResource(
    val uri: String,
    val name: String? = null,
    val description: String? = null,
    val mimeType: String? = null,
)

/**
 * Phase 11.1.2: MCP Resource 内容(resources/read 响应)。
 *
 * @param uri 资源 URI
 * @param mimeType MIME 类型(可选)
 * @param text 文本内容(与 blob 二选一)
 * @param blob 二进制内容 base64 编码(与 text 二选一)
 */
@Serializable
data class McpResourceContent(
    val uri: String,
    val mimeType: String? = null,
    val text: String? = null,
    val blob: String? = null,
)

/**
 * Phase 11.1.2: MCP Prompt(MCP 2025-03-26 spec § Prompts)。
 *
 * Prompt 是 server 暴露的快捷指令模板,用户点击触发后返回一组 messages,
 * 作为新对话起点或插入当前对话。
 *
 * @param name prompt 唯一名(用作 prompts/get 的 key)
 * @param description 描述(可选)
 * @param arguments 参数列表(可选,用户填写后传入 prompts/get)
 */
@Serializable
data class McpPrompt(
    val name: String,
    val description: String? = null,
    val arguments: List<McpPromptArgument> = emptyList(),
)

/** Prompt 参数定义。 */
@Serializable
data class McpPromptArgument(
    val name: String,
    val description: String? = null,
    val required: Boolean = false,
)

/**
 * Phase 11.1.2: MCP Prompt 内容(prompts/get 响应)。
 *
 * @param description 描述(可选)
 * @param messages 消息列表(role + content),作为对话起点
 */
@Serializable
data class McpPromptResult(
    val description: String? = null,
    val messages: List<McpPromptMessage> = emptyList(),
)

/**
 * Prompt 消息(role + content)。
 *
 * @param role user / assistant / system
 * @param content 消息内容(JsonObject,可能为 {type:"text",text:"..."} 等多种形态)
 */
@Serializable
data class McpPromptMessage(
    val role: String,
    val content: JsonElement,
)

/**
 * 等待 SSE 首个 endpoint 事件。
 *
 * EventSource 失败时监听器会关闭 channel。直接调用 [ReceiveChannel.receive]
 * 会抛 ClosedReceiveChannelException,而“服务端断开”只是普通连接失败,不能让
 * MCP 后台协程把整个应用带崩。
 */
internal suspend fun awaitSseEndpoint(channel: ReceiveChannel<String>, timeoutMs: Long): String? = withTimeoutOrNull(timeoutMs) {
    channel.receiveCatching().getOrNull()
}

@Serializable
internal data class McpServerInfo(
    val name: String? = null,
    val version: String? = null,
)

/**
 * Phase 9.5 (M3): MCP Client。
 *
 * 职责:
 *  1. 建立 SSE / StreamableHTTP 连接,完成 initialize 握手
 *  2. 提供 [listTools] / [callTool] suspend API(对标 MCP tools/list、tools/call)
 *  3. 自动重连(指数退避:base * 2^attempt,上限 30s,达到 [McpServerConfig.maxReconnectAttempts] 转 FAILED)
 *  4. 暴露 [state] StateFlow 供 UI 观察连接状态
 *
 * 协议实现:
 *  - initialize 请求带 protocolVersion(2025-03-26 / 2024-11-05,server 自行选择兼容版本)
 *  - Initialized 通知在 initialize 响应后发送(MCP 要求的握手第二步)
 *  - tools/list 响应解析为 [McpTool] 列表
 *  - tools/call 请求带 name + arguments(JsonObject),响应解析为 [McpToolCallResult]
 *
 * 传输实现:
 *  - [SseTransport]: EventSource 接收 server→client 事件,POST 到 server 告知的 endpoint
 *  - [StreamableHttpTransport]: 单一 endpoint POST,响应可能是 JSON 或 SSE 流
 *
 * 线程模型:
 *  - 所有网络 IO 在 Dispatchers.IO
 *  - 状态变更通过 MutableStateFlow,线程安全
 *  - 请求-响应配对用 ConcurrentHashMap<id, Channel<JsonObject>>(支持并发请求)
 *
 * 独立编写(按 MCP 官方规范),Apache 2.0。
 */
class McpClient(
    private val config: McpServerConfig,
    client: OkHttpClient = McpClient.defaultClient,
    /** Phase 10.4: SettingsRepository 注入(OAuth 启用时用于 token 持久化;null 走静态 token)。 */
    private val settings: io.zer0.muse.data.SettingsRepository? = null,
    /** P1-A: 应用上下文（stdio 传输解析内置运行时路径用；其他传输可为 null）。 */
    private val appContext: android.content.Context? = null,
) : AutoCloseable {

    private val client: OkHttpClient = McpHttpSecurity.secureClient(client, config.url)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + GlobalCoroutineExceptionHandler)
    private val idCounter = AtomicLong(1)
    private val pendingRequests = ConcurrentHashMap<Long, Channel<JsonObject>>()

    private val _state = MutableStateFlow(McpConnectionState.DISCONNECTED)
    val state: StateFlow<McpConnectionState> = _state.asStateFlow()
    private val _serverCapabilities = MutableStateFlow<JsonObject?>(null)
    val serverCapabilities: StateFlow<JsonObject?> = _serverCapabilities.asStateFlow()
    private val _oauthStatus = MutableStateFlow(McpOAuthStatus.IDLE)
    val oauthStatus: StateFlow<McpOAuthStatus> = _oauthStatus.asStateFlow()

    private class SseAttempt {
        val endpoint = Channel<String>(capacity = 1)
        var receivedEndpoint = false
        var source: EventSource? = null
        var postUrl: String? = null
    }

    // 先登记连接再创建 EventSource，回调可能在 newEventSource 返回前抵达。
    private var sseAttempt: SseAttempt? = null

    /** P1-A: stdio 传输(本地子进程)。 */
    @Volatile
    private var stdioTransport: McpStdioTransport? = null

    /**
     * Streamable HTTP 会话 ID。
     *
     * MCP 2025-03-26 允许 server 在 initialize 响应的
     * `Mcp-Session-Id` 响应头中分配会话,后续 tools/list、tools/call 等请求必须
     * 原样带回该请求头。没有这个头时,很多 server 会让握手看似成功,但后续请求返回
     * 404/400,模型最终就拿不到任何 MCP 工具。
     */
    @Volatile
    private var streamableSessionId: String? = null

    /** initialize 协商出的 MCP 协议版本,后续 HTTP 请求按 server 选择的版本发送。 */
    @Volatile
    private var negotiatedProtocolVersion: String = PROTOCOL_VERSION

    /** server 终止会话后,下一次请求需要重新 initialize。 */
    @Volatile
    private var streamableSessionInvalidated = false

    /** Streamable HTTP 会话恢复互斥，避免并发请求重复 initialize。 */
    private val streamableSessionRecoveryMutex = Mutex()

    /** 每次真正更换 Streamable HTTP session 时递增，用于让并发请求复用同一轮恢复结果。 */
    private val streamableSessionGeneration = AtomicLong(0)

    /** 最近一次传输层失败摘要,只保存状态码/网络类别,不保存响应正文或凭证。 */
    @Volatile
    private var lastTransportFailure: String? = null

    @Volatile
    var lastConnectTimedOut: Boolean = false
        private set

    /** 服务端信息(initialize 响应里返回)。 */
    @Volatile
    private var serverInfo: McpServerInfo? = null

    /** 重连次数(成功连接后重置)。 */
    @Volatile
    private var reconnectAttempts = 0

    /** 是否已主动 close(区分主动关闭 vs 网络断开,主动 close 不触发重连)。 */
    @Volatile
    private var closed = false

    /** Phase 10.4: OAuth token 内存缓存(从 settings 加载,refresh 后更新)。 */
    @Volatile
    private var oauthToken: McpTokenInfo? = null

    /** 飞书 TAT 内存缓存(短期 token,真实凭证仍保存在 SettingsRepository 的加密 token key 中)。 */
    @Volatile
    private var feishuTenantToken: McpTokenInfo? = null

    private val feishuAuthEnabled: Boolean
        get() = config.feishuAuth.isConfigured() && settings != null

    private val feishuTenantTokenClient = McpFeishuTenantTokenClient()
    private val feishuRefreshMutex = Mutex()

    /** Phase 10.4: 当前 PKCE pair(startOAuthFlow 生成,completeOAuthFlow 消费)。 */
    @Volatile
    private var pendingPkce: McpOAuthFlow.PkcePair? = null
    private val oauthCompletionMutex = Mutex()
    private val oauthStoreMutex = Mutex()
    private val oauthRefreshMutex = Mutex()
    private val oauthGeneration = java.util.concurrent.atomic.AtomicLong()

    /** Sanitized reason the most recent OAuth attempt needs user action. */
    @Volatile
    var authFailure: String? = null
        private set

    /** Resource metadata URL advertised by the server's Bearer challenge, if present. */
    @Volatile
    var protectedResourceMetadataUrl: String? = null
        private set

    @Volatile
    var authorizationScopeHint: String? = null
        private set

    /** Phase 10.4: 是否启用 OAuth。 */
    private val oauthEnabled: Boolean get() = config.oauthConfig.enabled && settings != null

    /**
     * Phase 9.5 (P3-2): tools/list_changed 通知回调。
     *
     * 当 server 发出 `notifications/tools/list_changed`(MCP 2025-03-26 §Tools)时触发,
     * 由 [McpRegistry] 注入实现:重新拉取 tools/list 并重新注册到 ToolRegistry。
     *
     * 解耦设计:McpClient 不依赖 Registry,仅通过回调上抛事件,保持依赖方向单一。
     * 回调在 [handleNotification] 的 IO 协程上下文执行,实现方应避免长时间阻塞
     * (Registry 端会 launch 独立协程做实际拉取)。
     */
    @Volatile
    var onToolsListChanged: (() -> Unit)? = null

    /**
     * P2-24: 自动重连成功回调(仅在 RECONNECTING 后的重连成功时触发,首次连接不触发)。
     * Registry 据此同步连接状态并重新拉取工具(断开期间 server 工具集可能变化)。
     * 回调在连接协程上下文执行,实现方应避免长时间阻塞(Registry 端会 launch 独立协程)。
     */
    @Volatile
    var onReconnected: (() -> Unit)? = null

    /** B3-09: prompts/list_changed 通知回调(无缓存时仅作刷新信号)。 */
    @Volatile
    var onPromptsListChanged: (() -> Unit)? = null

    /** B3-09: resources/list_changed 通知回调(无缓存时仅作刷新信号)。 */
    @Volatile
    var onResourcesListChanged: (() -> Unit)? = null

    /**
     * 启动 MCP client。建立连接 + initialize 握手。
     * 失败则触发重连流程(若 [McpServerConfig.autoReconnect] 为 true)。
     */
    fun start() {
        // M-MCP4: synchronized 保护 check-then-launch,避免竞态导致重复连接
        synchronized(this) {
            if (closed) return
            if (_state.value != McpConnectionState.DISCONNECTED &&
                _state.value != McpConnectionState.FAILED &&
                _state.value != McpConnectionState.NEEDS_AUTH
            ) {
                return
            }
            reconnectAttempts = 0
            _state.value = McpConnectionState.CONNECTING
            scope.launch { connect() }
        }
    }

    /**
     * 同步建立连接 + initialize 握手。
     * 在 IO 协程里调用。失败触发 [scheduleReconnect]。
     *
     * Phase 10.4: OAuth 启用时,先确保 token 有效(加载/refresh);无 token 或 refresh 失败
     * 转 NEEDS_AUTH 状态(等 UI 调 [startOAuthFlow] 引导用户授权)。
     */
    /**
     * C-25: OAuth 回调 URI 日志脱敏 — 只留 scheme://host/path,丢弃 query
     * (query 含授权 code / state,整条入日志会泄漏授权码)。
     */
    private fun sanitizeRedirectUriForLog(uri: String): String = runCatching {
        val u = java.net.URI(uri)
        "${u.scheme}://${u.host}${u.rawPath ?: ""}"
    }.getOrElse { "(unparseable redirect uri)" }

    private suspend fun connect() {
        try {
            connectInternal()
        } catch (ce: kotlinx.coroutines.CancellationException) {
            throw ce
        } catch (_: Exception) {
            Logger.e(TAG, "[${config.name}] MCP 连接流程异常,已转入重连/失败状态")
            synchronized(this) {
                stopSseAttempt()
                scheduleReconnect()
            }
        }
    }

    private suspend fun connectInternal() {
        // 每次新建 Streamable HTTP 连接都必须从 initialize 重新取得会话 ID。
        streamableSessionId = null
        negotiatedProtocolVersion = PROTOCOL_VERSION
        streamableSessionInvalidated = false
        _serverCapabilities.value = null
        Logger.d(TAG, "[${config.name}] 连接中 transport=${config.transportType}")

        // Phase 10.4: OAuth 模式下先校验 token
        if (oauthEnabled && !ensureValidToken()) {
            Logger.w(TAG, "[${config.name}] OAuth token 无效或未授权,转 NEEDS_AUTH")
            synchronized(this) {
                if (!closed) _state.value = McpConnectionState.NEEDS_AUTH
            }
            return
        }
        if (config.feishuAuth.enabled && !ensureFeishuTenantToken()) {
            Logger.w(TAG, "[${config.name}] 飞书 TAT 获取失败,进入重连/失败状态")
            scheduleReconnect()
            return
        }

        val connected = when (config.transportType) {
            McpTransportType.SSE -> connectSse()
            McpTransportType.STREAMABLE_HTTP -> connectStreamableHttp()
            McpTransportType.STDIO -> connectStdio()
        }

        val wasReconnect = synchronized(this) {
            if (closed) return
            if (!connected || (config.transportType == McpTransportType.SSE && sseAttempt == null) ||
                _state.value != McpConnectionState.CONNECTING
            ) {
                stopSseAttempt()
                Logger.w(TAG, "[${config.name}] 连接失败")
                scheduleReconnect()
                return
            }
            val retrying = reconnectAttempts > 0
            reconnectAttempts = 0
            _state.value = McpConnectionState.CONNECTED
            Logger.i(TAG, "[${config.name}] 已连接,server=${serverInfo?.name}:${serverInfo?.version}")
            retrying
        }
        if (wasReconnect) {
            runCatching { onReconnected?.invoke() }
                .onFailure { Logger.w(TAG, "[${config.name}] onReconnected 回调异常") }
        }
    }

    // ── Phase 10.4: OAuth 2.1 PKCE ───────────────────────────────────────────

    /**
     * 确保 OAuth token 有效:加载缓存 → 检查过期 → refresh。
     * @return true 表示当前有有效 token;false 表示未授权 / refresh 失败(需重新授权)
     */
    internal suspend fun ensureValidToken(forceRefresh: Boolean = false): Boolean = oauthRefreshMutex.withLock {
        refreshTokenIfNeeded(forceRefresh)
    }

    private suspend fun refreshTokenIfNeeded(forceRefresh: Boolean): Boolean {
        if (!oauthEnabled) return true
        val generation = oauthGeneration.get()
        val token = oauthStoreMutex.withLock {
            if (generation != oauthGeneration.get()) return@withLock null
            if (oauthToken == null) oauthToken = settings?.getMcpToken(config.id)
            oauthToken
        } ?: return false
        if (!forceRefresh && token.isValid()) return generation == oauthGeneration.get()
        val refreshed = if (token.canRefresh()) {
            McpOAuthFlow.refreshAccessToken(config.oauthConfig, token.refreshToken)
        } else null
        return oauthStoreMutex.withLock {
            if (generation != oauthGeneration.get()) return@withLock false
            if (refreshed == null) settings?.clearMcpToken(config.id)
            else settings?.saveMcpToken(config.id, refreshed)
            oauthToken = refreshed
            refreshed != null
        }
    }

    /**
     * 确保飞书 tenant_access_token 有效。
     *
     * 与 MCP OAuth 分开处理:飞书 TAT 没有 refresh_token,过期后用 app_id +
     * app_secret 重新换取。短期 TAT 持久化到已有加密 token 存储,但永远不写日志。
     */
    private suspend fun ensureFeishuTenantToken(forceRefresh: Boolean = false): Boolean {
        if (!config.feishuAuth.enabled) return true
        if (!feishuAuthEnabled) {
            Logger.w(TAG, "[${config.name}] 飞书自动刷新已启用,但 App ID/App Secret 或 SettingsRepository 缺失")
            return false
        }
        return feishuRefreshMutex.withLock {
            if (feishuTenantToken == null) {
                feishuTenantToken = settings?.getMcpToken(config.id)
            }
            if (!forceRefresh && feishuTenantToken?.isUsableForFeishu() == true) return@withLock true

            val auth = config.feishuAuth
            val token = feishuTenantTokenClient.fetch(auth.appId, auth.appSecret)
                ?: return@withLock false
            feishuTenantToken = token
            settings?.saveMcpToken(config.id, token)
            Logger.i(TAG, "[${config.name}] 飞书 TAT 已刷新,有效期至 ${token.expiresAt}")
            true
        }
    }

    /** 飞书 token 剩余不足 30 分钟时刷新,避免多设备频繁换 token 互相失效。 */
    private fun McpTokenInfo.isUsableForFeishu(now: Long = System.currentTimeMillis()): Boolean =
        accessToken.isNotBlank() && (expiresAt == 0L || expiresAt > now + FEISHU_REFRESH_MARGIN_MS)

    /**
     * 构造请求头:静态 headers + authToken + OAuth Bearer(OAuth 优先级最高)。
     * OAuth token 由 [ensureValidToken] 预先刷新到 [oauthToken],此方法仅读取。
     */
    private fun resolvedAuthHeaders(): Map<String, String> {
        val headers = config.resolvedHeaders().toMutableMap()
        oauthToken?.takeIf { it.accessToken.isNotBlank() }?.let { token ->
            headers.keys.removeAll { it.equals("Authorization", ignoreCase = true) }
            headers["Authorization"] = "Bearer ${token.accessToken}"
        }
        feishuTenantToken?.takeIf { it.accessToken.isNotBlank() }?.let { token ->
            headers.keys.removeAll { it.equals("X-Lark-MCP-TAT", ignoreCase = true) }
            headers["X-Lark-MCP-TAT"] = token.accessToken
        }
        return headers
    }

    /**
     * Phase 10.4: 启动 OAuth 授权流程(由 UI 调用)。
     *
     * @return 授权 URL(用 Intent.ACTION_VIEW 打开浏览器);null 表示 OAuth 未启用
     */
    fun startOAuthFlow(): String? {
        if (!oauthEnabled) return null
        oauthGeneration.incrementAndGet()
        authFailure = null
        _oauthStatus.value = McpOAuthStatus.LAUNCHING
        val pkce = McpOAuthFlow.generatePkcePair()
        pendingPkce = pkce
        return McpOAuthFlow.buildAuthorizationUrl(config.oauthConfig, pkce)
    }

    /**
     * Phase 10.4: 完成 OAuth 授权流程(浏览器回调后调用)。
     *
     * @param redirectUri 回调 URI(含 code + state 参数)
     * @return true 成功(token 已持久化,可调 [start] 重连);false 失败(state 不匹配 / 交换失败)
     */
    suspend fun completeOAuthFlow(redirectUri: String): Boolean = oauthCompletionMutex.withLock {
        val generation = oauthGeneration.get()
        val pkce = pendingPkce ?: run {
            Logger.w(TAG, "[${config.name}] completeOAuthFlow 但无 pending PKCE pair")
            return@withLock false
        }
        val parsed = McpOAuthFlow.parseRedirectCallback(redirectUri, config.oauthConfig.redirectUri)
        if (parsed == null) {
            // C-25: 回调 URI 含 code/state,整条入日志会泄漏授权码 — 只记 scheme://host/path
            Logger.w(TAG, "[${config.name}] OAuth 回调解析失败: ${sanitizeRedirectUriForLog(redirectUri)}")
            authFailure = "Authorization was cancelled or the callback was invalid"
            _oauthStatus.value = McpOAuthStatus.FAILED
            return@withLock false
        }
        val (code, state) = parsed
        if (state != pkce.state) {
            Logger.w(TAG, "[${config.name}] OAuth state 不匹配")
            return@withLock false
        }
        pendingPkce = null
        val token = McpOAuthFlow.exchangeCodeForToken(config.oauthConfig, code, pkce.verifier)
        oauthStoreMutex.withLock {
            if (generation != oauthGeneration.get()) return@withLock false
            if (token == null) {
                Logger.w(TAG, "[${config.name}] OAuth token 交换失败")
                authFailure = "Authorization could not be completed; try again"
                _oauthStatus.value = McpOAuthStatus.FAILED
                return@withLock false
            }
            settings?.saveMcpToken(config.id, token)
            oauthToken = token
            authFailure = null
            _oauthStatus.value = McpOAuthStatus.AUTHORIZED
            true
        }
    }

    /** Phase 10.4: 撤销 OAuth 授权(清 token + PKCE,转 NEEDS_AUTH)。 */
    suspend fun revokeOAuth() = oauthStoreMutex.withLock {
        oauthGeneration.incrementAndGet()
        pendingPkce = null
        settings?.clearMcpToken(config.id)
        oauthToken = null
        authFailure = null
        _oauthStatus.value = McpOAuthStatus.REQUIRED
        _state.value = McpConnectionState.NEEDS_AUTH
        Logger.i(TAG, "[${config.name}] OAuth 授权已撤销")
    }

    /** Phase 10.4: 是否需要 OAuth 授权(NEEDS_AUTH 状态 + OAuth 启用)。 */
    fun needsOAuth(): Boolean = oauthEnabled && _state.value == McpConnectionState.NEEDS_AUTH

    /** Match callbacks without exposing the verifier or retaining OAuth secrets in logs. */
    fun hasPendingOAuthState(state: String): Boolean = pendingPkce?.state == state

    /** Mark the matching browser denial/cancellation so the owning server can show recovery. */
    fun failOAuthCallback(state: String, reason: String) {
        if (!hasPendingOAuthState(state)) return
        pendingPkce = null
        authFailure = reason
        _oauthStatus.value = McpOAuthStatus.DENIED
        _state.value = McpConnectionState.NEEDS_AUTH
    }

    fun cancelOAuthFlow() {
        oauthGeneration.incrementAndGet()
        pendingPkce = null
        authFailure = "Authorization was cancelled; try again when ready"
        _oauthStatus.value = McpOAuthStatus.DENIED
        _state.value = McpConnectionState.NEEDS_AUTH
    }

    private fun markAuthorizationRequired() {
        authFailure = "Sign in to this MCP server to continue"
        _oauthStatus.value = McpOAuthStatus.REQUIRED
        _state.value = McpConnectionState.NEEDS_AUTH
    }

    private fun markAuthorizationRequired(wwwAuthenticate: String?) {
        protectedResourceMetadataUrl = wwwAuthenticate
            ?.let(McpDynamicRegistration::resourceMetadataUrlFromChallenge)
        authorizationScopeHint = wwwAuthenticate?.let(McpDynamicRegistration::scopeFromChallenge)
        markAuthorizationRequired()
    }

    // ── SSE 传输 ──────────────────────────────────────────────────────────────

    /**
     * SSE 传输连接(MCP 2024-11-05):
     *  1. EventSource 连到 [McpServerConfig.url],接收 server→client 事件
     *  2. 首个事件通常是 endpoint 事件(data: <POST endpoint URL>),
     *     告知 client 后续请求 POST 到哪个 URL
     *  3. initialize 请求通过 POST 发送,响应通过 SSE 事件返回
     */
    private suspend fun connectSse(): Boolean {
        val request = Request.Builder()
            .url(config.url.toHttpUrl())
            .header("Accept", "text/event-stream")
            .apply { resolvedAuthHeaders().forEach { (k, v) -> header(k, v) } }
            .get()
            .build()

        val attempt = SseAttempt()
        val listener = object : EventSourceListener() {

            override fun onEvent(eventSource: EventSource, id: String?, type: String?, data: String) {
                synchronized(this@McpClient) {
                    if (sseAttempt !== attempt) return
                    if (type == "endpoint" && !attempt.receivedEndpoint) {
                        attempt.receivedEndpoint = true
                        attempt.endpoint.trySend(data)
                    } else if (attempt.receivedEndpoint) {
                        handleSseEvent(attempt, data)
                    }
                }
            }

            override fun onClosed(eventSource: EventSource) = endSseAttempt(attempt, null)

            override fun onFailure(eventSource: EventSource, t: Throwable?, response: Response?) =
                endSseAttempt(attempt, response)
        }

        synchronized(this) {
            if (closed) return false
            stopSseAttempt()
            sseAttempt = attempt
            attempt.source = EventSources.createFactory(client).newEventSource(request, listener)
        }

        val endpoint = awaitSseEndpoint(attempt.endpoint, SSE_ENDPOINT_TIMEOUT_MS)?.let(::resolvePostUrl)
            ?: return false
        if (!isSameOrigin(endpoint, config.url)) {
            Logger.w(TAG, "[${config.name}] SSE endpoint 与 server 不同源,拒绝连接")
            return false
        }
        synchronized(this) {
            if (sseAttempt !== attempt) return false
            attempt.postUrl = endpoint
        }
        return sendInitialize()
    }

    private fun endSseAttempt(attempt: SseAttempt, response: Response?) = synchronized(this) {
        if (sseAttempt !== attempt) return@synchronized
        Logger.w(TAG, "[${config.name}] SSE 连接结束 (HTTP ${response?.code ?: "network"})")
        stopSseAttempt()
        if (response?.code == 401) markAuthorizationRequired(response.header("WWW-Authenticate"))
        // 握手期间由 connect 处理失败，避免同一次断线消耗两次重连预算。
        if (_state.value == McpConnectionState.CONNECTED) scheduleReconnect()
    }

    // 调用方持有生命周期锁；先解绑再取消，旧回调不能修改新连接。
    private fun stopSseAttempt() {
        val attempt = sseAttempt ?: return
        sseAttempt = null
        attempt.endpoint.close()
        pendingRequests.values.forEach { it.close() }
        attempt.source?.cancel()
    }

    /** SSE 事件处理:解析 JSON-RPC 消息,按 response / notification / server request 分发。 */
    private fun handleSseEvent(attempt: SseAttempt, data: String) {
        if (data.isBlank()) return
        val obj = runCatching {
            AppJson.decodeFromString(JsonObject.serializer(), data)
        }.getOrNull() ?: return

        val idEl = obj["id"]
        val methodEl = obj["method"]

        if (idEl == null) {
            // 无 id: notification(必须有 method)
            val method = (methodEl as? JsonPrimitive)?.content ?: return
            handleNotification(method)
            return
        }

        val id = (idEl as? JsonPrimitive)?.content?.toLongOrNull()
        if (id == null) {
            Logger.w(TAG, "[${config.name}] 收到无效 id 的消息")
            return
        }

        if (methodEl != null) {
            // 有 id 且有 method: server→client request(支持 ping,未知方法返回 MethodNotFound)
            val method = (methodEl as? JsonPrimitive)?.content
            handleServerRequest(id, method, attempt)
            return
        }

        // 有 id 无 method: response,匹配 pending channel
        val channel = pendingRequests.remove(id) ?: return
        channel.trySend(obj)
        channel.close()
    }

    /**
     * v1.0.47 P4 / Phase 9.5 (P3-2): 处理 server→client notification(无 id)。
     *
     * 支持的 notification(MCP 2025-03-26):
     *  - `notifications/tools/list_changed`: 工具列表变更,触发 [onToolsListChanged] 回调,
     *    由 Registry 重新拉取 tools/list 并重新注册。
     *  - `notifications/prompts/list_changed`: prompt 列表变更(记录日志,后续接入)。
     *  - `notifications/resources/list_changed`: 资源列表变更(记录日志,后续接入)。
     *  - `notifications/initialized`: 握手完成通知(忽略,client 主动发)。
     *  - `notifications/progress`: 长任务进度(记录日志)。
     *  - 其他: 记录日志。
     *
     * 回调安全:[onToolsListChanged] 调用包裹在 runCatching 中,避免 Registry 端异常
     * 影响后续 notification 处理(如 SSE 流中多个事件)。
     */
    private fun handleNotification(method: String) {
        Logger.i(TAG, "收到 notification: $method")
        when (method) {
            "notifications/tools/list_changed" -> {
                // 触发 Registry 重新拉取工具;回调内会 launch 独立协程,不阻塞此处
                runCatching { onToolsListChanged?.invoke() }
                    .onFailure { Logger.w(TAG, "[${config.name}] onToolsListChanged 回调异常") }
            }
            "notifications/prompts/list_changed" -> {
                runCatching { onPromptsListChanged?.invoke() }
                    .onFailure { Logger.w(TAG, "[${config.name}] onPromptsListChanged 回调异常") }
            }
            "notifications/resources/list_changed" -> {
                runCatching { onResourcesListChanged?.invoke() }
                    .onFailure { Logger.w(TAG, "[${config.name}] onResourcesListChanged 回调异常") }
            }
            "notifications/progress",
            -> {
                // 已记录日志,进度通知无本地缓存
            }
            "notifications/initialized" -> {
                // client 主动发出的握手通知,server 不应回发;忽略
            }
            else -> {
                Logger.d(TAG, "[${config.name}] 未处理的 notification: $method")
            }
        }
    }

    /** SSE 传输模式下的 POST 请求(initialize / tools/list / tools/call 等)。 */
    private suspend fun postSseRequest(
        jsonRpc: String,
        attempt: SseAttempt,
        retryOn401: Boolean = true,
    ): JsonObject? {
        val endpoint = synchronized(this) {
            if (sseAttempt !== attempt) return null
            attempt.postUrl
        } ?: return null
        if (config.feishuAuth.enabled && !ensureFeishuTenantToken()) return null
        val authHeaders = resolvedAuthHeaders()
        val request = Request.Builder()
            .url(endpoint.toHttpUrl())
            .header("Content-Type", "application/json")
            .header("Accept", "application/json, text/event-stream")
            .apply { authHeaders.forEach { (k, v) -> header(k, v) } }
            .post(jsonRpc.toRequestBody(JSON_MEDIA_TYPE))
            .build()

        // SSE 模式下,POST 请求通常返回 202(响应通过 SSE 事件回来)
        // 但有些 server 直接返回 JSON 响应(非标准但常见)
        return withContext(Dispatchers.IO) {
            try {
                client.newCall(request).execute().use { resp ->
                    // M-MCP2: 收到 401 时强制 refresh token 并重试一次
                    if (resp.code == 401 && retryOn401 && (oauthEnabled || feishuAuthEnabled)) {
                        Logger.w(TAG, "[${config.name}] POST 收到 401,尝试刷新认证凭证后重试")
                        val refreshed = if (oauthEnabled) {
                            ensureValidToken(forceRefresh = true)
                        } else {
                            ensureFeishuTenantToken(forceRefresh = true)
                        }
                        if (refreshed) {
                            return@withContext postSseRequest(jsonRpc, attempt, retryOn401 = false)
                        }
                        synchronized(this@McpClient) {
                            if (sseAttempt === attempt && oauthEnabled) markAuthorizationRequired()
                        }
                        return@withContext null
                    }
                    synchronized(this@McpClient) {
                        if (sseAttempt !== attempt) return@withContext null
                        if (resp.code == 401) markAuthorizationRequired(resp.header("WWW-Authenticate"))
                    }
                    if (resp.isSuccessful) {
                        val body = resp.body.string()
                        if (body.isNotBlank() && body.trimStart().startsWith("{")) {
                            runCatching { AppJson.decodeFromString(JsonObject.serializer(), body) }.getOrNull()
                        } else {
                            null // 202 Accepted,等 SSE 事件
                        }
                    } else {
                        lastTransportFailure = "MCP HTTP ${resp.code}"
                        null
                    }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: java.io.IOException) {
                // v1.113: 协程取消导致的 IOException("Canceled") 不应触发重连逻辑
                if (closed || e.message == "Canceled") {
                    Logger.d(TAG, "[${config.name}] POST 请求被取消,不重连")
                    return@withContext null
                }
                Logger.w(TAG, "[${config.name}] POST 请求网络异常")
                lastTransportFailure = "MCP network request failed"
                null
            }
        }
    }

    /** 解析 SSE endpoint 事件 data(可能是相对路径,如 /messages?session_id=xxx)。 */
    private fun resolvePostUrl(data: String): String {
        val trimmed = data.trim()
        return runCatching {
            if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) {
                trimmed
            } else {
                val base = config.url.toHttpUrl()
                base.resolve(trimmed)?.toString() ?: trimmed
            }
        }.getOrDefault(trimmed)
    }

    /** M-MCP1: 校验两个 URL 是否同源(scheme + host + port 一致)。 */
    private fun isSameOrigin(url1: String, url2: String): Boolean {
        return try {
            val u1 = url1.toHttpUrl()
            val u2 = url2.toHttpUrl()
            u1.scheme == u2.scheme && u1.host == u2.host && u1.port == u2.port
        } catch (e: Exception) {
            false
        }
    }

    // ── StreamableHTTP 传输 ───────────────────────────────────────────────────

    /**
     * StreamableHTTP 传输连接(MCP 2025-03-26):
     *  1. POST initialize 到 [McpServerConfig.url],Accept: application/json, text/event-stream
     *  2. 响应可能是单个 JSON(非流式)或 SSE 流(流式)
     *  3. 解析响应,完成握手
     *
     * 与 SSE 不同,StreamableHTTP 无需保持长连接 — 每个请求独立 POST。
     * 若 server 返回 SSE,则在 SSE 流结束前保持连接。
     */
    private suspend fun connectStreamableHttp(): Boolean {
        return sendInitialize()
    }

    /**
     * StreamableHTTP 请求:POST JSON-RPC,响应可能是 JSON 或 SSE。
     * 解析响应,返回 JsonObject(单次响应)或从 SSE 流聚合最后一个事件。
     */
    private suspend fun postStreamableRequest(jsonRpc: String, retryOn401: Boolean = true): JsonObject? {
        if (config.feishuAuth.enabled && !ensureFeishuTenantToken()) return null
        val authHeaders = resolvedAuthHeaders()
        val requestSessionId = streamableSessionId
        val request = Request.Builder()
            .url(config.url.toHttpUrl())
            .header("Content-Type", "application/json")
            .header("Accept", "application/json, text/event-stream")
            .header("MCP-Protocol-Version", negotiatedProtocolVersion)
            .apply {
                requestSessionId?.let { header("Mcp-Session-Id", it) }
            }
            .apply { authHeaders.forEach { (k, v) -> header(k, v) } }
            .post(jsonRpc.toRequestBody(JSON_MEDIA_TYPE))
            .build()

        val requestId = runCatching {
            val rpc = AppJson.decodeFromString(JsonObject.serializer(), jsonRpc)
            (rpc["id"] as? JsonPrimitive)?.content?.toLongOrNull()
        }.getOrNull()
        val requestMethod = runCatching {
            val rpc = AppJson.decodeFromString(JsonObject.serializer(), jsonRpc)
            (rpc["method"] as? JsonPrimitive)?.content
        }.getOrNull()
        val response = executeStreamableRequest(request, requestId)
        if (requestMethod == "initialize" && response.timedOut) lastConnectTimedOut = true
        return handleStreamableResponse(jsonRpc, retryOn401, requestSessionId, response)
    }

    private suspend fun handleStreamableResponse(
        jsonRpc: String,
        retryOn401: Boolean,
        requestSessionId: String?,
        response: StreamableHttpResponse,
    ): JsonObject? {
        if (response.code == 401 && retryOn401 && (oauthEnabled || feishuAuthEnabled)) {
            Logger.w(TAG, "[${config.name}] StreamableHTTP 收到 401,尝试刷新认证凭证后重试")
            val refreshed = if (oauthEnabled) {
                ensureValidToken(forceRefresh = true)
            } else {
                ensureFeishuTenantToken(forceRefresh = true)
            }
            if (refreshed) return postStreamableRequest(jsonRpc, retryOn401 = false)
            if (oauthEnabled) markAuthorizationRequired()
            return null
        }
        if (response.code == 401) markAuthorizationRequired(response.wwwAuthenticate)
        if (response.code !in 200..299) return handleFailedStreamableResponse(response, requestSessionId)
        updateStreamableSession(response.sessionId)
        return response.message
    }

    private fun handleFailedStreamableResponse(response: StreamableHttpResponse, requestSessionId: String?): JsonObject? {
        lastTransportFailure = if (response.code > 0) "MCP HTTP ${response.code}" else "MCP network request failed"
        if (response.code == 404 && requestSessionId != null && streamableSessionId == requestSessionId) {
            streamableSessionInvalidated = true
            streamableSessionId = null
        }
        if (response.code > 0) Logger.w(TAG, "[${config.name}] StreamableHTTP HTTP ${response.code}")
        return null
    }

    private fun updateStreamableSession(sessionIdValue: String?) {
        sessionIdValue?.takeIf(String::isNotBlank)?.let { sessionId ->
            if (streamableSessionId != sessionId) streamableSessionGeneration.incrementAndGet()
            streamableSessionId = sessionId
            Logger.d(TAG, "[${config.name}] StreamableHTTP session established (length=${sessionId.length})")
        }
    }

    private data class StreamableHttpResponse(
        val code: Int,
        val timedOut: Boolean = false,
        val wwwAuthenticate: String? = null,
        val sessionId: String? = null,
        val message: JsonObject? = null,
    )

    /** Execute blocking socket reads on OkHttp's dispatcher and cancel the call with the coroutine. */
    private suspend fun executeStreamableRequest(request: Request, expectedId: Long?): StreamableHttpResponse =
        suspendCancellableCoroutine { continuation ->
            val call = client.newCall(request)
            call.timeout().timeout(config.requestTimeoutMs, TimeUnit.MILLISECONDS)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    lastTransportFailure = "MCP network request failed"
                    if (continuation.isActive) {
                        val timeoutFailure = e is java.io.InterruptedIOException && e.message.orEmpty().contains("timeout", true)
                        continuation.resume(StreamableHttpResponse(0, timedOut = timeoutFailure))
                    }
                }

                override fun onResponse(call: Call, response: Response) {
                    val parsed = runCatching {
                        response.use { resp ->
                            if (!resp.isSuccessful) {
                                StreamableHttpResponse(resp.code, wwwAuthenticate = resp.header("WWW-Authenticate"))
                            } else {
                                val message = when {
                                    resp.header("Content-Type").orEmpty().contains("text/event-stream") ->
                                        resp.body.source().let { source -> parseSseResponse(source, expectedId) }
                                    else -> readBoundedJson(resp.body.source(), expectedId)
                                }
                                StreamableHttpResponse(
                                    code = resp.code,
                                    sessionId = resp.header("Mcp-Session-Id"),
                                    message = message,
                                )
                            }
                        }
                    }.getOrElse {
                        lastTransportFailure = "MCP network request failed"
                        StreamableHttpResponse(0)
                    }
                    if (continuation.isActive) continuation.resume(parsed)
                }
            })
        }

    private fun readBoundedJson(source: okio.BufferedSource, expectedId: Long?): JsonObject? {
        val buffer = okio.Buffer()
        var remaining = MAX_STREAMABLE_BODY_BYTES.toLong()
        while (remaining > 0) {
            val read = source.read(buffer, minOf(8_192L, remaining))
            if (read == -1L) break
            remaining -= read
        }
        if (source.request(1L)) return null
        val json = runCatching { AppJson.decodeFromString(JsonObject.serializer(), buffer.readUtf8()) }.getOrNull()
            ?: return null
        return json.takeIf { responseMatchesId(it, expectedId) }
    }

    private fun responseMatchesId(message: JsonObject, expectedId: Long?): Boolean {
        val actual = (message["id"] as? JsonPrimitive)?.content?.toLongOrNull()
        return expectedId == null || actual == expectedId
    }

    /** Read and dispatch SSE events until this request's matching JSON-RPC response arrives. */
    private fun parseSseResponse(source: okio.BufferedSource, expectedId: Long?): JsonObject? {
        val data = StringBuilder()
        var eventTooLarge = false
        while (!source.exhausted()) {
            val line = runCatching { source.readUtf8LineStrict(MAX_STREAMABLE_EVENT_BYTES.toLong()) }
                .getOrNull() ?: break
            when {
                line.startsWith("data:") -> {
                    val chunk = line.removePrefix("data:").trim()
                    if (data.length + chunk.length > MAX_STREAMABLE_EVENT_BYTES) {
                        data.clear()
                        eventTooLarge = true
                    } else if (!eventTooLarge) {
                        if (data.isNotEmpty()) data.append('\n')
                        data.append(chunk)
                    }
                }
                line.isBlank() -> {
                    if (!eventTooLarge && data.isNotEmpty()) {
                        processStreamableSseEvent(data.toString(), expectedId)?.let { return it }
                    }
                    data.clear()
                    eventTooLarge = false
                }
            }
        }
        if (!eventTooLarge && data.isNotEmpty()) return processStreamableSseEvent(data.toString(), expectedId)
        return null
    }

    private fun processStreamableSseEvent(text: String, expectedId: Long?): JsonObject? {
        val json = runCatching { AppJson.decodeFromString(JsonObject.serializer(), text) }.getOrNull() ?: return null
        val idElement = json["id"]
        val methodElement = json["method"]
        when {
            idElement == null && methodElement != null -> {
                val method = (methodElement as? JsonPrimitive)?.content ?: return null
                handleNotification(method)
            }
            idElement != null && methodElement != null -> {
                val method = (methodElement as? JsonPrimitive)?.content
                val requestId = (idElement as? JsonPrimitive)?.content?.toLongOrNull()
                if (requestId != null) handleServerRequest(requestId, method)
            }
            responseMatchesId(json, expectedId) -> return json
        }
        return null
    }

    // ── JSON-RPC 请求 ─────────────────────────────────────────────────────────

    /** 发送 initialize 请求 + initialized 通知,完成握手。 */
    /**
     * P1-A: stdio 传输连接 — 启动本地 MCP server 子进程并完成 initialize 握手。
     */
    private suspend fun connectStdio(): Boolean {
        val ctx = appContext ?: run {
            Logger.w(TAG, "[${config.name}] stdio 连接缺少应用上下文")
            return false
        }
        stdioTransport?.stop()
        val transport = McpStdioTransport(
            config = config,
            context = ctx,
            scope = scope,
            onMessage = { json -> handleStdioMessage(json) },
            onExit = { code -> handleStdioExit(code) },
        )
        return if (transport.start()) {
            stdioTransport = transport
            sendInitialize()
        } else {
            false
        }
    }

    /**
     * P1-A: stdio 消息分流。
     *  - 有 id 且有 method → server→client 请求（回包走 sendResponse）
     *  - 有 id → 请求响应（投递到 pendingRequests）
     *  - 无 id → 通知（走 [handleNotification]）
     */
    private fun handleStdioMessage(json: JsonObject) {
        val id = (json["id"] as? JsonPrimitive)?.contentOrNull?.toLongOrNull()
        val method = (json["method"] as? JsonPrimitive)?.contentOrNull
        when {
            id != null && method != null -> handleServerRequest(id, method)
            id != null -> pendingRequests[id]?.trySend(json)
            method != null -> {
                handleNotification(method)
            }
        }
    }

    /**
     * P1-A: stdio 进程退出 — 非主动关闭时走重连。
     *
     * 日志按"退出时是否已经连上过"分类：**从没连上**说明命令本身起不来
     * （命令不存在、依赖缺失、权限被拒），这种重试没意义，该去修环境；
     * **连上过之后掉线**才是运行期故障。以前两种在日志里都是同一句
     * `stdio 进程退出: code=N`，排查时根本分不开。
     * 重连决策不在这里改（MCP 已有自己的预算与状态机），只补可读原因。
     */
    private fun handleStdioExit(code: Int) {
        val kind = classifyProcessExit(
            exitCode = code,
            everReady = _state.value == McpConnectionState.CONNECTED,
            userRequestedStop = closed,
        )
        Logger.w(TAG, "[${config.name}] stdio 进程退出: code=$code 原因=${kind.summary}")
        stdioTransport = null
        if (!closed) scheduleReconnect()
    }

    private suspend fun sendInitialize(allowSessionRecovery: Boolean = true): Boolean {
        lastConnectTimedOut = false
        val id = idCounter.getAndIncrement()
        val request = buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", id)
            put("method", "initialize")
            put(
                "params",
                buildJsonObject {
                    put("protocolVersion", PROTOCOL_VERSION)
                    // v1.0.47 P4: 声明 sampling 能力(允许 server 请求客户端 LLM)
                    put(
                        "capabilities",
                        buildJsonObject {
                            put("sampling", buildJsonObject {})
                            // v1.0.47 P4: 声明 roots 能力(允许 server 访问客户端文件系统根)
                            put(
                                "roots",
                                buildJsonObject {
                                    put("listChanged", true)
                                },
                            )
                        },
                    )
                    put(
                        "clientInfo",
                        buildJsonObject {
                            put("name", "muse")
                            put("version", "1.0.0")
                        },
                    )
                },
            )
        }
        val response = sendRequest(id, request, allowSessionRecovery = allowSessionRecovery) ?: return false
        logJsonRpcError("initialize", response)

        // 解析 serverInfo
        val result = response["result"] as? JsonObject
        _serverCapabilities.value = result?.get("capabilities") as? JsonObject
        // L-MCP3: 读取 server 返回的 protocolVersion 并记录
        val serverProtocolVersion = (result?.get("protocolVersion") as? JsonPrimitive)?.content
        if (serverProtocolVersion != null) {
            negotiatedProtocolVersion = serverProtocolVersion
            Logger.i(TAG, "[${config.name}] server protocolVersion=$serverProtocolVersion (client=${PROTOCOL_VERSION})")
        }
        serverInfo = result?.let {
            val info = it["serverInfo"] as? JsonObject
            McpServerInfo(
                name = (info?.get("name") as? JsonPrimitive)?.content,
                version = (info?.get("version") as? JsonPrimitive)?.content,
            )
        }

        // 仅有一个没有 error 的 JSON-RPC 外壳不代表握手成功;必须确认 result
        // 存在,否则后续 tools/list 会在“假 CONNECTED”状态下静默变成空工具集。
        if (response["error"] != null || result == null) return false
        // 发 initialized 通知(无 id)
        sendNotification("notifications/initialized")
        return true
    }

    /**
     * tools/list:列出 server 暴露的所有工具。
     * @return 工具列表;失败返回空列表
     */
    suspend fun listTools(): List<McpTool> = withContext(Dispatchers.IO) {
        listToolsOrNull() ?: emptyList()
    }

    /**
     * tools/list 的可空版本。
     *
     * 空列表是 MCP server 的合法结果,不能和 HTTP/JSON-RPC 失败混为一谈;
     * Registry 需要据此决定是否允许聊天继续等待工具注册。
     */
    suspend fun listToolsOrNull(): List<McpTool>? = withContext(Dispatchers.IO) {
        val items = listPaginated("tools/list", "tools", "name") ?: return@withContext null
        decodePageItems(items, McpTool.serializer())
    }

    private suspend fun listPaginated(method: String, field: String, identityField: String): List<JsonElement>? {
        if (_state.value != McpConnectionState.CONNECTED) return null
        val items = mutableListOf<JsonElement>()
        val requestedCursors = mutableSetOf<String>()
        var cursor: String? = null
        repeat(MAX_LIST_PAGES) {
            if (cursor != null && !requestedCursors.add(cursor)) return null
            val page = fetchListPage(method, field, cursor) ?: return null
            if (items.size + page.items.size > MAX_LIST_ITEMS) return null
            items.addAll(page.items)
            val next = page.nextCursor ?: return uniquePageItems(items, identityField)
            if (next in requestedCursors) return null
            cursor = next
        }
        return null
    }

    private data class McpListPage(val items: List<JsonElement>, val nextCursor: String?)

    private suspend fun fetchListPage(method: String, field: String, cursor: String?): McpListPage? {
        val id = idCounter.getAndIncrement()
        val request = buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", id)
            put("method", method)
            cursor?.let { put("params", buildJsonObject { put("cursor", it) }) }
        }
        val response = sendRequest(id, request) ?: return null
        logJsonRpcError(method, response)
        if (response["error"] != null) return null
        val result = response["result"] as? JsonObject ?: return null
        val items = result[field] as? JsonArray ?: return null
        val cursorElement = result["nextCursor"]
        if (cursorElement != null && cursorElement !is JsonNull && (cursorElement as? JsonPrimitive)?.isString != true) {
            return null
        }
        val nextCursor = (cursorElement as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank)
        return McpListPage(items, nextCursor)
    }

    private fun uniquePageItems(items: List<JsonElement>, identityField: String): List<JsonElement> {
        val unique = linkedMapOf<String, JsonElement>()
        items.forEachIndexed { index, item ->
            val key = ((item as? JsonObject)?.get(identityField) as? JsonPrimitive)?.contentOrNull ?: "#$index"
            unique.putIfAbsent(key, item)
        }
        return unique.values.toList()
    }

    private fun <T> decodePageItems(items: List<JsonElement>, serializer: kotlinx.serialization.KSerializer<T>): List<T>? = runCatching {
        AppJson.decodeFromString(
            kotlinx.serialization.builtins.ListSerializer(serializer),
            AppJson.encodeToString(JsonArray(items)),
        )
    }.getOrNull()

    /**
     * tools/call:调用指定工具。
     * @param name 工具名
     * @param arguments 参数(JsonObject)
     * @return 调用结果;失败返回 isError=true 的空结果
     */
    suspend fun callTool(name: String, arguments: JsonObject): McpToolCallResult = withContext(Dispatchers.IO) {
        if (_state.value != McpConnectionState.CONNECTED) {
            lastTransportFailure = "MCP client is not connected"
            return@withContext McpToolCallResult(
                isError = true,
                content = listOf(
                    buildJsonObject {
                        put("type", "text")
                        put("text", lastTransportFailure ?: "MCP client is not connected")
                    },
                ),
            )
        }
        lastTransportFailure = null
        val id = idCounter.getAndIncrement()
        val request = buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", id)
            put("method", "tools/call")
            put(
                "params",
                buildJsonObject {
                    put("name", name)
                    put("arguments", arguments)
                },
            )
        }
        val response = sendRequest(id, request) ?: return@withContext McpToolCallResult(
            isError = true,
            content = listOf(
                buildJsonObject {
                    put("type", "text")
                    put("text", lastTransportFailure ?: "MCP transport request failed")
                },
            ),
        )
        logJsonRpcError("tools/call", response)
        response["error"]?.let { error ->
            return@withContext McpToolCallResult(
                isError = true,
                content = listOf(
                    buildJsonObject {
                        put("type", "text")
                        put("text", "JSON-RPC error: $error")
                    },
                ),
            )
        }
        val result = response["result"] ?: return@withContext McpToolCallResult(
            isError = true,
            content = listOf(
                buildJsonObject {
                    put("type", "text")
                    put("text", "MCP response did not contain a result")
                },
            ),
        )
        val rawResultJson = AppJson.encodeToString(result)
        runCatching {
            AppJson.decodeFromString(McpToolCallResult.serializer(), rawResultJson)
        }.getOrElse { _ ->
            // v1.0.79 (D-2): 解析失败不再静默丢弃 — 保留原始 result JSON 作为错误详情回传,
            // 并记录日志。此前 getOrDefault(isError=true 空结果) 会把 server 的错误原因
            // 全部吞掉,模型拿不到失败原因无法自我纠正。
            Logger.w(TAG, "[${config.id}] tools/call 结果解析失败")
            McpToolCallResult(
                isError = true,
                content = listOf(
                    buildJsonObject {
                        put("type", "text")
                        put("text", "MCP server returned malformed result: $rawResultJson")
                    },
                ),
            )
        }
    }

    // ── Phase 11.1.2: resources / prompts ───────────────────────────────────

    /**
     * Phase 11.1.2: resources/list — 列出 server 暴露的所有资源。
     *
     * @return 资源列表;失败返回空列表
     */
    suspend fun listResources(): List<McpResource> = listResourcesOrNull() ?: emptyList()

    suspend fun listResourcesOrNull(): List<McpResource>? = withContext(Dispatchers.IO) {
        val items = listPaginated("resources/list", "resources", "uri") ?: return@withContext null
        decodePageItems(items, McpResource.serializer())
    }

    /**
     * Phase 11.1.2: resources/read — 读取指定资源内容。
     *
     * @param uri 资源 URI(resources/list 返回的 uri 字段)
     * @return 资源内容列表(可能多个,如目录资源返回多个文件);失败返回空列表
     */
    suspend fun readResource(uri: String): List<McpResourceContent> = readResourceOrNull(uri) ?: emptyList()

    suspend fun readResourceOrNull(uri: String): List<McpResourceContent>? = withContext(Dispatchers.IO) {
        if (_state.value != McpConnectionState.CONNECTED) return@withContext null
        val id = idCounter.getAndIncrement()
        val request = buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", id)
            put("method", "resources/read")
            put(
                "params",
                buildJsonObject {
                    put("uri", uri)
                },
            )
        }
        val response = sendRequest(id, request) ?: return@withContext null
        logJsonRpcError("resources/read", response)
        if (response["error"] != null) return@withContext null
        val result = response["result"] as? JsonObject ?: return@withContext null
        val contentsEl = result["contents"] ?: return@withContext null
        runCatching {
            AppJson.decodeFromString(
                kotlinx.serialization.builtins.ListSerializer(McpResourceContent.serializer()),
                AppJson.encodeToString(contentsEl),
            )
        }.getOrNull()
    }

    /**
     * Phase 11.1.2: prompts/list — 列出 server 暴露的所有 prompt 模板。
     *
     * @return prompt 列表;失败返回空列表
     */
    suspend fun listPrompts(): List<McpPrompt> = listPromptsOrNull() ?: emptyList()

    suspend fun listPromptsOrNull(): List<McpPrompt>? = withContext(Dispatchers.IO) {
        val items = listPaginated("prompts/list", "prompts", "name") ?: return@withContext null
        decodePageItems(items, McpPrompt.serializer())
    }

    /**
     * Phase 11.1.2: prompts/get — 获取指定 prompt 的消息内容。
     *
     * @param name prompt 名(prompts/list 返回的 name 字段)
     * @param arguments 参数(name→value),对应 [McpPrompt.arguments]
     * @return prompt 消息列表;失败返回空 messages
     */
    suspend fun getPrompt(name: String, arguments: Map<String, String> = emptyMap()): McpPromptResult =
        getPromptOrNull(name, arguments) ?: McpPromptResult()

    suspend fun getPromptOrNull(name: String, arguments: Map<String, String> = emptyMap()): McpPromptResult? = withContext(Dispatchers.IO) {
        if (_state.value != McpConnectionState.CONNECTED) {
            return@withContext null
        }
        val id = idCounter.getAndIncrement()
        val request = buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", id)
            put("method", "prompts/get")
            put(
                "params",
                buildJsonObject {
                    put("name", name)
                    if (arguments.isNotEmpty()) {
                        put(
                            "arguments",
                            buildJsonObject {
                                arguments.forEach { (k, v) -> put(k, v) }
                            },
                        )
                    }
                },
            )
        }
        val response = sendRequest(id, request) ?: return@withContext null
        logJsonRpcError("prompts/get", response)
        if (response["error"] != null) return@withContext null
        val result = response["result"] ?: return@withContext null
        runCatching {
            AppJson.decodeFromString(McpPromptResult.serializer(), AppJson.encodeToString(result))
        }.getOrNull()
    }

    /** M-MCP5: 记录 JSON-RPC error 响应(code + message),避免静默丢弃。 */
    private fun logJsonRpcError(context: String, response: JsonObject?) {
        val error = response?.get("error") as? JsonObject ?: return
        val code = (error["code"] as? JsonPrimitive)?.content
        Logger.w(TAG, "[${config.name}] $context JSON-RPC error: code=$code")
    }

    /**
     * B3-09: 处理 server→client request。
     * ping 返回空 result,未知方法返回 JSON-RPC MethodNotFound。
     */
    private fun handleServerRequest(id: Long, method: String?, attempt: SseAttempt? = null) {
        scope.launch {
            val response = if (method == "ping") {
                buildJsonObject {
                    put("jsonrpc", "2.0")
                    put("id", id)
                    put("result", buildJsonObject {})
                }
            } else {
                buildJsonObject {
                    put("jsonrpc", "2.0")
                    put("id", id)
                    put(
                        "error",
                        buildJsonObject {
                            put("code", -32601)
                            put("message", "Method not found")
                        },
                    )
                }
            }
            sendResponse(response, attempt)
        }
    }

    /** 发送 JSON-RPC 响应(用于 server→client request 的回包)。 */
    private suspend fun sendResponse(response: JsonObject, attempt: SseAttempt?) {
        val jsonStr = AppJson.encodeToString(response)
        when (config.transportType) {
            McpTransportType.STREAMABLE_HTTP -> postStreamableRequest(jsonStr)
            McpTransportType.SSE -> if (attempt != null) postSseRequest(jsonStr, attempt)
            McpTransportType.STDIO -> stdioTransport?.send(jsonStr)
        }
    }

    /**
     * 发送 JSON-RPC 请求,等待响应(带超时)。
     * SSE 模式:POST 后等 SSE 事件;StreamableHTTP:直接拿响应。
     */
    private suspend fun sendRequest(id: Long, request: JsonObject, allowSessionRecovery: Boolean = true): JsonObject? {
        val jsonStr = AppJson.encodeToString(request)
        val timeoutMs = config.requestTimeoutMs
        val sessionGenerationAtStart = if (config.transportType == McpTransportType.STREAMABLE_HTTP) {
            streamableSessionGeneration.get()
        } else {
            -1L
        }

        val outcome = sendTransportRequest(id, jsonStr, timeoutMs)
        val response = outcome.response

        if (!outcome.completed && (request["method"] as? JsonPrimitive)?.content == "initialize") {
            lastConnectTimedOut = true
        }

        if (
            response == null &&
            allowSessionRecovery &&
            config.transportType == McpTransportType.STREAMABLE_HTTP &&
            (
                streamableSessionInvalidated ||
                    streamableSessionGeneration.get() > sessionGenerationAtStart ||
                    streamableSessionRecoveryMutex.isLocked
                )
        ) {
            val recovered = streamableSessionRecoveryMutex.withLock {
                if (streamableSessionGeneration.get() > sessionGenerationAtStart) {
                    true
                } else if (streamableSessionInvalidated) {
                    streamableSessionInvalidated = false
                    Logger.i(TAG, "[${config.name}] MCP session 已失效,重新 initialize 后重试原请求")
                    sendInitialize(allowSessionRecovery = false)
                } else {
                    false
                }
            }
            if (recovered) {
                return sendRequest(id, request, allowSessionRecovery = false)
            }
        }
        return response
    }

    private data class RequestOutcome(val response: JsonObject?, val completed: Boolean)

    private suspend fun sendTransportRequest(id: Long, jsonStr: String, timeoutMs: Long): RequestOutcome =
        when (config.transportType) {
            McpTransportType.STREAMABLE_HTTP -> {
                withTimeoutOrNull(timeoutMs) { RequestOutcome(postStreamableRequest(jsonStr), completed = true) }
                    ?: RequestOutcome(response = null, completed = false)
            }
            McpTransportType.SSE -> sendSseTransportRequest(id, jsonStr, timeoutMs)
            McpTransportType.STDIO -> {
                // P1-A: 注册 pending channel -> 写 stdin -> 等 stdout 行响应
                val channel = Channel<JsonObject>(Channel.CONFLATED)
                pendingRequests[id] = channel
                try {
                    withTimeoutOrNull(timeoutMs) {
                        val response = if (stdioTransport?.send(jsonStr) == true) {
                            channel.receiveCatching().getOrNull()
                        } else {
                            null
                        }
                        RequestOutcome(response, completed = true)
                    }
                        ?: RequestOutcome(response = null, completed = false)
                } finally {
                    pendingRequests.remove(id)
                }
            }
        }

    private suspend fun sendSseTransportRequest(id: Long, jsonStr: String, timeoutMs: Long): RequestOutcome {
        val channel = Channel<JsonObject>(Channel.CONFLATED)
        val attempt = synchronized(this) {
            sseAttempt?.also { pendingRequests[id] = channel }
        } ?: return RequestOutcome(response = null, completed = true)
        try {
            return withTimeoutOrNull(timeoutMs) {
                val response = postSseRequest(jsonStr, attempt) ?: channel.receiveCatching().getOrNull()
                RequestOutcome(response, completed = true)
            } ?: RequestOutcome(response = null, completed = false)
        } finally {
            pendingRequests.remove(id)
        }
    }

    /** 发送 JSON-RPC 通知(无 id,无响应)。 */
    private suspend fun sendNotification(method: String) {
        val request = buildJsonObject {
            put("jsonrpc", "2.0")
            put("method", method)
        }
        val jsonStr = AppJson.encodeToString(request)
        when (config.transportType) {
            McpTransportType.STREAMABLE_HTTP -> postStreamableRequest(jsonStr)
            McpTransportType.SSE -> {
                val attempt = synchronized(this) { sseAttempt }
                if (attempt != null) postSseRequest(jsonStr, attempt)
            }
            McpTransportType.STDIO -> stdioTransport?.send(jsonStr)
        }
    }

    // ── 重连 ──────────────────────────────────────────────────────────────────

    /**
     * 指数退避重连:base * 2^attempt,上限 30s。
     * 达到 [McpServerConfig.maxReconnectAttempts] 转 FAILED 状态。
     */
    private fun scheduleReconnect() = synchronized(this) {
        if (closed || _state.value == McpConnectionState.NEEDS_AUTH ||
            _state.value == McpConnectionState.RECONNECTING || _state.value == McpConnectionState.FAILED
        ) return@synchronized
        if (!config.autoReconnect) {
            _state.value = McpConnectionState.FAILED
            return@synchronized
        }
        if (reconnectAttempts >= config.maxReconnectAttempts) {
            Logger.w(TAG, "[${config.name}] 超过最大重连次数 ${config.maxReconnectAttempts},转 FAILED")
            _state.value = McpConnectionState.FAILED
            return@synchronized
        }

        _state.value = McpConnectionState.RECONNECTING
        val delayMs = minOf(
            config.reconnectBaseMs * (1L shl reconnectAttempts),
            RECONNECT_MAX_DELAY_MS,
        )
        reconnectAttempts++
        Logger.d(TAG, "[${config.name}] 第 $reconnectAttempts 次重连,${delayMs}ms 后重试")

        scope.launch {
            delay(delayMs)
            synchronized(this@McpClient) {
                if (closed || _state.value != McpConnectionState.RECONNECTING) return@launch
                _state.value = McpConnectionState.CONNECTING
            }
            connect()
        }
        Unit
    }

    // ── 生命周期 ─────────────────────────────────────────────────────────────

    /** 主动关闭连接(不触发重连)。 */
    override fun close() {
        oauthGeneration.incrementAndGet()
        synchronized(this) {
            closed = true
            _state.value = McpConnectionState.DISCONNECTED
            stopSseAttempt()
        }
        stdioTransport?.stop()
        stdioTransport = null
        scope.cancel()
        pendingRequests.clear()
        streamableSessionId = null
        negotiatedProtocolVersion = PROTOCOL_VERSION
    }

    private companion object {
        const val TAG = "McpClient"
        const val PROTOCOL_VERSION = "2025-03-26"

        // L-MCP2: 超时/重连魔法数字提取为常量
        const val SSE_ENDPOINT_TIMEOUT_MS = 5_000L
        const val MAX_LIST_PAGES = 100
        const val MAX_LIST_ITEMS = 10_000
        const val MAX_STREAMABLE_BODY_BYTES = 4 * 1024 * 1024
        const val MAX_STREAMABLE_EVENT_BYTES = 1024 * 1024
        const val RECONNECT_MAX_DELAY_MS = 30_000L
        const val FEISHU_REFRESH_MARGIN_MS = 30 * 60 * 1000L
        val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        val defaultClient = io.zer0.ai.core.ProxyProvider.applyTo(OkHttpClient.Builder())
            .connectTimeout(15, TimeUnit.SECONDS)
            // v1.114 修复: SSE 长连接场景 readTimeout 60s 偏短(服务端长时间无数据会被误断),
            //   与 chat client 一致改为 120s
            .readTimeout(120, TimeUnit.SECONDS)
            // v1.114 修复: SSE 会话可能持续很久(MCP 工具调用 / 长推理),callTimeout 60s 会强制中断整个会话;
            //   0 表示无限制,由 readTimeout / pingInterval 控制活性
            .callTimeout(0, TimeUnit.SECONDS)
            .pingInterval(30, TimeUnit.SECONDS)
            .build()
    }
}
