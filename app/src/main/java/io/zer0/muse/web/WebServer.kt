package io.zer0.muse.web

import android.content.Context
import com.auth0.jwt.JWT
import com.auth0.jwt.algorithms.Algorithm
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.auth.AuthScheme
import io.ktor.http.auth.HttpAuthHeader
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.install
import io.ktor.server.auth.Authentication
import io.ktor.server.auth.UserIdPrincipal
import io.ktor.server.auth.authenticate
import io.ktor.server.auth.principal
import io.ktor.server.cio.CIO
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.request.receive
import io.ktor.server.request.receiveText
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.zer0.common.AppJson
import io.zer0.common.Logger
import io.zer0.common.ProcessWriteGate
import io.zer0.common.resultOf
import io.zer0.muse.BuildConfig
import io.zer0.muse.R
import io.zer0.muse.data.SettingsRepository
import io.zer0.muse.data.session.MuseDb
import io.zer0.muse.data.session.SessionRepository
import io.zer0.muse.notification.MuseNotificationManager
import io.zer0.muse.web.a2a.A2aAgentExtension
import io.zer0.muse.web.a2a.A2aConnection
import io.zer0.muse.web.a2a.A2aConnectionStore
import io.zer0.muse.web.a2a.A2aPhoneTask
import io.zer0.muse.web.a2a.A2aJsonRpc
import io.zer0.muse.web.a2a.A2aWorkflowResultResolver
import io.zer0.muse.web.a2a.A2aWorkflowRunService
import io.zer0.muse.web.a2a.A2aRpcEndpoint
import io.zer0.muse.web.a2a.A2aV1Wire
import io.zer0.muse.web.a2a.PHONE_TASK_EXTENSION
import io.zer0.muse.web.a2a.PhoneTaskState
import io.zer0.muse.web.a2a.PhoneTaskAccess
import io.zer0.muse.web.a2a.PhoneRoutineDecision
import io.zer0.muse.web.a2a.PhoneRoutinePreview
import io.zer0.muse.web.a2a.WorkflowResultPreview
import io.zer0.muse.web.a2a.WorkflowShareDecision
import io.zer0.muse.web.a2a.a2aIdentityDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import java.io.IOException
import java.security.MessageDigest
import java.util.Date
import java.util.concurrent.ConcurrentHashMap

