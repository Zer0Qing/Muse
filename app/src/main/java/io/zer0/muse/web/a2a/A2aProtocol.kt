package io.zer0.muse.web.a2a

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * A2A (Agent-to-Agent) 1.0 协议数据模型。
 *
 * Agent Card（`/.well-known/agent-card.json`）与 JSON-RPC 2.0 端点（`/a2a`）。
 * 本文件只定义线协议结构；执行逻辑见 [A2aHandler]。
 *
 * A2A 是请求-响应式 JSON-RPC，供外部 agent/平台按标准调用。
 */

/** Agent Card：声明 agent 身份与能力（`/.well-known/agent-card.json`）。 */
@Serializable
data class AgentCard(
    @SerialName("protocolVersion") val protocolVersion: String = A2A_PROTOCOL_VERSION,
    val name: String,
    val description: String,
    val url: String,
    val version: String = "1.0.0",
    val capabilities: AgentCapabilities = AgentCapabilities(),
    val defaultInputModes: List<String> = listOf("text"),
    val defaultOutputModes: List<String> = listOf("text"),
    val skills: List<AgentSkill> = emptyList(),
    val supportedInterfaces: List<A2aAgentInterface> = emptyList(),
    val securitySchemes: Map<String, A2aSecurityScheme> = emptyMap(),
    val securityRequirements: List<A2aSecurityRequirement> = emptyList(),
)

@Serializable
data class A2aAgentInterface(val url: String, val protocolBinding: String, val protocolVersion: String)

@Serializable
data class A2aSecurityScheme(val httpAuthSecurityScheme: A2aHttpAuthSecurityScheme)

@Serializable
data class A2aHttpAuthSecurityScheme(val scheme: String, val bearerFormat: String)

@Serializable
data class A2aSecurityRequirement(val schemes: Map<String, A2aStringList>)

@Serializable
data class A2aStringList(val list: List<String>)

@Serializable
data class AgentCapabilities(
    val streaming: Boolean = true,
    val pushNotifications: Boolean = false,
    val extensions: List<A2aAgentExtension> = emptyList(),
)

@Serializable
data class A2aAgentExtension(val uri: String, val description: String, val required: Boolean = false)

@Serializable
data class AgentSkill(
    val id: String,
    val name: String,
    val description: String = "",
    val tags: List<String> = emptyList(),
)

// ── JSON-RPC 2.0 信封 ──────────────────────────────────────────────

@Serializable
data class JsonRpcRequest(
    val jsonrpc: String = "2.0",
    val method: String,
    val params: MessageSendParams? = null,
    val id: kotlinx.serialization.json.JsonElement? = null,
)

@Serializable
data class JsonRpcError(
    val code: Int,
    val message: String,
    val data: String? = null,
)

// ── A2A 消息 / 任务 ────────────────────────────────────────────────

@Serializable
data class MessageSendParams(
    val message: A2aMessage,
    /** A2A task continuation key; an unknown key must never resolve to a user's arbitrary Muse session. */
    val taskId: String? = null,
)

@Serializable
data class A2aMessage(
    val role: String = "user",
    val parts: List<A2aPart> = emptyList(),
    val messageId: String? = null,
    /** A2A context id: multiple messages in one context reuse the handler-owned isolated session. */
    val contextId: String? = null,
    /** Legacy Muse extension. Must match a context id already created by this A2A handler. */
    val sessionId: String? = null,
)

@Serializable
data class A2aPart(
    val kind: String = "text",
    val text: String? = null,
    val file: A2aFilePart? = null,
)

@Serializable
data class A2aFilePart(val name: String, val mimeType: String, val fileWithBytes: String)

@Serializable
data class A2aTask(
    val id: String,
    /** A2A context id: lets clients continue a conversation without exposing a Muse session id. */
    val contextId: String? = null,
    /** submitted / working / completed / failed / canceled */
    val state: String,
    val artifacts: List<A2aArtifact> = emptyList(),
    val error: String? = null,
    @kotlinx.serialization.Transient val workflowRunId: String? = null,
)

@Serializable
data class A2aArtifact(
    val name: String = "response",
    val parts: List<A2aPart> = emptyList(),
)

internal const val A2A_PROTOCOL_VERSION = "1.0"

/** Agent Card 公开路径（`/.well-known/agent-card.json`）。 */
const val AGENT_CARD_PATH = "/.well-known/agent-card.json"

/** JSON-RPC 端点路径（`/a2a`）。 */
const val A2A_PATH = "/a2a"

/** A2A 任务状态常量。 */
internal object A2aTaskState {
    const val SUBMITTED = "submitted"
    const val AUTH_REQUIRED = "auth-required"
    const val INPUT_REQUIRED = "input-required"
    const val REJECTED = "rejected"
    const val WORKING = "working"
    const val COMMITTING = "committing"
    const val COMPLETED = "completed"
    const val FAILED = "failed"
    const val CANCELED = "canceled"
}

/** JSON-RPC 错误码（A2A 沿用 JSON-RPC 标准码 + 自定义）。 */
internal object A2aErrors {
    const val PARSE_ERROR = -32700
    const val INVALID_REQUEST = -32600
    const val METHOD_NOT_FOUND = -32601
    const val INVALID_PARAMS = -32602
    const val INTERNAL_ERROR = -32603
    const val TASK_NOT_FOUND = -32001
    const val TASK_NOT_CANCELABLE = -32002
    const val PUSH_NOT_SUPPORTED = -32003
    const val UNSUPPORTED_OPERATION = -32004
    const val CONTENT_TYPE_NOT_SUPPORTED = -32005
    const val EXTENSION_REQUIRED = -32008
    const val VERSION_NOT_SUPPORTED = -32009
}

internal fun String.isA2aInProgress(): Boolean =
    this == A2aTaskState.SUBMITTED || this == A2aTaskState.WORKING || this == A2aTaskState.COMMITTING
