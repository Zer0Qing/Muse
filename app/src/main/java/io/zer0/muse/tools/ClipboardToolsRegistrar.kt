package io.zer0.muse.tools

import android.content.Context
import io.zer0.muse.R

/**
 * P1-3b 拆域：剪贴板工具注册器。
 *
 * 从 ToolRegistry.kt 抽出的 clipboard_read / clipboard_write，
 * 只依赖 Context 与系统剪贴板服务。
 */
class ClipboardToolsRegistrar internal constructor(
    private val context: Context,
    private val toolRegistry: ToolRegistry,
    private val clipboard: ForegroundClipboard,
) {
    constructor(context: Context, toolRegistry: ToolRegistry) : this(context, toolRegistry, ForegroundClipboard(context))

    init {
        registerAll()
    }

    fun registerAll() {
        toolRegistry.registerOutcomeWithContext(
            ToolRegistry.ToolDef(
                name = "clipboard_read",
                description = "在手机前台会话中读取剪贴板的首项文本，用户要求查看或粘贴时使用。标为敏感的内容不会读取。",
                parameters = emptyMap(),
                required = emptySet(),
                category = "built-in",
                riskLevel = ToolRiskLevel.NORMAL,
            ),
        ) { _, execution ->
            if (allowsClipboard(execution)) readClipboard() else failure(ForegroundClipboard.Failure.NOT_FOREGROUND)
        }
        toolRegistry.registerOutcomeWithContext(
            ToolRegistry.ToolDef(
                name = "clipboard_write",
                description = "在手机前台会话中写入系统剪贴板文本，最多 ${ForegroundClipboard.MAX_TEXT_LENGTH} 个字符。",
                parameters = mapOf(
                    "text" to "要写入剪贴板的文本",
                    "label" to "剪贴板标签",
                    "sensitive" to "含私人内容时传 true，以隐藏系统复制预览",
                ),
                parameterTypes = mapOf("sensitive" to "boolean"),
                required = setOf("text"),
                category = "built-in",
                riskLevel = ToolRiskLevel.NORMAL,
            ),
        ) { args, execution ->
            if (allowsClipboard(execution)) writeClipboard(args) else failure(ForegroundClipboard.Failure.NOT_FOREGROUND)
        }
    }

    private fun allowsClipboard(execution: ToolExecutionContext?): Boolean =
        execution?.allowsForegroundClipboard == true && !execution.isSubagentContext

    private suspend fun writeClipboard(args: Map<String, String>): ToolOutcome {
        val text = args["text"] ?: return ToolOutcome.error(context.getString(R.string.tool_missing_param_text))
        val label = args["label"]?.takeIf(String::isNotBlank) ?: "Muse"
        return when (val result = clipboard.write(text, label, args["sensitive"] == "true")) {
            is ForegroundClipboard.Access.Success ->
                ToolOutcome.ok(context.getString(R.string.tool_clipboard_written, result.value))
            is ForegroundClipboard.Access.Error -> failure(result.reason)
        }
    }

    private suspend fun readClipboard(): ToolOutcome = when (val result = clipboard.read()) {
        is ForegroundClipboard.Access.Error -> failure(result.reason)
        is ForegroundClipboard.Access.Success -> {
            val text = result.value
            val content = if (text.isEmpty()) context.getString(R.string.tool_clipboard_empty)
            else context.getString(R.string.tool_clipboard_content, text)
            ToolOutcome.ok(content, mapOf("hasText" to text.isNotEmpty(), "length" to text.length))
        }
    }

    private fun failure(reason: ForegroundClipboard.Failure): ToolOutcome =
        ToolOutcome.error(context.getString(reason.messageId), mapOf("errorType" to reason.code))
}
