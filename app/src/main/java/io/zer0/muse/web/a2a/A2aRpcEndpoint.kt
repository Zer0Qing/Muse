package io.zer0.muse.web.a2a

import io.zer0.common.AppJson
import io.zer0.common.Logger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.time.Instant
import java.util.Base64

internal class A2aRpcEndpoint(
    private val handler: A2aHandler,
    private val phoneTasks: A2aPhoneTaskStore? = null,
    private val supportsWorkflowResults: Boolean = false,
    private val workflowRuns: A2aWorkflowRunService? = null,
) {
    data class Transport(val scope: CoroutineScope, val signingScope: String, val phoneExtension: Boolean)

    @Suppress("ReturnCount", "TooGenericExceptionCaught")
    suspend fun handle(
        raw: String,
        owner: String,
        version: String?,
        scope: CoroutineScope,
        signingScope: String = "",
        phoneExtension: Boolean = false,
    ): JsonObject? {
        val request = A2aJsonRpc.classify(raw)
        val id = request.envelopeId ?: JsonNull
        request.errorCode?.let { return error(id, it, request.errorMessage.orEmpty()) }
        val method = checkNotNull(request.method)
        val response = try {
            val standard = when (val selected = version?.trim().orEmpty()) {
                "", "0.3" -> false
                else -> if (V1_VERSION.matches(selected)) {
                    true
                } else {
                    throw A2aRpcFailure(A2aErrors.VERSION_NOT_SUPPORTED, "A2A version not supported")
                }
            }
            if (!standard && phoneExtension) {
                throw A2aRpcFailure(A2aErrors.VERSION_NOT_SUPPORTED, "the phone-task extension requires A2A 1.0")
            }
            val result = if (standard) {
                if (request.invalidParamsShape) invalidA2aParams("params must be an object")
                handleStandard(method, request.params ?: JsonObject(emptyMap()), owner, Transport(scope, signingScope, phoneExtension))
            } else {
                handleLegacy(method, request, owner)
            }
            buildJsonObject {
                put("jsonrpc", "2.0")
                put("id", id)
                put("result", result)
            }
        } catch (rejected: A2aRpcFailure) {
            error(id, rejected.code, rejected.message.orEmpty())
        } catch (canceled: CancellationException) {
            throw canceled
        } catch (unexpected: Exception) {
            Logger.w("A2aRpcEndpoint", "Could not process A2A request: ${unexpected.javaClass.simpleName}")
            error(id, A2aErrors.INTERNAL_ERROR, "internal error")
        }
        return response.takeUnless { request.notification && !version.isNullOrBlank() && version.trim() != "0.3" }
    }

    private suspend fun handleStandard(
        method: String,
        params: JsonObject,
        owner: String,
        transport: Transport,
    ): JsonObject {
        if (params.optionalString("tenant")?.isNotEmpty() == true) invalidA2aParams("tenant is unavailable")
        return when (method) {
            "SendMessage", "message/send" -> sendStandard(params, owner, transport)
            "GetTask", "tasks/get" -> {
                params.optionalNonNegativeInt("historyLength")
                A2aV1Wire.task(requireTask(params.requiredId("id"), owner, transport.signingScope, transport.phoneExtension))
            }
            "CancelTask", "tasks/cancel" -> {
                val taskId = params.requiredId("id")
                requireTask(taskId, owner, transport.signingScope)
                val canceled = if (taskId.startsWith(PHONE_TASK_ID_PREFIX)) {
                    phoneTasks?.cancel(owner, transport.signingScope, taskId, workflowRuns)
                } else {
                    handler.cancelTask(taskId, owner)
                }
                A2aV1Wire.task(canceled ?: throw A2aRpcFailure(A2aErrors.TASK_NOT_CANCELABLE, "task is not cancelable"))
            }
            "ListTasks" -> listStandard(params, owner, transport)
            "SendStreamingMessage", "SubscribeToTask", "GetExtendedAgentCard" ->
                throw A2aRpcFailure(A2aErrors.UNSUPPORTED_OPERATION, "operation is unavailable")
            "CreateTaskPushNotificationConfig", "GetTaskPushNotificationConfig",
            "ListTaskPushNotificationConfigs", "DeleteTaskPushNotificationConfig",
            -> throw A2aRpcFailure(A2aErrors.PUSH_NOT_SUPPORTED, "push notifications are unavailable")
            else -> throw A2aRpcFailure(A2aErrors.METHOD_NOT_FOUND, "method not found")
        }
    }

    private suspend fun sendStandard(params: JsonObject, owner: String, transport: Transport): JsonObject {
        val request = A2aV1Wire.readSend(params)
        val message = request.message
        val messageId = checkNotNull(message.messageId)
        request.phoneAction?.let { action ->
            if (phoneTasks == null) throw A2aRpcFailure(A2aErrors.UNSUPPORTED_OPERATION, "phone tasks are unavailable")
            if (!transport.phoneExtension) throw A2aRpcFailure(A2aErrors.EXTENSION_REQUIRED, "opt in to the Muse phone-task extension")
            if (message.contextId != null || request.referencedTaskId != null) {
                invalidA2aParams("start a new context for a phone task")
            }
            if (action is PhoneTaskAction.ShareResult && !supportsWorkflowResults) {
                throw A2aRpcFailure(A2aErrors.UNSUPPORTED_OPERATION, "workflow result requests are unavailable")
            }
            if (action is PhoneTaskAction.RunWorkflow && workflowRuns?.isEnabled() != true) {
                throw A2aRpcFailure(A2aErrors.UNSUPPORTED_OPERATION, "workflow dispatch is unavailable")
            }
            val task = phoneTasks.submit(owner, transport.signingScope, messageId, action, workflowRuns)
            return buildJsonObject { put("task", A2aV1Wire.task(task)) }
        }
        val taskId = A2aV1Wire.taskIdFor(owner, messageId)
        request.referencedTaskId?.let { targetId ->
            val target = requireTask(targetId, owner)
            if (message.contextId != null && target.contextId != message.contextId) {
                invalidA2aParams("contextId does not match the task")
            }
            throw A2aRpcFailure(A2aErrors.UNSUPPORTED_OPERATION, "start another message in the same context")
        }
        if (message.contextId != null && !handler.ownsContext(message.contextId, owner) && handler.getTask(taskId, owner) == null) {
            throw A2aRpcFailure(A2aErrors.TASK_NOT_FOUND, "context not found")
        }
        val task = handler.sendStandardMessage(
            MessageSendParams(message = message, taskId = taskId),
            owner,
            transport.scope,
            request.returnImmediately,
        )
        return buildJsonObject { put("task", A2aV1Wire.task(task)) }
    }

    private suspend fun listStandard(params: JsonObject, owner: String, transport: Transport): JsonObject {
        params.optionalNonNegativeInt("historyLength")
        val limit = params.optionalNonNegativeInt("pageSize") ?: 50
        if (limit !in 1..100) invalidA2aParams("pageSize must be between 1 and 100")
        val contextId = params.optionalId("contextId")
        val state = params.optionalString("status")?.let(::parseState)
        val after = params.optionalString("statusTimestampAfter")?.let { value ->
            runCatching { Instant.parse(value).toEpochMilli() }.getOrNull()
                ?: invalidA2aParams("statusTimestampAfter must be an ISO 8601 timestamp")
        }
        val artifacts = if (params.hasValue("includeArtifacts")) {
            (params["includeArtifacts"] as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull
                ?: invalidA2aParams("includeArtifacts must be a boolean")
        } else {
            false
        }
        val filter = buildJsonObject {
            put("owner", owner)
            contextId?.let { put("contextId", it) }
            state?.let { put("state", it) }
            after?.let { put("after", it) }
            put("artifacts", artifacts)
        }
        val scope = a2aIdentityDigest(filter.toString())
        val cursor = params.optionalString("pageToken")?.takeIf { it.isNotEmpty() }?.let { readCursor(it, scope) }
        val query = A2aTaskQuery(contextId, state, after, limit, cursor)
        val textPage = handler.listTasks(owner, query)
        val phonePage = phoneTasks?.list(owner, transport.signingScope, query, workflowRuns)
        val ordered = (textPage.entries + phonePage?.entries.orEmpty())
            .sortedWith(compareByDescending<A2aTaskPageEntry> { it.cursor.updatedAt }.thenByDescending { it.cursor.taskId })
        val page = ordered.take(limit)
        val tasks = page.map { (task) -> A2aV1Wire.task(if (artifacts) task else task.copy(artifacts = emptyList())) }
        val hasMore = textPage.next != null || phonePage?.next != null || ordered.size > limit
        val next = page.lastOrNull()?.cursor?.takeIf { hasMore }
        return buildJsonObject {
            put("tasks", JsonArray(tasks))
            put("nextPageToken", next?.let { cursorToken(it, scope) }.orEmpty())
            put("pageSize", limit)
            put("totalSize", textPage.total + (phonePage?.total ?: 0))
        }
    }

    private fun parseState(state: String): String? = when (state) {
        "TASK_STATE_UNSPECIFIED" -> null
        "TASK_STATE_SUBMITTED" -> A2aTaskState.SUBMITTED
        "TASK_STATE_WORKING" -> A2aTaskState.WORKING
        "TASK_STATE_COMPLETED" -> A2aTaskState.COMPLETED
        "TASK_STATE_FAILED" -> A2aTaskState.FAILED
        "TASK_STATE_CANCELED" -> A2aTaskState.CANCELED
        "TASK_STATE_INPUT_REQUIRED" -> A2aTaskState.INPUT_REQUIRED
        "TASK_STATE_REJECTED" -> A2aTaskState.REJECTED
        "TASK_STATE_AUTH_REQUIRED" -> A2aTaskState.AUTH_REQUIRED
        else -> invalidA2aParams("status is invalid")
    }

    private fun cursorToken(cursor: A2aTaskCursor, scope: String): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(
            "$scope\n${cursor.updatedAt}\n${cursor.taskId}".toByteArray(Charsets.UTF_8),
        )

    private fun readCursor(value: String, scope: String): A2aTaskCursor {
        if (value.length > 512) invalidA2aParams("pageToken is invalid")
        val decoded = runCatching { String(Base64.getUrlDecoder().decode(value), Charsets.UTF_8) }.getOrNull()
            ?: invalidA2aParams("pageToken is invalid")
        val fields = decoded.split('\n', limit = 3)
        if (fields.size != 3 || fields[0] != scope || fields[2].isBlank()) invalidA2aParams("pageToken is invalid")
        val updatedAt = fields[1].toLongOrNull() ?: invalidA2aParams("pageToken is invalid")
        return A2aTaskCursor(updatedAt, fields[2])
    }

    private suspend fun handleLegacy(method: String, request: A2aJsonRpc.Decision, owner: String): JsonElement {
        val task = when (method) {
            "SendMessage", "message/send" -> {
                val params = request.params?.let {
                    runCatching { AppJson.decodeFromJsonElement(MessageSendParams.serializer(), it) }.getOrNull()
                } ?: invalidA2aParams("missing or invalid params")
                handler.sendMessage(params, owner)
            }
            "GetTask", "tasks/get" -> requireTask(legacyTaskId(request), owner)
            "CancelTask", "tasks/cancel" -> handler.cancelTask(legacyTaskId(request), owner)
                ?: throw A2aRpcFailure(A2aErrors.TASK_NOT_FOUND, "task not found or not cancelable")
            else -> throw A2aRpcFailure(A2aErrors.METHOD_NOT_FOUND, "method not found")
        }
        return AppJson.encodeToJsonElement(A2aTask.serializer(), task)
    }

    private fun legacyTaskId(request: A2aJsonRpc.Decision): String =
        A2aJsonRpc.taskIdFrom(request.params, request.envelopeId) ?: invalidA2aParams("missing task id")

    private suspend fun requireTask(
        taskId: String, owner: String, signingScope: String? = null, includeSharedResult: Boolean = false,
    ): A2aTask {
        val task = if (signingScope != null && taskId.startsWith(PHONE_TASK_ID_PREFIX)) {
            phoneTasks?.get(
                owner, signingScope, taskId, includeSharedResult && supportsWorkflowResults, workflowRuns,
                includeWorkflowRunId = includeSharedResult,
            )
        } else {
            handler.getTask(taskId, owner)
        }
        return task ?: throw A2aRpcFailure(A2aErrors.TASK_NOT_FOUND, "task not found")
    }

    private fun error(id: JsonElement, code: Int, message: String): JsonObject = buildJsonObject {
        put("jsonrpc", "2.0")
        put("id", id)
        put("error", buildJsonObject {
            put("code", code)
            put("message", message)
        })
    }

    private companion object {
        val V1_VERSION = Regex("1\\.0(?:\\.[0-9]+)?")
    }
}