/** 为消息渠道回调和 A2A 提供受控的连接入口。 */
@Suppress("LongParameterList")
class WebServer(
    private val settings: SettingsRepository,
    private val sessionRepo: SessionRepository,
    private val notificationManager: MuseNotificationManager,
    private val mdnsService: MdnsService,
    private val context: Context,
    private val chatService: io.zer0.ai.ChatService,
    private val assistantRepository: io.zer0.muse.data.assistant.AssistantRepository,
    private val channelManager: io.zer0.muse.channel.ChannelManager,
    database: MuseDb? = null,
    agentTasks: io.zer0.muse.data.agentbot.AgentBotRepository? = null,
    workspaceManager: io.zer0.muse.workspace.WorkspaceManager? = null,
    taskScheduler: io.zer0.muse.data.agentbot.BotTaskScheduler? = null,
    workflowsEnabled: () -> Boolean = { io.zer0.muse.feature.FeatureFlags.AGENT_BOT },
) {
    private val connectionStore = A2aConnectionStore.forApplication(context)

    @Volatile
    private var connectionSigningScope = ""

    internal val a2aConnections = combine(connectionStore.connections, settings.webServerConfigFlow) { connections, config ->
        val scope = a2aIdentityDigest(config.jwtSecret)
        connections.filter { it.signingScope == scope }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    internal val a2aPendingPhoneTasks = settings.webServerConfigFlow
        .map { a2aIdentityDigest(it.jwtSecret) }
        .distinctUntilChanged()
        .flatMapLatest(connectionStore.phoneTasks::pending)

    private val a2aHandler = io.zer0.muse.web.a2a.A2aHandler(
        chatService = chatService,
        sessionRepo = sessionRepo,
        assistantRepository = assistantRepository,
        database = database,
        appVersion = runCatching { context.packageManager.getPackageInfo(context.packageName, 0).versionName }
            .getOrNull()?.toString() ?: "1.0.0",
        isConnectionActive = { id -> connectionStore.isActive(id, connectionSigningScope) },
    )
    private val workflowResults = if (agentTasks != null && workspaceManager != null) {
        A2aWorkflowResultResolver(agentTasks, workspaceManager)
    } else {
        null
    }
    private val workflowRuns = if (agentTasks != null && taskScheduler != null) {
        A2aWorkflowRunService(agentTasks, taskScheduler, workflowsEnabled)
    } else {
        null
    }
    private val a2aEndpoint = A2aRpcEndpoint(
        a2aHandler, connectionStore.phoneTasks, supportsWorkflowResults = workflowResults != null, workflowRuns = workflowRuns,
    )

    internal val a2aLocalWorkflowRuns = workflowRuns?.observeLocalRuns() ?: flowOf(emptyList())

    internal suspend fun revokeA2aConnection(id: String) = a2aHandler.revokeConnection(id) {
        connectionStore.revoke(id)
        workflowRuns?.wakeScheduler()
    }

    internal suspend fun setA2aPhoneTaskAccess(
        id: String, enabled: Boolean, access: PhoneTaskAccess = PhoneTaskAccess.APP_LAUNCH,
    ): Boolean = a2aHandler.updateConnections {
        val changed = connectionStore.setPhoneTaskAccess(id, connectionSigningScope, enabled, access)
        if (changed && !enabled && access == PhoneTaskAccess.WORKFLOW_RUN) workflowRuns?.wakeScheduler()
        changed
    }

    internal suspend fun denyA2aPhoneTask(task: A2aPhoneTask): Boolean = a2aHandler.updateConnections {
        connectionStore.phoneTasks.settlePending(task.owner, connectionSigningScope, task.id, PhoneTaskState.DENIED) != null
    }

    internal suspend fun approveA2aPhoneTask(task: A2aPhoneTask, launch: (String) -> Boolean): Boolean? =
        a2aHandler.updateConnections {
            if (!isRunning.value || ProcessWriteGate.restoring) return@updateConnections null
            val generation = ProcessWriteGate.generation
            // Once the launch is claimed, finish its receipt even if Android backgrounds this page.
            withContext(NonCancellable) {
                connectionStore.phoneTasks.launch(task.owner, connectionSigningScope, task.id) { packageName ->
                    isRunning.value && !ProcessWriteGate.restoring && ProcessWriteGate.generation == generation && launch(packageName)
                }
            }
        }

    internal suspend fun previewA2aWorkflowResult(task: A2aPhoneTask): WorkflowResultPreview? {
        val request = task.shareRequest ?: return null
        val signingScope = connectionSigningScope
        if (!isRunning.value || !connectionStore.phoneTasks.isPendingShare(task, signingScope)) return null
        val preview = workflowResults?.preview(request) ?: return null
        return preview.takeIf { isRunning.value && connectionSigningScope == signingScope &&
            connectionStore.phoneTasks.isPendingShare(task, signingScope)
        }
    }

    internal suspend fun approveA2aWorkflowResult(
        task: A2aPhoneTask,
        preview: WorkflowResultPreview,
        isPhoneReady: () -> Boolean,
    ): WorkflowShareDecision = a2aHandler.updateConnections {
        val request = task.shareRequest ?: return@updateConnections WorkflowShareDecision.UNAVAILABLE
        val signingScope = connectionSigningScope
        val generation = ProcessWriteGate.generation
        if (!isRunning.value || ProcessWriteGate.restoring || !isPhoneReady() ||
            !connectionStore.phoneTasks.isPendingShare(task, signingScope)
        ) return@updateConnections WorkflowShareDecision.UNAVAILABLE
        val current = workflowResults?.preview(request)
        if (current != preview) return@updateConnections WorkflowShareDecision.CHANGED
        if (!isPhoneReady()) return@updateConnections WorkflowShareDecision.UNAVAILABLE
        val saved = withContext(NonCancellable) {
            connectionStore.phoneTasks.shareResult(task, signingScope, preview.result) {
                isRunning.value && connectionSigningScope == signingScope &&
                    !ProcessWriteGate.restoring && ProcessWriteGate.generation == generation
            }
        }
        if (saved) WorkflowShareDecision.SHARED else WorkflowShareDecision.UNAVAILABLE
    }

    internal suspend fun previewA2aWorkflowRun(task: A2aPhoneTask): PhoneRoutinePreview? {
        val workflow = workflowRuns ?: return null
        val signingScope = connectionSigningScope
        if (task.routineRequest == null || !isRunning.value || !connectionStore.phoneTasks.isPending(task, signingScope)) return null
        val input = connectionStore.phoneTasks.readRoutineInput(task) ?: return null
        val preview = workflow.preview(task, input) ?: return null
        return preview.takeIf { isRunning.value && connectionSigningScope == signingScope &&
            connectionStore.phoneTasks.isPending(task, signingScope)
        }
    }

    internal suspend fun approveA2aWorkflowRun(
        task: A2aPhoneTask, preview: PhoneRoutinePreview, isPhoneReady: () -> Boolean,
    ): PhoneRoutineDecision = a2aHandler.updateConnections {
        val workflow = workflowRuns ?: return@updateConnections PhoneRoutineDecision.UNAVAILABLE
        val signingScope = connectionSigningScope
        val generation = ProcessWriteGate.generation
        if (task.routineRequest == null || !isRunning.value || ProcessWriteGate.restoring || !isPhoneReady() ||
            !connectionStore.phoneTasks.isPending(task, signingScope)
        ) return@updateConnections PhoneRoutineDecision.UNAVAILABLE
        val input = connectionStore.phoneTasks.readRoutineInput(task) ?: return@updateConnections PhoneRoutineDecision.UNAVAILABLE
        val current = workflow.preview(task, input) ?: return@updateConnections PhoneRoutineDecision.CHANGED
        if (!preview.matches(current)) return@updateConnections PhoneRoutineDecision.CHANGED
        if (!isPhoneReady()) return@updateConnections PhoneRoutineDecision.UNAVAILABLE
        val started = withContext(NonCancellable) {
            connectionStore.phoneTasks.approveWorkflow(task, signingScope) {
                isRunning.value && connectionSigningScope == signingScope && !ProcessWriteGate.restoring &&
                    ProcessWriteGate.generation == generation && workflow.start(task, signingScope, current, generation)
            }
        }
        if (started == true) PhoneRoutineDecision.STARTED else PhoneRoutineDecision.UNAVAILABLE
    }

    @Volatile
    private var server: EmbeddedServer<*, *>? = null

    /** 串行化「保存配置 + 启停」，避免界面连续写配置时把服务反复重启、搞断已建立的连接。 */
    private val applyConfigMutex = Mutex()
    private val lifecycleMutex = Mutex()
    private val _isRunning = MutableStateFlow(false)
    val isRunning: StateFlow<Boolean> = _isRunning
    private val _lastError = MutableStateFlow<String?>(null)

    /** 最近一次启动失败的可诊断原因；成功启动后清除。 */
    val lastError: StateFlow<String?> = _lastError

    @Volatile
    private var currentPort: Int = 0

    @Volatile
    private var currentPassword: String = ""

    @Volatile
    private var currentPin: String = ""

    /** v2.x: 当前是否启用 HTTPS(决定鉴权 Cookie 的 secure 属性与状态展示)。 */
    @Volatile
    private var currentHttpsEnabled: Boolean = false

    /** v2.x: 当前 HTTPS 自签证书 SHA-256 指纹(仅 HTTPS 启用时有值)。 */
    @Volatile
    private var currentFingerprint: String? = null

    /** 启动时间戳(用于 /api/health 的 uptime 计算)。 */
    @Volatile
    private var startedAt: Long = 0L

    /**
     * 启动 Web 服务器。
     * @return true 启动成功,false 启动失败(端口占用 / 配置异常)
     */
    @Suppress("TooGenericExceptionCaught")
    suspend fun start(): Boolean = withContext(Dispatchers.IO) {
        try {
            lifecycleMutex.withLock {
                startLocked()
            }
        } catch (t: kotlin.coroutines.cancellation.CancellationException) {
            throw t
        } catch (t: Exception) {
            // 启动边界必须把端口占用、配置解码和引擎初始化错误统一落到可见状态，不能让 fire-and-forget 协程静默失败。
            recordStartFailure(t.message ?: "配置或引擎初始化失败", t)
            false
        }
    }

    /**
     * 保存配置并立即应用。
     *
     * 设置页原先只写入 DataStore，服务必须等到下次真正创建 Application 进程才会读取，
     * 容易出现“页面显示了地址，但 127.0.0.1 仍无法访问”的假运行状态。
     */
    suspend fun saveAndApplyConfig(config: WebServerConfig): Boolean = applyConfigMutex.withLock {
        val previous = settings.webServerConfigFlow.first()
        val loginChanged = previous.password != config.password || previous.pin != config.pin
        val applied = if (loginChanged) config.copy(jwtSecret = WebServerConfig.generateRandomJwtSecret()) else config
        val signingKeyChanged = previous.jwtSecret != applied.jwtSecret
        a2aHandler.updateConnections {
            // An older settings snapshot can contain the previous signing key.
            if (signingKeyChanged) connectionStore.revokeAll()
            settings.saveWebServerConfig(applied)
            if (signingKeyChanged) connectionSigningScope = a2aIdentityDigest(applied.jwtSecret)
            if (signingKeyChanged || !applied.enabled) workflowRuns?.wakeScheduler()
        }
        if (!config.enabled) {
            stop()
            return@withLock true
        }
        val bindingChanged = previous.enabled != config.enabled ||
            previous.port != config.port ||
            previous.allowLan != config.allowLan ||
            previous.httpsEnabled != config.httpsEnabled
        if (!bindingChanged && !signingKeyChanged && server != null) return@withLock true
        stop()
        check(start()) {
            "连接服务启动失败: ${lastError.value ?: "未知错误"}"
        }
        return@withLock true
    }

    private suspend fun startLocked(): Boolean {
        if (server != null) {
            Logger.w(TAG, "WebServer 已在运行中,跳过重复启动")
            return true
        }
        _lastError.value = null
        val config = settings.webServerConfigFlow.first()
        val port = config.port.coerceIn(MIN_PORT, MAX_PORT)
        var password = config.password
        // 首次启动: 生成随机密码并持久化,让用户在设置页可见
        if (password.isBlank()) {
            password = WebServerConfig.generateRandomPassword()
        }
        // P2-13: 首次启动生成 6 位 PIN,持久化后让用户在设置页可见
        var pin = config.pin
        if (pin.isBlank()) {
            pin = WebServerConfig.generateRandomPin()
        }
        // R-SEC-03: 独立 JWT 签名密钥,首次启动生成并持久化
        var jwtSecret = config.jwtSecret
        if (jwtSecret.isBlank()) {
            jwtSecret = WebServerConfig.generateRandomJwtSecret()
        }
        if (password != config.password || pin != config.pin || jwtSecret != config.jwtSecret) {
            settings.saveWebServerConfig(config.copy(password = password, pin = pin, jwtSecret = jwtSecret))
        }
        connectionSigningScope = a2aIdentityDigest(jwtSecret)

        // M11: startedAt 在 it.start() 之前赋值,避免 museRoutes 捕获到 0 导致 uptime 计算错误
        startedAt = System.currentTimeMillis()
        // M4: runCatching 改为 resultOf;M14: withContext(Dispatchers.IO) 保证配置读取不在主线程
        return resultOf {
            val bindHost = WebServer.bindHost(config.allowLan)
            val listenPort = port
            // v2.x: HTTPS — 启用时准备自签证书(首次生成,之后复用 filesDir 中的 keystore)
            val tls = if (config.httpsEnabled) {
                WebServerTls.loadOrCreate(context).also { material ->
                    Logger.i(TAG, "WebServer HTTPS 已启用,自签证书 SHA-256 指纹: ${material.fingerprint}")
                }
            } else {
                null
            }
            // KTOR-7298: Ktor 3.0.x 在 R8 混淆的 release 构建里,engine factory 的
            // ServiceLoader 探测会拿到多个候选,内部 single() 抛
            // `IllegalArgumentException: Array has more than one element`(issue #4),
            // WebServer 永远起不来。
            // 双保险:① 升级到 Ktor 3.1.3(官方修复 KTOR-7298);
            //         ② proguard-rules.pro 里 keep 住 ServiceLoader 相关类与 META-INF/services。
            val candidate = embeddedServer(
                CIO,
                configure = webServerEngineConfiguration(tls, bindHost, listenPort),
            ) {
                configureSecurity(jwtSecret)
                configureSerialization()
                configureStatusPages()
                configureLatencyStats()
                museRoutes(password, jwtSecret, pin, config.allowLan)
            }
            candidate.start(wait = false)
            server = candidate
            currentPort = port
            currentPassword = password
            currentPin = pin
            currentHttpsEnabled = config.httpsEnabled
            currentFingerprint = tls?.fingerprint
            _isRunning.value = true
            mdnsService.register(port)
            notificationManager.updateWebServerStatus(port, true)
            // H4: 不再明文输出密码/PIN,避免日志泄露敏感凭据
            Logger.i(TAG, "WebServer 已启动: $bindHost:$port (${if (config.httpsEnabled) "HTTPS" else "HTTP"})")
            true
        }.onError { msg, t ->
            recordStartFailure(t?.message?.takeIf { it.isNotBlank() } ?: msg, t)
        }.getOrNull() ?: false
    }

    private fun recordStartFailure(detail: String, throwable: Throwable?) {
        _lastError.value = detail
        Logger.e(TAG, "WebServer 启动失败: $detail", throwable)
        server = null
        _isRunning.value = false
        currentPort = 0
        currentPassword = ""
        currentPin = ""
        currentHttpsEnabled = false
        currentFingerprint = null
        startedAt = 0L
    }

    /** 停止 Web 服务器(幂等,未运行时无操作)。M13: 改为 suspend,阻塞的 it.stop() 切到 IO 线程。 */
    suspend fun stop() = withContext(Dispatchers.IO) {
        lifecycleMutex.withLock {
            stopLocked()
        }
    }

    private suspend fun stopLocked() {
        server?.let {
            // M5: runCatching 改为 resultOf;M13: it.stop() 是阻塞操作,用 withContext(Dispatchers.IO) 包裹
            resultOf { withContext(Dispatchers.IO) { it.stop(GRACE_PERIOD_MS, TIMEOUT_PERIOD_MS) } }
            server = null
        }
        if (_isRunning.value) {
            _isRunning.value = false
            mdnsService.unregister()
            notificationManager.updateWebServerStatus(currentPort, false)
            Logger.i(TAG, "WebServer 已停止")
        }
        currentPort = 0
        currentPassword = ""
        currentPin = ""
        currentHttpsEnabled = false
        currentFingerprint = null
        startedAt = 0L
    }

    /** 获取当前运行状态信息(供 UI 显示)。M9: password/pin 脱敏,仅返回布尔 + 脱敏字符串。 */
    fun status(): Status {
        return Status(
            isRunning = _isRunning.value,
            port = currentPort,
            hasPassword = currentPassword.isNotBlank(),
            hasPin = currentPin.isNotBlank(),
            passwordMasked = maskSecret(currentPassword),
            pinMasked = maskSecret(currentPin),
            startedAt = startedAt,
            lastError = _lastError.value,
            httpsEnabled = currentHttpsEnabled,
            fingerprint = currentFingerprint,
        )
    }

    /** 脱敏处理:保留前 2 位,其余用 * 替换。空串原样返回。 */
    private fun maskSecret(secret: String): String {
        if (secret.isBlank()) return ""
        if (secret.length <= 2) return "*".repeat(secret.length)
        return secret.take(2) + "*".repeat(secret.length - 2)
    }

    // ── Ktor 配置(Application 扩展函数) ──────────────────────────────────

    /**
     * JWT 鉴权配置。
     * P2-13: 通过 `authHeader` 自定义 token 提取,支持两种来源:
     *  1. `Authorization: Bearer <token>` 头(原有行为)
     *  2. `token` Cookie(PIN/密码登录后由浏览器自动携带)
     *  C-11: 已移除对 `?token=` query param 的读取 — 服务端 Web UI 完全基于 httpOnly Cookie,
     *  `?token=` 残留只会让 JWT 进入浏览器历史/访问日志/Referer,不再作任何兼容读取。
     *
     * 用 `bearer` + 手动 HMAC 校验，不用 ktor 的 `jwt()` provider（原因见
     * [installHostAuthProvider]）：后者取凭证时会去载被排除的 `com.auth0.jwk`，
     * 把本该 401 的请求变成 500，`/ws` 握手也跟着变成「连不上」。
     */
    private fun Application.configureSecurity(jwtSecret: String) {
        val algorithm = Algorithm.HMAC256(jwtSecret)
        val signingScope = a2aIdentityDigest(jwtSecret)
        install(Authentication) {
            installHostAuthProvider(
                providerName = AUTH_JWT_NAME,
                realm = REALM,
                algorithm = algorithm,
                cookieName = TOKEN_COOKIE_NAME,
                isAuthorized = { id -> isAuthorizedConnection(id, signingScope) },
            )
        }
    }

    /** JSON 序列化配置(复用 AppJson,忽略未知字段)。 */
    private fun Application.configureSerialization() {
        install(ContentNegotiation) {
            json(AppJson)
        }
    }

    /** 全局异常处理(返回 JSON 错误响应,避免 Ktor 默认纯文本)。 */
    private fun Application.configureStatusPages() {
        install(StatusPages) {
            exception<Throwable> { call, cause ->
                if (cause is kotlin.coroutines.cancellation.CancellationException) throw cause
                Logger.e(TAG, "WebServer 未捕获异常: ${cause.message}")
                call.respond(
                    HttpStatusCode.InternalServerError,
                    ErrorResponse("internal_error", cause.message ?: context.getString(R.string.webserver_unknown_error)),
                )
            }
        }
    }

    /**
     * v2.6.23(S4): 请求延迟统计 —— 诊断卡 p95 的数据源。
     *
     * 只计认证、渠道回调和 A2A 请求，避免无关探测稀释延迟统计。
     */
    private fun Application.configureLatencyStats() {
        val startKey = io.ktor.util.AttributeKey<Long>("web.request.start.ms")
        val plugin = io.ktor.server.application.createApplicationPlugin(name = "RequestLatencyStats") {
            onCall { call ->
                val uri = call.request.local.uri
                if (uri.startsWith("/api/") || uri.startsWith("/webhook/") || uri.startsWith("/a2a")) {
                    call.attributes.put(startKey, android.os.SystemClock.elapsedRealtime())
                }
            }
            onCallRespond { call, _ ->
                val start = call.attributes.getOrNull(startKey) ?: return@onCallRespond
                io.zer0.muse.diagnostics.WebHostLatencyStats.shared.record(
                    android.os.SystemClock.elapsedRealtime() - start,
                )
            }
        }
        install(plugin)
    }

    // ── 路由 ──────────────────────────────────────────────────────────────

    /**
     * 所有 API 路由定义。
     * P2-13: 新增 `POST /api/auth/pin-login`,接受 6 位 PIN,校验通过后签发 JWT,
     * 并通过 Cookie 下发,Web 端后续请求无需再带 PIN。
     */
    @Suppress("CyclomaticComplexMethod", "LongMethod")
    private fun Application.museRoutes(
        password: String,
        jwtSecret: String,
        pin: String,
        allowLan: Boolean,
    ) {
        val algorithm = Algorithm.HMAC256(jwtSecret)
        val verifier = JWT.require(algorithm).build()
        val signingScope = a2aIdentityDigest(jwtSecret)

        routing {
            installChannelWebhookRoutes(context, channelManager)

            // 健康检查(无需鉴权,用于 mDNS 客户端探测)
            // C-18: 开启局域网访问(bind 0.0.0.0)时收敛返回字段 — 版本号/运行时长属于精确指纹信息,
            //   同时可能被局域网内第三方探测,仅在本机/非 LAN 调试模式下返回;健康状态本身始终可用。
            get("/api/health") {
                // M11: 直接引用 this@WebServer.startedAt,避免局部变量在 start() 前捕获到 0
                val health = if (allowLan) {
                    HealthResponse(status = "ok")
                } else {
                    HealthResponse(
                        status = "ok",
                        version = BuildConfig.VERSION_NAME,
                        uptime = System.currentTimeMillis() - this@WebServer.startedAt,
                    )
                }
                call.respond(health)
            }

            post("/api/auth/logout") {
                val header = hostAuthHeader(call) as? HttpAuthHeader.Single
                val token = header?.takeIf { it.authScheme.equals(AuthScheme.Bearer, ignoreCase = true) }?.blob
                verifyHostToken(token, verifier)?.let { revokeA2aConnection(it.name) }
                call.expireTokenCookie()
                call.respond(LogoutResponse(loggedOut = true))
            }

            // 登录: 密码换 JWT
            post("/api/auth/login") {
                // H5: 速率限制 — 每 IP 每 30 秒最多 5 次失败尝试
                val clientIp = call.request.local.remoteHost
                if (!checkRateLimit(clientIp)) {
                    val remaining = getRateLimitRemainingSeconds(clientIp)
                    call.respond(
                        HttpStatusCode.TooManyRequests,
                        ErrorResponse("rate_limited", context.getString(R.string.webserver_rate_limited_remaining, remaining)),
                    )
                    return@post
                }
                val req = resultOf { call.receive<LoginRequest>() }
                    .onError { msg, _ ->
                        call.respond(
                            HttpStatusCode.BadRequest,
                            ErrorResponse("bad_request", context.getString(R.string.webserver_bad_request, msg)),
                        )
                    }.getOrNull()
                if (req == null) return@post
                if (!MessageDigest.isEqual(req.password.toByteArray(Charsets.UTF_8), password.toByteArray(Charsets.UTF_8))) {
                    recordFailedAttempt(clientIp)
                    call.respond(
                        HttpStatusCode.Unauthorized,
                        ErrorResponse("auth_failed", context.getString(R.string.webserver_auth_failed)),
                    )
                    return@post
                }
                clearAttempts(clientIp)
                call.respondToLogin(algorithm, signingScope, req.clientName)
            }

            // P2-13: PIN 登录 — 6 位 PIN 换 JWT,同时设置 Cookie
            post("/api/auth/pin-login") {
                // H5: 速率限制 — 每 IP 每 30 秒最多 5 次失败尝试
                val clientIp = call.request.local.remoteHost
                if (!checkRateLimit(clientIp)) {
                    val remaining = getRateLimitRemainingSeconds(clientIp)
                    call.respond(
                        HttpStatusCode.TooManyRequests,
                        ErrorResponse("rate_limited", context.getString(R.string.webserver_rate_limited_remaining, remaining)),
                    )
                    return@post
                }
                val req = resultOf { call.receive<PinLoginRequest>() }
                    .onError { msg, _ ->
                        call.respond(
                            HttpStatusCode.BadRequest,
                            ErrorResponse("bad_request", context.getString(R.string.webserver_bad_request, msg)),
                        )
                    }.getOrNull()
                if (req == null) return@post
                if (
                    !pin.matches(PIN_REGEX) ||
                    !MessageDigest.isEqual(
                        req.pin.toByteArray(Charsets.UTF_8),
                        pin.toByteArray(Charsets.UTF_8),
                    )
                ) {
                    recordFailedAttempt(clientIp)
                    call.respond(HttpStatusCode.Unauthorized, ErrorResponse("auth_failed", context.getString(R.string.webserver_pin_error)))
                    return@post
                }
                clearAttempts(clientIp)
                call.respondToLogin(algorithm, signingScope, req.clientName)
            }

            // ── v2.x: A2A 标准协议（Agent-to-Agent）──
            // Agent Card：公开元数据，不敏感，无需鉴权（外部 agent 发现用）。
            get(io.zer0.muse.web.a2a.AGENT_CARD_PATH) {
                val base = "${if (currentHttpsEnabled) "https" else "http"}://${call.request.local.localHost}:$currentPort"
                val card = a2aHandler.agentCard(base)
                if (call.a2aVersion() == "0.3") {
                    call.respond(card)
                } else {
                    val capabilities = card.capabilities.copy(extensions = listOf(A2aAgentExtension(
                        uri = PHONE_TASK_EXTENSION,
                        description = buildString {
                            append("Request an Android app launch")
                            if (workflowRuns?.isEnabled() == true) append(", a saved workflow run")
                            if (workflowResults != null) append(", or a workflow result including a named, reviewed file")
                            append(". Requests require approval on the phone.")
                        },
                    )))
                    call.respond(A2aV1Wire.standardAgentCard(card.copy(capabilities = capabilities)))
                }
            }
            // JSON-RPC 请求须验证调用方身份。
            authenticate(AUTH_JWT_NAME) {
                post(io.zer0.muse.web.a2a.A2A_PATH) {
                    val principal = call.principal<UserIdPrincipal>()
                    if (principal == null) {
                        call.respond(HttpStatusCode.Unauthorized)
                        return@post
                    }
                    val raw = runCatching { call.receiveText() }.getOrNull().orEmpty()
                    val extension = call.request.headers.getAll("A2A-Extensions").orEmpty()
                        .any { header -> header.split(',').any { it.trim() == PHONE_TASK_EXTENSION } }
                    val respond: suspend () -> Unit = {
                        val response = a2aEndpoint.handle(raw, principal.name, call.a2aVersion(), call.application, signingScope, extension)
                        if (!isAuthorizedConnection(principal.name, signingScope)) {
                            call.respond(HttpStatusCode.Unauthorized)
                        } else if (response == null) {
                            call.respond(HttpStatusCode.NoContent)
                        } else {
                            call.respondText(response.toString(), ContentType.Application.Json)
                        }
                    }
                    // Result retrieval and revocation share a lock through the response boundary.
                    if (extension && A2aJsonRpc.classify(raw).method in setOf("GetTask", "tasks/get")) {
                        a2aHandler.updateConnections(respond)
                    } else {
                        respond()
                    }
                }
            }
        }
    }

    /**
     * v2.x: 处理 A2A JSON-RPC 请求。
     *
     * 支持方法：SendMessage / GetTask / CancelTask。
     * 返回 JSON 字符串（直写响应，避免 Ktor 序列化器对 JsonElement 的额外处理）。
     */
    @Suppress("TooGenericExceptionCaught", "CyclomaticComplexMethod", "ReturnCount")
    private fun ApplicationCall.a2aVersion(): String? =
        request.headers["A2A-Version"] ?: request.queryParameters["A2A-Version"]

    private suspend fun isAuthorizedConnection(id: String, signingScope: String): Boolean =
        connectionSigningScope == signingScope && connectionStore.isActive(id, signingScope)

    private suspend fun ApplicationCall.respondToLogin(algorithm: Algorithm, signingScope: String, clientName: String?) {
        val connectedAt = System.currentTimeMillis()
        val expiresAt = (connectedAt + TOKEN_TTL_MS) / 1000L * 1000L
        val token = JWT.create()
            .withSubject(CLAIM_SUB_VALUE)
            .withJWTId(java.util.UUID.randomUUID().toString())
            .withIssuedAt(Date(connectedAt))
            .withExpiresAt(Date(expiresAt))
            .sign(algorithm)
        val name = clientName.orEmpty().take(256)
            .filterNot { it.isISOControl() || Character.getType(it) == Character.FORMAT.toInt() }
            .trim().take(64)
        val connection = A2aConnection(a2aIdentityDigest(token), signingScope, name, connectedAt, expiresAt)
        val registered = try {
            a2aHandler.updateConnections {
                if (connectionSigningScope == signingScope) connectionStore.register(connection) else null
            }
        } catch (error: IOException) {
            Logger.w(TAG, "Unable to save A2A connection: ${error.javaClass.simpleName}")
            null
        }
        if (registered == null) {
            respond(HttpStatusCode.ServiceUnavailable, ErrorResponse(
                "connection_store_unavailable",
                context.getString(R.string.a2a_connections_load_failed),
            ))
            return
        }
        if (!registered) {
            respond(HttpStatusCode.TooManyRequests, ErrorResponse("connection_limit", context.getString(R.string.a2a_connections_limit)))
            return
        }
        appendTokenCookie(token)
        respond(LoginResponse(token, TOKEN_TTL_MS / 1000, connection.shortId))
    }

    /**
     * C-29: 通过 httpOnly Cookie 下发 JWT(不进 query/URL,避免进浏览器历史/Referer/访问日志)。
     * v2.x: 启用 HTTPS 时置 secure=true(仅经 TLS 回传);否则保持 false(JWT 仅限局域网信任模型)。
     * A-10/C-11: Ktor 3 无独立 sameSite 参数,经 extensions 写入 `SameSite=Lax`,
     *   缓解 CSRF 场景下 Cookie 被跨站请求携带的风险(登录仅经浏览器同源请求)。
     */
    private fun ApplicationCall.appendTokenCookie(token: String) {
        response.cookies.append(
            name = TOKEN_COOKIE_NAME,
            value = token,
            maxAge = TOKEN_TTL_MS / 1000,
            path = "/",
            httpOnly = true,
            secure = currentHttpsEnabled,
            extensions = mapOf("SameSite" to "Lax"),
        )
    }

    /**
     * A-10: 退出登录时过期 `token` Cookie(Set-Cookie: token=; Max-Age=0; Path=/),
     * 因为该 Cookie httpOnly=true,浏览器 JS 无法读取/删除,必须由服务端下发过期指令。
     * SameSite 属性在过期 Cookie 上无实际意义,但保持与登录 Cookie 一致以防解析差异。
     */
    private fun ApplicationCall.expireTokenCookie() {
        response.cookies.append(
            name = TOKEN_COOKIE_NAME,
            value = "",
            maxAge = 0L,
            path = "/",
            httpOnly = true,
            secure = currentHttpsEnabled,
            extensions = mapOf("SameSite" to "Lax"),
        )
    }

    // ── DTO 数据类 ────────────────────────────────────────────────────────

    data class Status(
        val isRunning: Boolean,
        val port: Int,
        val hasPassword: Boolean,
        val hasPin: Boolean,
        val passwordMasked: String,
        val pinMasked: String,
        val startedAt: Long,
        val lastError: String? = null,
        /** v2.x: 当前是否以 HTTPS 运行。 */
        val httpsEnabled: Boolean = false,
        /** v2.x: HTTPS 自签证书 SHA-256 指纹(未启用 HTTPS 时为 null)。 */
        val fingerprint: String? = null,
    )

    @Serializable
    data class HealthResponse(val status: String, val version: String? = null, val uptime: Long? = null)

    @Serializable
    data class LoginRequest(val password: String, val clientName: String? = null)

    /** P2-13: PIN 登录请求体(6 位数字 PIN)。 */
    @Serializable
    data class PinLoginRequest(val pin: String, val clientName: String? = null)

    @Serializable
    data class LoginResponse(val token: String, val expiresIn: Long, val connectionId: String)

    /** A-10: 退出登录响应(前端据此确认 Cookie 已清除)。 */
    @Serializable
    data class LogoutResponse(val loggedOut: Boolean)

    @Serializable
    data class SessionDto(
        val id: String,
        val title: String,
        val createdAt: Long,
        val updatedAt: Long,
        val lastMessagePreview: String,
        val assistantId: String,
        val pinned: Boolean,
    )

    @Serializable
    data class MessageDto(
        val id: String,
        val role: String,
        val content: String,
        val reasoning: String?,
        val modelId: String?,
        val createdAt: Long,
    )

    @Serializable
    data class ProviderSummaryDto(
        val id: String,
        val name: String,
        val type: String,
        val modelCount: Int,
        val enabled: Boolean,
    )

    @Serializable
    data class SettingsSummary(
        val providers: List<ProviderSummaryDto>,
        val activeProviderId: String?,
        val selectedModelId: String?,
    )

    @Serializable
    data class ErrorResponse(val error: String, val message: String)

    companion object {
        private const val TAG = "WebServer"
        private const val LAN_BIND_HOST = "0.0.0.0"
        private const val LOCAL_BIND_HOST = "127.0.0.1"

        /** R-SEC-03: 默认仅本机,显式开启局域网访问后才绑定所有网卡。 */
        fun bindHost(allowLan: Boolean): String = if (allowLan) LAN_BIND_HOST else LOCAL_BIND_HOST
        private const val MIN_PORT = 1024
        private const val MAX_PORT = 65535
        private const val GRACE_PERIOD_MS = 1000L
        private const val TIMEOUT_PERIOD_MS = 2000L
        private const val AUTH_JWT_NAME = "auth-jwt"

        /** 消息图片落盘目录名,与 [io.zer0.muse.data.session.MessageImageStore] 的存储目录一致。 */
        private const val IMAGE_MEDIA_DIR = "muse_images"

        /** 语音存档目录名,与 [io.zer0.muse.ui.speech.VoiceMessageStore] 的存储目录一致。 */
        private const val VOICE_MEDIA_DIR = "voice_messages"

        /** 助手头像目录名,与 [io.zer0.muse.data.AvatarStorage] 的存储目录一致。 */
        private const val AVATAR_MEDIA_DIR = "avatar"
        private const val REALM = "muse-web"

        /** 与 [HOST_AUTH_SUBJECT] 同一个值：签发与校验必须一致。 */
        private const val CLAIM_SUB_VALUE = HOST_AUTH_SUBJECT
        private const val TOKEN_TTL_MS = 24L * 60 * 60 * 1000 // 24 小时

        // P2-13: Web 端 PIN 安全相关
        /** PIN/密码登录后下发的 Cookie 名,Web 端浏览器会自动携带。 */
        private const val TOKEN_COOKIE_NAME = HOST_AUTH_COOKIE

        /** 6 位数字 PIN 校验正则。 */
        private val PIN_REGEX = Regex("^\\d{6}$")

        // H5: 登录速率限制 — 每 IP 每 30 秒最多 5 次失败尝试,超限返回 429
        private const val RATE_LIMIT_WINDOW_MS = 30_000L
        private const val RATE_LIMIT_MAX_FAILURES = 5
        private val loginAttempts = ConcurrentHashMap<String, AttemptTracker>()

        /** 速率限制跟踪器:记录失败次数与首次尝试时间。 */
        private class AttemptTracker(var count: Int, var firstAttemptAt: Long)

        /** 检查是否超过速率限制(返回 true 表示允许请求)。 */
        private fun checkRateLimit(ip: String): Boolean {
            val now = System.currentTimeMillis()
            // 清理超过 30s 窗口的过期 entry,避免从未成功登录的 IP 永久堆积导致内存泄漏
            loginAttempts.entries.removeIf { (_, attempt) ->
                now - attempt.firstAttemptAt > RATE_LIMIT_WINDOW_MS
            }
            val tracker = loginAttempts[ip] ?: return true
            synchronized(tracker) {
                if (WebServerAuthPolicy.isWindowExpired(now, tracker.firstAttemptAt, RATE_LIMIT_WINDOW_MS)) {
                    tracker.count = 0
                    tracker.firstAttemptAt = now
                    return true
                }
                return !WebServerAuthPolicy.isRateLimited(
                    now,
                    tracker.firstAttemptAt,
                    tracker.count,
                    RATE_LIMIT_WINDOW_MS,
                    RATE_LIMIT_MAX_FAILURES,
                )
            }
        }

        /** 记录一次失败尝试。 */
        private fun recordFailedAttempt(ip: String) {
            val now = System.currentTimeMillis()
            val tracker = loginAttempts.getOrPut(ip) { AttemptTracker(0, now) }
            synchronized(tracker) {
                if (WebServerAuthPolicy.isWindowExpired(now, tracker.firstAttemptAt, RATE_LIMIT_WINDOW_MS)) {
                    tracker.count = 1
                    tracker.firstAttemptAt = now
                } else {
                    tracker.count++
                }
            }
        }

        /** 清除指定 IP 的失败记录(登录成功时调用)。 */
        private fun clearAttempts(ip: String) {
            loginAttempts.remove(ip)
        }

        /** 返回当前 IP 剩余的锁定秒数(未锁定返回 0)。 */
        private fun getRateLimitRemainingSeconds(ip: String): Long {
            val now = System.currentTimeMillis()
            val tracker = loginAttempts[ip] ?: return 0L
            synchronized(tracker) {
                return WebServerAuthPolicy.remainingSeconds(now, tracker.firstAttemptAt, RATE_LIMIT_WINDOW_MS)
            }
        }
    }
}
