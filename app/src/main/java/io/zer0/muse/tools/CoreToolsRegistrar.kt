package io.zer0.muse.tools

import android.content.Context
import io.zer0.common.Logger
import io.zer0.common.resultOf
import io.zer0.muse.R
import io.zer0.muse.ui.theme.MuseDateFormats
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * P1-3b 拆域：核心基础工具注册器。
 *
 * 从 ToolRegistry.kt 抽出的 get_current_time / calculator / echo，
 * 只依赖 Context 字符串资源，不持有 ToolRegistry 内部状态。
 */
class CoreToolsRegistrar(
    private val context: Context,
    private val toolRegistry: ToolRegistry,
) {
    init {
        registerAll()
    }

    fun registerAll() {
        toolRegistry.registerWithContext(
            ToolRegistry.ToolDef(
                name = NativeChatDestination.TOOL_NAME,
                description = "为手机客户端当前对话提供原生页面链接。仅在用户希望打开对应页面时调用。" +
                    "把回传的 Markdown 链接放进最终回复并按用户语言改写链接文字。由用户点按打开。" +
                    "task 与 artifact 只接受本会话已有的任务或产物 ID。链接只打开页面。",
                parameters = mapOf(
                    "target" to "要打开的原生页面",
                    "id" to "仅 task 或 artifact 需要，填写当前会话已有的任务或产物 ID",
                ),
                parameterEnums = mapOf("target" to NativeChatDestination.targets),
                required = setOf("target"),
                riskLevel = ToolRiskLevel.SAFE,
            ),
        ) { args, execution ->
            if (!execution.allowsNativeNavigation || execution.isSubagentContext || execution.sessionId.isNullOrBlank()) {
                return@registerWithContext "Error: native page links require an interactive chat on the phone."
            }
            val destination = NativeChatDestination.fromTarget(args["target"].orEmpty(), args["id"])
                ?: return@registerWithContext "Error: unsupported page or invalid target ID."
            "[${destination.markdownLabel}](${destination.url})"
        }

        toolRegistry.register(
            ToolRegistry.ToolDef(
                name = "get_current_time",
                description =
                "获取当前时间。可指定时区(如 Asia/Shanghai、UTC),自动标注夏令时状态。" +
                    "系统提示已包含本轮时间及最近两条用户消息的时间锚点；普通当前时间或消息间隔问题请直接引用，" +
                    "只有用户要求其他时区或明确要求重新取时才调用。",
                parameters = mapOf(
                    "timezone" to "IANA 时区(如 Asia/Shanghai、UTC),默认 Asia/Shanghai",
                    "format" to "自定义格式(SimpleDateFormat 语法),默认 yyyy-MM-dd HH:mm:ss z",
                ),
                required = emptySet(),
                category = "built-in",
                riskLevel = ToolRiskLevel.SAFE,
            ),
        ) { args ->
            val tzId = args["timezone"]?.takeIf { it.isNotBlank() } ?: "Asia/Shanghai"
            val tz = if (TimeZone.getAvailableIDs().contains(tzId)) {
                TimeZone.getTimeZone(tzId)
            } else {
                return@register context.getString(R.string.tool_unknown_timezone, tzId)
            }
            val pattern = args["format"]?.takeIf { it.isNotBlank() } ?: "yyyy-MM-dd HH:mm:ss z"
            val fmt = resultOf { SimpleDateFormat(pattern, Locale.getDefault()) }
                .onError { msg, _ -> Logger.w("CoreTools", "时间格式无效: $msg(pattern=$pattern)") }
                .getOrNull() ?: SimpleDateFormat(MuseDateFormats.DATE_TIME_FULL_TZ, Locale.getDefault())
            fmt.timeZone = tz
            val dstLabel = if (tz.inDaylightTime(Date())) {
                context.getString(R.string.tool_dst)
            } else {
                context.getString(R.string.tool_non_dst)
            }
            context.getString(R.string.tool_current_time, tzId, fmt.format(Date()), dstLabel)
        }

        toolRegistry.register(
            ToolRegistry.ToolDef(
                name = "calculator",
                description = "简易计算器,支持加减乘除和括号。返回 '表达式 = 结果' 文本。仅支持四则运算与括号,不支持幂/取模/单位换算。",
                parameters = mapOf("expression" to "数学表达式,如 1+2*3"),
                required = setOf("expression"),
                category = "built-in",
                riskLevel = ToolRiskLevel.SAFE,
            ),
        ) { args ->
            val expr = args["expression"]?.takeIf { it.isNotBlank() }
                ?: return@register context.getString(R.string.tool_missing_param_expression)
            val result = try {
                Calculator.eval(expr)
            } catch (e: ArithmeticException) {
                return@register context.getString(R.string.tool_calc_error, e.message ?: "")
            } catch (e: IllegalArgumentException) {
                return@register context.getString(R.string.tool_expr_invalid, e.message ?: "")
            }
            if (result.isInfinite() || result.isNaN()) {
                return@register context.getString(R.string.tool_calc_error_divzero, result.toString())
            }
            "$expr = $result"
        }

        toolRegistry.register(
            ToolRegistry.ToolDef(
                name = "echo",
                description = "回显输入内容(测试用)。",
                parameters = mapOf("text" to "要回显的文本"),
                required = setOf("text"),
                category = "built-in",
                riskLevel = ToolRiskLevel.SAFE,
            ),
        ) { args ->
            args["text"] ?: ""
        }
    }
}

