package io.zer0.muse.tools

import io.zer0.common.Logger
import io.zer0.common.resultOf
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject

/**
 * v1.0.53: 工具执行结果(结构化),用 `ok` / `error` 两个工厂构造。
 *
 * 设计:
 *  - [content] 始终为给 LLM 看的文本(保持现有 String 语义)
 *  - [details] 附加结构化数据(供 UI 渲染/链路追踪/审批上下文),LLM 不可见
 *  - [isError] 错误标记:UI 可用它决定是否走 ErrorMessageMapper/红色样式
 *
 * 兼容:现有调用方只读 content 时零改动;新调用方用 details/isError。
 */
data class ToolOutcome(
    val content: String,
    val details: Map<String, Any?> = emptyMap(),
    val isError: Boolean = false,
) {
    companion object {
        fun ok(content: String, details: Map<String, Any?> = emptyMap()) = ToolOutcome(content, details, isError = false)

        fun error(content: String, details: Map<String, Any?> = emptyMap()) = ToolOutcome(content, details, isError = true)
    }

    /** 给 LLM 的文本(兼容旧语义,直接取 content)。 */
    val text: String get() = content
}

internal fun scriptToolOutcome(payload: String): ToolOutcome {
    val json = resultOf { Json.parseToJsonElement(payload) as? JsonObject }
        .onError { _, cause -> Logger.w("ScriptTool", "Unable to read script result", cause) }
        .getOrNull() ?: return ToolOutcome.error("无法读取脚本结果。")
    val error = json["error"]
    return if (error == null || error == JsonNull) ToolOutcome.ok(payload) else ToolOutcome.error(payload)
}
