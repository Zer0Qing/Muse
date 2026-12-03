package io.zer0.muse.data.agentbot

import kotlinx.serialization.json.JsonPrimitive

internal const val MAX_REPLY_PREFERENCE_CHARS = 500

/** 保持用户消息的角色，只在组装本轮模型输入时附加偏好。 */
internal fun modelTextWithTurnAttachments(userText: String, preference: String?, skillInstructions: String?): String {
    val text = preference?.trim()?.take(MAX_REPLY_PREFERENCE_CHARS)?.takeIf(String::isNotBlank)
    if (text == null && skillInstructions == null) return userText
    return buildString {
        append(userText)
        if (skillInstructions != null) {
            append("\n\n用户为这条消息选用了下面的技能。按请求使用其中的步骤，执行时仍遵守现有的工具权限与确认要求。\n")
            append(JsonPrimitive(skillInstructions))
        }
        if (text != null) {
            append("\n\n以下是用户仅对本次回复的偏好。直接用于作答，不要复述、保存或传给后台任务。\n")
            append(JsonPrimitive(text))
        }
    }
}
