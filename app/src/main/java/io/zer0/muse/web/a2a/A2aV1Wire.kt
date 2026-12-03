package io.zer0.muse.web.a2a

import io.zer0.common.AppJson
import io.zer0.muse.automation.appcontrol.AppControlCore
import io.zer0.muse.data.agentbot.workflowArtifactMime
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

internal class A2aRpcFailure(val code: Int, message: String) : IllegalArgumentException(message)

internal object A2aV1Wire {
    data class SendRequest(
        val message: A2aMessage,
        val returnImmediately: Boolean,
        val referencedTaskId: String?,
        val phoneAction: PhoneTaskAction?,
    )

    fun readSend(params: JsonObject): SendRequest {
        val message = params["message"] as? JsonObject ?: invalidA2aParams("message is required")
        val messageId = message.requiredId("messageId")
        if (message.stringField("role") != "ROLE_USER") invalidA2aParams("message.role must be ROLE_USER")
        val parts = message["parts"] as? JsonArray ?: invalidA2aParams("message.parts is required")
        if (parts.isEmpty()) invalidA2aParams("message.parts must contain at least one part")
        val textParts = parts.map { value ->
            val part = value as? JsonObject ?: invalidA2aParams("message.parts must contain objects")
            val alternatives = listOf("text", "raw", "url", "data").filter { field -> part.hasValue(field) }
            if (alternatives.size != 1) invalidA2aParams("a part must provide exactly one content field")
            val mediaType = part.optionalString("mediaType")
            if (alternatives.single() != "text" || (mediaType != null && !mediaType.equals("text/plain", ignoreCase = true))) {
                throw A2aRpcFailure(A2aErrors.CONTENT_TYPE_NOT_SUPPORTED, "only text/plain messages are supported")
            }
            A2aPart(text = part.stringField("text") ?: invalidA2aParams("part.text must be a string"))
        }
        val prompt = textParts.joinToString("\n") { it.text.orEmpty() }.trim()
        if (prompt.isEmpty() || prompt.length > A2aHandler.MAX_MESSAGE_CHARS) {
            invalidA2aParams("message text is empty or exceeds the supported length")
        }
        val configuration = if (params.hasValue("configuration")) {
            params["configuration"] as? JsonObject ?: invalidA2aParams("configuration must be an object")
        } else {
            JsonObject(emptyMap())
        }
        if (configuration.hasValue("pushNotificationConfig")) {
            throw A2aRpcFailure(A2aErrors.PUSH_NOT_SUPPORTED, "push notifications are unavailable")
        }
        val phoneAction = readPhoneAction(message)
        val outputModes = validateOutputModes(configuration, phoneAction)
        configuration.optionalNonNegativeInt("historyLength")
        val returnImmediately = if (configuration.hasValue("returnImmediately")) {
            (configuration["returnImmediately"] as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull
                ?: invalidA2aParams("returnImmediately must be a boolean")
        } else {
            false
        }
        return SendRequest(
            message = A2aMessage(
                messageId = messageId,
                contextId = message.optionalId("contextId"),
                parts = textParts,
            ),
            returnImmediately = returnImmediately,
            referencedTaskId = message.optionalId("taskId"),
            phoneAction = if (phoneAction is PhoneTaskAction.ShareResult) {
                phoneAction.copy(request = phoneAction.request.copy(acceptedOutputModes = outputModes))
            } else {
                phoneAction
            },
        )
    }

    private fun readPhoneAction(message: JsonObject): PhoneTaskAction? {
        val metadata = if (message.hasValue("metadata")) {
            message["metadata"] as? JsonObject ?: invalidA2aParams("message.metadata must be an object")
        } else {
            null
        }
        val extension = metadata?.get(PHONE_TASK_EXTENSION)
        if (extension == null) {
            val declared = (message["extensions"] as? JsonArray)?.contains(JsonPrimitive(PHONE_TASK_EXTENSION)) == true
            if (declared) invalidA2aParams("phone task metadata is required")
            return null
        }
        val payload = extension as? JsonObject ?: invalidA2aParams("phone task metadata must be an object")
        return when (payload.stringField("action")) {
            "open_app" -> {
                val packageName = payload.requiredId("packageName")
                if (packageName.length > 255 || !AppControlCore.isValidPackageName(packageName)) {
                    invalidA2aParams("packageName is invalid")
                }
                PhoneTaskAction.OpenApp(packageName)
            }
            "share_workflow_result" -> {
                val runId = payload.requiredId("runId").lowercase()
                if (!WORKFLOW_RUN_ID.matches(runId)) invalidA2aParams("runId is invalid")
                val fileName = payload.optionalId("fileName")
                if (fileName != null && (fileName == "." || fileName == ".." ||
                        fileName.any { it in "/\\:" || it.isISOControl() || Character.getType(it) == Character.FORMAT.toInt() })
                ) invalidA2aParams("fileName must be a file name without a path")
                PhoneTaskAction.ShareResult(WorkflowResultRequest(runId, fileName))
            }
            "run_workflow" -> {
                val routineId = payload.requiredId("routineId")
                if (routineId.any { it.isISOControl() || Character.getType(it) == Character.FORMAT.toInt() }) {
                    invalidA2aParams("routineId is invalid")
                }
                val input = payload.optionalString("input").orEmpty()
                if (input.length > MAX_ROUTINE_INPUT_CHARS) invalidA2aParams("workflow input is too long")
                PhoneTaskAction.RunWorkflow(routineId, input)
            }
            else -> throw A2aRpcFailure(A2aErrors.UNSUPPORTED_OPERATION, "unsupported phone task action")
        }
    }

    private fun validateOutputModes(configuration: JsonObject, action: PhoneTaskAction?): Set<String> {
        if (!configuration.hasValue("acceptedOutputModes")) return emptySet()
        val modes = configuration["acceptedOutputModes"] as? JsonArray
            ?: invalidA2aParams("acceptedOutputModes must be an array")
        val mediaTypes = modes.mapTo(linkedSetOf()) { value ->
            (value as? JsonPrimitive)?.takeIf { it.isString }?.content?.lowercase()
                ?: invalidA2aParams("acceptedOutputModes must contain strings")
        }
        val requestedFileType = (action as? PhoneTaskAction.ShareResult)?.request?.fileName?.let(::workflowArtifactMime)
        if (mediaTypes.isNotEmpty() && mediaTypes.none { it == "text/plain" || it == requestedFileType }) {
            throw A2aRpcFailure(A2aErrors.CONTENT_TYPE_NOT_SUPPORTED, "requested output types are not available")
        }
        // Only persist types that can change a named result, so text-only retries keep their original request identity.
        if (requestedFileType == null) return emptySet()
        return mediaTypes.intersect(setOf("text/plain", requestedFileType))
    }

    fun standardAgentCard(card: AgentCard): JsonObject = JsonObject(
        AppJson.encodeToJsonElement(AgentCard.serializer(), card).let { encoded ->
            (encoded as? JsonObject ?: error("agent card must be an object")) - setOf("protocolVersion", "url")
        },
    )

    fun task(task: A2aTask): JsonObject = buildJsonObject {
        put("id", task.id)
        task.contextId?.let { put("contextId", it) }
        put("status", buildJsonObject {
            put("state", wireState(task.state))
            val error = task.error
            val contextId = task.contextId
            if (error != null && contextId != null) {
                put("message", buildJsonObject {
                    put("messageId", stableId("status", task.id, task.state))
                    put("taskId", task.id)
                    put("contextId", contextId)
                    put("role", "ROLE_AGENT")
                    put("parts", JsonArray(listOf(textPart(error))))
                })
            }
        })
        if (task.workflowRunId != null || task.error != null && task.contextId == null) put("metadata", buildJsonObject {
            if (task.error != null && task.contextId == null) put("error", task.error)
            task.workflowRunId?.let { put(PHONE_TASK_EXTENSION, buildJsonObject { put("runId", it) }) }
        })
        val artifacts = task.artifacts.mapIndexedNotNull { index, item ->
            val parts = item.parts.mapNotNull { part ->
                part.file?.let { file -> buildJsonObject {
                    put("raw", file.fileWithBytes)
                    put("filename", file.name)
                    put("mediaType", file.mimeType)
                } } ?: part.text?.let(::textPart)
            }
            if (parts.isEmpty()) return@mapIndexedNotNull null
            buildJsonObject {
                put("artifactId", stableId("artifact", task.id, index.toString()))
                put("name", item.name)
                put("parts", JsonArray(parts))
            }
        }
        if (artifacts.isNotEmpty()) put("artifacts", JsonArray(artifacts))
    }

    fun taskIdFor(owner: String, messageId: String): String = stableId("task", owner, messageId)

    fun wireState(state: String): String = when (state) {
        A2aTaskState.SUBMITTED -> "TASK_STATE_SUBMITTED"
        A2aTaskState.AUTH_REQUIRED -> "TASK_STATE_AUTH_REQUIRED"
        A2aTaskState.INPUT_REQUIRED -> "TASK_STATE_INPUT_REQUIRED"
        A2aTaskState.REJECTED -> "TASK_STATE_REJECTED"
        A2aTaskState.WORKING, A2aTaskState.COMMITTING -> "TASK_STATE_WORKING"
        A2aTaskState.COMPLETED -> "TASK_STATE_COMPLETED"
        A2aTaskState.FAILED -> "TASK_STATE_FAILED"
        A2aTaskState.CANCELED -> "TASK_STATE_CANCELED"
        else -> "TASK_STATE_UNSPECIFIED"
    }

    private fun textPart(text: String) = buildJsonObject { put("text", text) }

    private fun stableId(type: String, owner: String, key: String): String =
        a2aIdentityDigest("$type\u0000$owner\u0000$key")

    private val WORKFLOW_RUN_ID = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
}

internal fun invalidA2aParams(message: String): Nothing = throw A2aRpcFailure(A2aErrors.INVALID_PARAMS, message)

internal fun JsonObject.hasValue(key: String): Boolean = get(key)?.let { it != JsonNull } == true

internal fun JsonObject.optionalString(key: String): String? =
    if (hasValue(key)) stringField(key) ?: invalidA2aParams("$key must be a string") else null

internal fun JsonObject.optionalId(key: String): String? = optionalString(key)?.also {
    if (it.isBlank() || it.length > 256 || '\u0000' in it) invalidA2aParams("$key is invalid")
}

internal fun JsonObject.requiredId(key: String): String = optionalId(key) ?: invalidA2aParams("$key is required")

internal fun JsonObject.optionalNonNegativeInt(key: String): Int? = if (hasValue(key)) {
    (get(key) as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull?.takeIf { it >= 0 }
        ?: invalidA2aParams("$key must be a non-negative integer")
} else {
    null
}
