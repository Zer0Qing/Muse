package io.zer0.muse.data.schedule

import io.zer0.common.AppJson
import io.zer0.muse.data.schedule.AutomationConfig.Action
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

internal sealed interface ScheduledTaskAction {
    data object ModelPrompt : ScheduledTaskAction
    data class QuickNote(val title: String, val content: String, val tags: List<String>) : ScheduledTaskAction
    data class Notification(val title: String, val message: String) : ScheduledTaskAction
    data class ToolCall(val toolId: String, val parameters: JsonObject) : ScheduledTaskAction
}

internal fun Action.scheduledText(key: String): String? =
    (config[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

internal fun decodeScheduledAction(type: String, encodedConfig: String): ScheduledTaskAction {
    if (type == Action.AI_PROMPT) return ScheduledTaskAction.ModelPrompt
    val stored = readScheduledActionConfig(type, encodedConfig)
    fun requiredText(key: String): String = stored.scheduledText(key)?.takeIf { it.isNotBlank() }
        ?: throw IllegalArgumentException("$type 缺少 $key")

    return when (type) {
        Action.CREATE_QUICK_NOTE -> ScheduledTaskAction.QuickNote(
            requiredText("title"), stored.scheduledText("content").orEmpty(),
            stored.scheduledText("tags").orEmpty().split(',').map(String::trim).filter(String::isNotEmpty),
        )
        Action.NOTIFY -> ScheduledTaskAction.Notification(
            stored.scheduledText("title")?.takeIf { it.isNotBlank() } ?: "Muse", requiredText("message"),
        )
        Action.CALL_TOOL -> ScheduledTaskAction.ToolCall(
            requiredText("toolId").trim(),
            when (val params = stored.config["params"]) {
                null -> JsonObject(emptyMap())
                is JsonObject -> params
                is JsonPrimitive -> parseScheduledToolParameters(params.content)
                else -> throw IllegalArgumentException("定时工具参数应为 JSON 对象")
            },
        )
        else -> throw IllegalArgumentException("不支持的定时任务动作: $type")
    }
}

internal fun ScheduledTaskEntity.decodeActionForExecution(): ScheduledTaskAction {
    // 旧工具入口曾只保存动作类型。已有的任务名称和正文仍能表达速记或通知。
    if (actionConfigJson.isBlank()) {
        if (actionType == Action.CREATE_QUICK_NOTE && name.isNotBlank()) return ScheduledTaskAction.QuickNote(name, prompt, emptyList())
        if (actionType == Action.NOTIFY && prompt.isNotBlank()) return ScheduledTaskAction.Notification(name.ifBlank { "Muse" }, prompt)
    }
    return decodeScheduledAction(actionType, actionConfigJson)
}

internal fun readScheduledActionConfig(type: String, encodedConfig: String): Action {
    if (encodedConfig.isBlank()) return Action(type = type)
    val saved = try {
        AppJson.decodeFromString(Action.serializer(), encodedConfig)
    } catch (error: IllegalArgumentException) {
        throw IllegalArgumentException("定时任务动作配置无法读取", error)
    }
    return Action(type, saved.config)
}

internal fun parseScheduledToolParameters(json: String): JsonObject {
    if (json.isBlank()) return JsonObject(emptyMap())
    val parsed = try {
        AppJson.parseToJsonElement(json)
    } catch (error: IllegalArgumentException) {
        throw IllegalArgumentException("定时工具参数应为 JSON 对象", error)
    }
    return parsed as? JsonObject ?: throw IllegalArgumentException("定时工具参数应为 JSON 对象")
}
