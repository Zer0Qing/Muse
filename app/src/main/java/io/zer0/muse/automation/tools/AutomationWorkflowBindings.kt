package io.zer0.muse.automation.tools

import io.zer0.common.AppJson
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive

internal const val WORKFLOW_MAX_BOUND_TEXT = 2_000

internal object AutomationWorkflowBindings {
    private val textActions = setOf("input_text", "tap_text", "virtual_text", "virtual_tap_text")
    private val verifyActions = setOf("tap_text", "virtual_tap_text")
    private val readActions = setOf("read", "virtual_read")
    private val supportedActions = textActions + readActions + setOf(
        "launch", "swipe", "back", "home", "wait", "node_script", "virtual_ensure", "virtual_launch",
        "virtual_tap", "virtual_swipe", "virtual_key", "virtual_wait", "virtual_close",
    )

    fun validate(steps: List<AutomationWorkflowStep>): String? {
        for ((index, step) in steps.withIndex()) {
            val action = step.action.trim().lowercase()
            when {
                action !in supportedActions -> return "第 ${index + 1} 步的动作不受支持。"
                step.textFrom != null && (action !in textActions || step.text != null || step.textFrom !in 1..index) ->
                    return "第 ${index + 1} 步的 textFrom 必须引用本次运行中更早的步骤，且不能与 text 同时设置。"
                step.verifyTextFrom != null && (action !in verifyActions || step.verifyText != null || step.verifyTextFrom !in 1..index) ->
                    return "第 ${index + 1} 步的 verifyTextFrom 仅用于点按验证，且必须引用更早的步骤。"
                step.outputViewId != null && (action !in readActions || step.outputViewId.isBlank() || step.outputViewId.length > 200) ->
                    return "第 ${index + 1} 步的 outputViewId 只用于读屏，且必须是有效的控件标识。"
            }
        }
        return null
    }

    fun resolve(step: AutomationWorkflowStep, past: List<AutomationWorkflowStepResult>): AutomationWorkflowStep? {
        val text = step.textFrom?.let { past.getOrNull(it - 1)?.outputText?.let(::validText) }
        val verify = step.verifyTextFrom?.let { past.getOrNull(it - 1)?.outputText?.let(::validText) }
        if ((step.textFrom != null && text == null) || (step.verifyTextFrom != null && verify == null)) return null
        return step.copy(text = text ?: step.text, verifyText = verify ?: step.verifyText)
    }

    fun readIsNeeded(steps: List<AutomationWorkflowStep>, index: Int, resumeFrom: Int): Boolean =
        steps[index].outputViewId == null || steps.drop(resumeFrom).any { it.textFrom == index + 1 || it.verifyTextFrom == index + 1 }

    fun fromJson(json: String): String? {
        val scalar = runCatching { AppJson.parseToJsonElement(json) }.getOrNull() as? JsonPrimitive
        return scalar?.takeUnless { it == JsonNull }?.content?.let(::validText)
    }

    fun validText(value: String): String? = value.takeIf { it.isNotBlank() && it.length <= WORKFLOW_MAX_BOUND_TEXT && '\u0000' !in it }
}
