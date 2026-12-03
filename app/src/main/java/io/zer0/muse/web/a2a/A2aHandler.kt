package io.zer0.muse.web.a2a

import io.zer0.ai.ChatService
import io.zer0.ai.core.MessageRole
import io.zer0.ai.core.UIMessage
import io.zer0.common.AppJson
import io.zer0.common.Logger
import io.zer0.common.ProcessWriteGate
import io.zer0.muse.data.assistant.AssistantRepository
import io.zer0.muse.data.session.MuseDb
import io.zer0.muse.data.session.SessionRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * A2A 协议处理器 —— 把 Muse 的对话能力映射到标准 A2A JSON-RPC 方法。
 *
 * 执行模型：无 UI、无工具的请求-响应文本补全。A2A 每个 context 映射到 handler-owned Agent 会话，
 * 使用 ChatService.completeText + 专用消息历史；不会切换或读取用户当前聊天状态，也不会执行设备工具。
 * taskId/contextId 由外部协议管理，CancelTask 只取消本 handler 登记的请求协程。
 *
 * 有意的能力边界：A2A 目前仅提供文本对话与多轮上下文；若需工具/设备操作，用户必须在本机 UI 中触发，
 * 不能通过远程 A2A 绕过交互审批。
 */
class A2aHandler(
    private val chatService: ChatService,
    private val sessionRepo: SessionRepository,
    private val assistantRepository: AssistantRepository,
    private val appVersion: String,
    database: MuseDb? = null,
    private val isConnectionActive: suspend (String) -> Boolean = { true },
) {
    private val ledger = database?.let { A2aDurableLedger(it) }
    private val taskRegistry = A2aTaskRegistry()
    private val headlessGenerator = A2aHeadlessGenerator(chatService, sessionRepo, assistantRepository)

    /** 串行化 A2A SendMessage，避免共享生成资源发生请求间串台。 */
    private val sendMutex = kotlinx.coroutines.sync.Mutex()

    private val connectionMutex = kotlinx.coroutines.sync.Mutex()
    private data class ActiveRequest(
        val job: Job?,
        val generation: Long,
        val contextId: String,
        val predecessors: List<Job>,
        val completion: CompletableDeferred<A2aTask> = CompletableDeferred(),
    )
    private sealed interface Submission {
        data object Accepted : Submission
        data class Existing(val task: A2aTask, val request: ActiveRequest?) : Submission
    }
    private val activeRequests = java.util.concurrent.ConcurrentHashMap<Pair<String, String>, ActiveRequest>()

    internal suspend fun <R> updateConnections(change: suspend () -> R): R = connectionMutex.withLock { change() }

    @Suppress("TooGenericExceptionCaught")
    internal suspend fun revokeConnection(owner: String, revoke: suspend () -> Unit) = connectionMutex.withLock {
        // Once revocation is durable, drain this owner's jobs even if the settings screen closes.
        withContext(NonCancellable) {
            revoke()
            for ((key, request) in activeRequests.entries.filter { it.key.first == owner }) {
                try {
                    cancelTask(key.second, owner)
                } catch (error: Exception) {
                    Logger.w(TAG, "Unable to record task cancellation for a revoked connection: ${error.javaClass.simpleName}")
                } finally {
                    request.job?.cancel(CancellationException("A2A connection revoked"))
                }
            }
        }
    }

    /** 外部 context id → handler-owned session;有界 LRU，淘汰时删除隐藏 Agent 会话。 */
    private val contexts = A2aContextRegistry()

    /** Agent Card：声明本 agent 的身份、能力与技能。 */
    fun agentCard(baseUrl: String): AgentCard = AgentCard(
        protocolVersion = A2A_PROTOCOL_VERSION,
        name = "Muse",
        description = "Muse — Android 端 AI 助手，提供隔离的文本对话补全（A2A 不执行本地工具或设备操作）。",
        url = "$baseUrl/a2a",
        version = appVersion,
        capabilities = AgentCapabilities(streaming = false, pushNotifications = false),
        defaultInputModes = listOf("text/plain"),
        defaultOutputModes = listOf("text/plain"),
        supportedInterfaces = listOf(A2aAgentInterface("$baseUrl/a2a", "JSONRPC", A2A_PROTOCOL_VERSION)),
        securitySchemes = mapOf("bearer" to A2aSecurityScheme(A2aHttpAuthSecurityScheme("Bearer", "JWT"))),
        securityRequirements = listOf(A2aSecurityRequirement(mapOf("bearer" to A2aStringList(emptyList())))),
        skills = listOf(
            AgentSkill(
                id = "chat",
                name = "对话",
                description = "隔离文本对话与多轮上下文；A2A 不执行本地工具或设备操作。",
                tags = listOf("chat", "text"),
            ),
        ),
    )

    /**
     * 处理 `SendMessage`：发送文本、等待生成完成、返回任务结果。
     *
     * @param params 含 message.parts 的文本
     * @return 完成态任务；失败/超时返回 failed 任务（不抛异常，交由 JSON-RPC 层包装）
     */
    suspend fun sendMessage(params: MessageSendParams, owner: String = DEFAULT_OWNER): A2aTask =
        dispatchMessage(params, owner, onAccepted = null)

    internal suspend fun sendStandardMessage(
        params: MessageSendParams,
        owner: String,
        scope: CoroutineScope,
        returnImmediately: Boolean,
    ): A2aTask {
        val response = CompletableDeferred<A2aTask>()
        val acknowledgment: ((A2aTask) -> Unit)? = if (returnImmediately) {
            { response.complete(it) }
        } else {
            null
        }
        val job = scope.launch {
            try {
                response.complete(dispatchMessage(params, owner, acknowledgment))
            } catch (canceled: CancellationException) {
                withContext(NonCancellable) {
                    val terminal = params.taskId?.let { getTask(it, owner) }?.takeUnless { it.state.isA2aInProgress() }
                    if (terminal != null) response.complete(terminal) else response.completeExceptionally(canceled)
                }
                throw canceled
            } catch (error: Exception) {
                response.completeExceptionally(error)
                Logger.w(TAG, "A2A asynchronous task failed: ${error.javaClass.simpleName}")
            }
        }
        job.invokeOnCompletion { cause -> if (cause != null) response.completeExceptionally(cause) }
        return response.await()
    }

    @Suppress("ReturnCount", "TooGenericExceptionCaught")
    private suspend fun dispatchMessage(
        params: MessageSendParams,
        owner: String,
        onAccepted: ((A2aTask) -> Unit)?,
    ): A2aTask {
        val text = params.message.parts.mapNotNull { it.text }.joinToString("\n").trim()
        val taskId = params.taskId?.takeIf { it.isNotBlank() }
            ?: params.message.messageId?.takeIf { it.isNotBlank() }
            ?: java.util.UUID.randomUUID().toString()
        val requestedContextId = params.message.contextId?.takeIf { it.isNotBlank() }
        val legacySessionKey = params.message.sessionId?.takeIf { it.isNotBlank() }
        val contextId = requestedContextId ?: legacySessionKey ?: "$SERVICE_CONTEXT_PREFIX${java.util.UUID.randomUUID()}"
        val newContext = requestedContextId == null && legacySessionKey == null
        val generation = ProcessWriteGate.generation
        if (ProcessWriteGate.restoring) {
            return failure(taskId, "backup restore in progress")
        }
        if (taskId.length > MAX_ID_CHARS || contextId.length > MAX_ID_CHARS) {
            return failure(taskId.take(MAX_ID_CHARS), "task or context id is too long")
        }
        if (text.isEmpty()) return failure(taskId, "empty message text")
        if (text.length > MAX_MESSAGE_CHARS) return failure(taskId, "message too long")
        val initialState = if (ledger == null) A2aTaskState.WORKING else A2aTaskState.SUBMITTED
        val submitted = A2aTask(id = taskId, contextId = contextId, state = initialState)
        val key = owner to taskId
        val job = currentCoroutineContext()[Job]
        var active: ActiveRequest? = null
        try {
            val submission = connectionMutex.withLock {
                requireActiveConnection(owner)
                withContext(NonCancellable) {
                    val existing = if (ledger != null) {
                        val hash = a2aIdentityDigest(AppJson.encodeToString(A2aMessage.serializer(), params.message))
                        ledger.claim(owner, submitted, hash, generation, bindNewContext = newContext && onAccepted != null)
                    } else {
                        taskRegistry.get(taskId)
                    }
                    if (existing != null) {
                        Submission.Existing(existing, activeRequests[key])
                    } else {
                        if (ledger == null) check(taskRegistry.registerWorking(submitted))
                        val preceding = activeRequests.entries.mapNotNull { (requestKey, request) ->
                            request.completion.takeIf { requestKey.first == owner && request.contextId == contextId }
                        }
                        val request = ActiveRequest(job, generation, contextId, preceding)
                        activeRequests[key] = request
                        active = request
                        Submission.Accepted
                    }
                }
            }
            if (submission is Submission.Existing) {
                if (onAccepted == null && submission.task.state.isA2aInProgress()) {
                    return submission.request?.completion?.await() ?: submission.task
                }
                onAccepted?.invoke(submission.task)
                return submission.task
            }
            onAccepted?.invoke(submitted)
            // An accepted follow-up must see any earlier replies committed to the same context.
            checkNotNull(active).predecessors.forEach { it.join() }
            val settled = sendMutex.withLock {
                runClaimedMessage(owner, submitted, text, newContext, requestedContextId == null, generation)
            }
            active?.completion?.complete(settled)
            return settled
        } catch (canceled: CancellationException) {
            active?.let { request ->
                withContext(NonCancellable) {
                    runCatching { finish(owner, submitted.copy(state = A2aTaskState.CANCELED), generation) }
                        .onSuccess { request.completion.complete(it) }
                        .onFailure {
                            request.completion.completeExceptionally(it)
                            Logger.w(TAG, "Unable to record A2A cancellation", it)
                        }
                }
            }
            throw canceled
        } catch (rejected: A2aRpcFailure) {
            throw rejected
        } catch (error: Exception) {
            Logger.e(TAG, "A2A SendMessage failed: ${error.javaClass.simpleName}")
            val failed = submitted.copy(state = A2aTaskState.FAILED, error = "task could not complete")
            val settled = active?.let { request ->
                try {
                    finish(owner, failed, generation).also { request.completion.complete(it) }
                } catch (persistFailure: Exception) {
                    request.completion.completeExceptionally(persistFailure)
                    throw persistFailure
                }
            } ?: failed
            return settled
        } finally {
            active?.let { activeRequests.remove(key, it) }
        }
    }

    @Suppress("ReturnCount", "LongParameterList")
    private suspend fun runClaimedMessage(
        owner: String,
        submitted: A2aTask,
        text: String,
        newContext: Boolean,
        legacyContextOnly: Boolean,
        generation: Long,
    ): A2aTask {
        val taskId = submitted.id
        val working = submitted.copy(state = A2aTaskState.WORKING)
        connectionMutex.withLock {
            if (!isConnectionActive(owner)) {
                return finish(owner, submitted.copy(state = A2aTaskState.CANCELED), generation)
            }
            if (ledger != null && !ledger.start(owner, working, generation)) {
                return getTask(taskId, owner) ?: failure(taskId, "task is no longer active")
            }
        }
        if (newContext && ledger != null) pruneExpiredSessions(ledger, generation)
        val contextId = checkNotNull(working.contextId)
        val sessionId = when {
            ledger != null -> ledger.sessionId(owner, contextId, generation)
            contexts.isExpired(contextId) -> null
            else -> contexts.get(contextId)
        } ?: when {
            !newContext && (contextId.startsWith(SERVICE_CONTEXT_PREFIX) || contexts.isExpired(contextId)) ->
                return finish(owner, working.failed("A2A context expired"), generation)
            !newContext && legacyContextOnly ->
                return finish(owner, working.failed("unknown A2A session id"), generation)
            ledger != null -> ledger.createContext(owner, contextId, generation)
            else -> createLegacyContext(contextId, newContext)
        }
        val session = sessionRepo.getSessionById(sessionId)
        if (session == null || session.deletedAt != null) {
            return finish(owner, working.failed("A2A session expired"), generation)
        }
        if (!session.isAgentSession || (ledger != null && !session.externalA2aSession)) {
            return finish(owner, working.failed("session is not A2A-owned"), generation)
        }
        val reply = withTimeoutOrNull(GENERATION_TIMEOUT_MS) {
            headlessGenerator.complete(sessionId, text).ifBlank { "(empty response)" }
        } ?: return finish(owner, working.failed("generation timeout"), generation)
        val completed = working.copy(
            state = A2aTaskState.COMPLETED,
            artifacts = listOf(A2aArtifact(name = "response", parts = listOf(A2aPart(kind = "text", text = reply)))),
        )
        return connectionMutex.withLock {
            currentCoroutineContext().ensureActive()
            if (!isConnectionActive(owner)) {
                return@withLock finish(owner, working.copy(state = A2aTaskState.CANCELED), generation)
            }
            if (ledger == null && !taskRegistry.beginCommit(taskId)) {
                return@withLock taskRegistry.get(taskId) ?: failure(taskId, "task is no longer active")
            }
            withContext(NonCancellable) {
                check(!ProcessWriteGate.restoring && ProcessWriteGate.generation == generation) {
                    "session changed during backup restore"
                }
                val userMessage = UIMessage(role = MessageRole.USER, content = text)
                val assistantMessage = UIMessage(role = MessageRole.ASSISTANT, content = reply)
                if (ledger != null) {
                    ledger.complete(owner, completed, generation) {
                        sessionRepo.appendMessagePair(sessionId, userMessage, assistantMessage)
                    }
                } else {
                    val written = sessionRepo.appendMessagePair(sessionId, userMessage, assistantMessage)
                    val terminal = if (written) completed else failure(taskId, "message commit failed")
                    taskRegistry.finishCommit(taskId, terminal)
                    taskRegistry.get(taskId) ?: terminal
                }
            }
        }
    }

    private suspend fun requireActiveConnection(owner: String) {
        if (!isConnectionActive(owner)) {
            throw A2aRpcFailure(A2aErrors.INVALID_REQUEST, "connection is no longer authorized")
        }
    }

    internal suspend fun ownsContext(contextId: String, owner: String): Boolean {
        val generation = ProcessWriteGate.generation
        if (ProcessWriteGate.restoring || contextId.length > MAX_ID_CHARS) return false
        val source = ledger
        val sessionId = if (source != null) source.findSessionId(owner, contextId) else contexts.get(contextId)
        if (sessionId == null) return false
        val session = sessionRepo.getSessionById(sessionId) ?: return false
        return session.isAgentSession && session.deletedAt == null && (source == null || session.externalA2aSession) &&
            !ProcessWriteGate.restoring && ProcessWriteGate.generation == generation
    }

    internal suspend fun listTasks(owner: String, query: A2aTaskQuery): A2aTaskPage {
        val generation = ProcessWriteGate.generation
        if (ProcessWriteGate.restoring) return A2aTaskPage(emptyList(), 0, null)
        return ledger?.list(owner, query, generation) ?: A2aTaskPage(emptyList(), 0, null)
    }

    suspend fun getTask(taskId: String, owner: String = DEFAULT_OWNER): A2aTask? {
        val generation = ProcessWriteGate.generation
        if (ProcessWriteGate.restoring || taskId.length > MAX_ID_CHARS) return null
        val source = ledger
        val result = if (source != null) {
            source.get(owner, taskId)
        } else {
            taskRegistry.get(taskId)?.let { task ->
                if (task.state == A2aTaskState.COMMITTING) task.copy(state = A2aTaskState.WORKING) else task
            }
        }
        return result.takeIf { !ProcessWriteGate.restoring && ProcessWriteGate.generation == generation }
    }

    suspend fun cancelTask(taskId: String, owner: String = DEFAULT_OWNER): A2aTask? {
        val active = activeRequests[owner to taskId] ?: return null
        return withContext(NonCancellable) {
            val source = ledger
            val canceled = if (source != null) {
                val current = source.get(owner, taskId) ?: return@withContext null
                val terminal = current.copy(state = A2aTaskState.CANCELED, error = null)
                if (!source.finish(owner, terminal, active.generation)) return@withContext null
                terminal
            } else {
                taskRegistry.cancelOnce(taskId) ?: return@withContext null
            }
            active.job?.cancel(CancellationException("A2A CancelTask"))
            canceled
        }
    }

    private suspend fun finish(owner: String, task: A2aTask, generation: Long): A2aTask {
        val source = ledger
        if (source != null) {
            source.finish(owner, task, generation)
            return getTask(task.id, owner) ?: task
        }
        taskRegistry.finishOnce(task.id, task)
        return taskRegistry.get(task.id) ?: task
    }

    private suspend fun createLegacyContext(contextId: String, generated: Boolean): String = withContext(Dispatchers.IO) {
        val sessionId = sessionRepo.createAgentSession("default")
        if (generated) contexts.markServiceOwned(contextId)
        contexts.put(contextId, sessionId)?.let { evicted ->
            runCatching { sessionRepo.deleteSession(evicted) }
                .onFailure { Logger.w(TAG, "Unable to remove an expired A2A context", it) }
        }
        sessionId
    }

    private suspend fun pruneExpiredSessions(source: A2aDurableLedger, generation: Long) {
        for (sessionId in source.expiredSessions()) {
            if (ProcessWriteGate.restoring || ProcessWriteGate.generation != generation) break
            try {
                if (sessionRepo.getSessionById(sessionId)?.externalA2aSession == true) sessionRepo.deleteSession(sessionId)
            } catch (canceled: CancellationException) {
                throw canceled
            } catch (error: Exception) {
                Logger.w(TAG, "Unable to remove an expired A2A context", error)
            }
        }
    }

    private fun failure(taskId: String, error: String) = A2aTask(id = taskId, state = A2aTaskState.FAILED, error = error)

    private fun A2aTask.failed(error: String): A2aTask =
        copy(state = A2aTaskState.FAILED, error = error, artifacts = emptyList())

    companion object {
        const val MAX_MESSAGE_CHARS = 16_000
        private const val MAX_ID_CHARS = 256
        private const val DEFAULT_OWNER = "local"
        private const val TAG = "A2aHandler"
        const val GENERATION_TIMEOUT_MS = 300_000L
        const val SERVICE_CONTEXT_PREFIX = "ctx-muse-"
    }
}