/**
 * 简易计算器:支持 + - * / ( ) 和空格。
 * 不引入第三方表达式引擎,用递归下降解析。
 * 不用 javax.script(Nashorn 在 JDK 15+ 移除,Android 无)。
 */
private object Calculator {
    fun eval(input: String): Double {
        val chars = input.filterNot { it.isWhitespace() }.toCharArray()
        val pos = intArrayOf(0)
        val result = parseExpr(chars, pos)
        if (pos[0] != chars.size) throw IllegalArgumentException("cannot parse: ${input.substring(pos[0])}")
        return result
    }

    private fun parseExpr(chars: CharArray, pos: IntArray): Double {
        var v = parseTerm(chars, pos)
        while (pos[0] < chars.size) {
            when (chars[pos[0]]) {
                '+' -> {
                    pos[0]++
                    v += parseTerm(chars, pos)
                }
                '-' -> {
                    pos[0]++
                    v -= parseTerm(chars, pos)
                }
                else -> break
            }
        }
        return v
    }

    private fun parseTerm(chars: CharArray, pos: IntArray): Double {
        var v = parseFactor(chars, pos)
        while (pos[0] < chars.size) {
            when (chars[pos[0]]) {
                '*' -> {
                    pos[0]++
                    v *= parseFactor(chars, pos)
                }
                '/' -> {
                    pos[0]++
                    v /= parseFactor(chars, pos)
                }
                else -> break
            }
        }
        return v
    }

    private fun parseFactor(chars: CharArray, pos: IntArray): Double {
        if (pos[0] >= chars.size) throw IllegalArgumentException("unexpected end of expression")
        if (chars[pos[0]] == '-') {
            pos[0]++
            return -parseFactor(chars, pos)
        }
        if (chars[pos[0]] == '(') {
            pos[0]++
            val v = parseExpr(chars, pos)
            if (pos[0] >= chars.size || chars[pos[0]] != ')') throw IllegalArgumentException("missing closing parenthesis")
            pos[0]++
            return v
        }
        val start = pos[0]
        while (pos[0] < chars.size && (chars[pos[0]].isDigit() || chars[pos[0]] == '.')) pos[0]++
        if (start == pos[0]) throw IllegalArgumentException("expected number, got: ${chars[pos[0]]}")
        val len = pos[0] - start
        return String(chars, start, len).toDouble()
    }
}
