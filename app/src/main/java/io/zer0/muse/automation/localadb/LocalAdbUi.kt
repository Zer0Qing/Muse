package io.zer0.muse.automation.localadb

import android.util.Xml
import io.zer0.common.Logger
import io.zer0.muse.tools.ToolRegistry
import io.zer0.muse.tools.ToolRiskLevel
import java.io.IOException
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserException

internal const val LOCAL_ADB_UI_TOOL = "screen_muse_local_debug"

internal sealed interface LocalAdbUiCommand {
    data object Read : LocalAdbUiCommand
    data class Tap(val observation: String, val node: Int) : LocalAdbUiCommand
    data class Back(val observation: String) : LocalAdbUiCommand

    companion object {
        fun parse(args: Map<String, String>): LocalAdbUiCommand? {
            val observation = args["observation"]?.takeIf { it.length == 36 }
            return when (args["action"]) {
                "read" -> Read
                "tap" -> {
                    val node = args["node"]?.toIntOrNull()?.takeIf { it in 1..MAX_NODES } ?: return null
                    Tap(observation ?: return null, node)
                }
                "back" -> Back(observation ?: return null)
                else -> null // The model supplied an unsupported operation.
            }
        }
    }
}

internal fun registerLocalAdbUiTool(
    registry: ToolRegistry,
    debugging: LocalWirelessDebugging,
    automationEnabled: suspend () -> Boolean,
) {
    registry.registerWithContext(
        ToolRegistry.ToolDef(
            name = LOCAL_ADB_UI_TOOL,
            description = "用本机无线调试操作 Muse 当前界面。仅限 Muse 在前台时使用。先 read，再用同次读屏返回的 observation " +
                "和可点击控件序号执行 tap，或用 observation 执行 back。每次动作后重新 read 核对结果。需用户先在自动化设置连接。",
            parameters = mapOf(
                "action" to "read 读屏、tap 点击控件、back 返回",
                "observation" to "仅 tap 或 back 使用，同一会话最近读屏返回的 observation",
                "node" to "仅 tap 使用，读屏显示的可点击控件序号",
            ),
            required = setOf("action"),
            parameterTypes = mapOf("node" to "integer"),
            parameterEnums = mapOf("action" to listOf("read", "tap", "back")),
            riskLevel = ToolRiskLevel.HIGH,
        ),
    ) { args, context ->
        val sessionId = context.sessionId?.takeIf { it.isNotBlank() }
        if (sessionId == null || context.isSubagentContext) {
            return@registerWithContext "请在 Muse 的前台会话使用本机无线调试。"
        }
        if (!automationEnabled()) return@registerWithContext "屏幕自动化已关闭。"
        val command = LocalAdbUiCommand.parse(args)
            ?: return@registerWithContext "操作无效。请先读屏并使用返回的控件序号。"
        debugging.execute(sessionId, command)
    }
}

internal data class LocalAdbScreen(val window: String, val nodes: List<LocalAdbNode>)
internal data class LocalAdbNode(val label: String, val clickable: Boolean, val bounds: LocalAdbBounds)
internal data class LocalAdbBounds(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    val centerX: Int get() = left + (right - left) / 2
    val centerY: Int get() = top + (bottom - top) / 2
}

private const val MAX_NODES = 40
private val whitespacePattern = Regex("\\s+")
private val displayPattern = Regex("(?m)^\\s*mTopFocusedDisplayId=(\\d+)\\s*$")
private val focusPattern = Regex("(?m)^\\s*mCurrentFocus=Window\\{([^}]+)}")
private val componentPattern = Regex("(?<=\\s)([A-Za-z0-9_.]+)/[A-Za-z0-9_.$]+(?=\\s|$)")
private val boundsPattern = Regex("\\[([0-9]{1,5}),([0-9]{1,5})]\\[([0-9]{1,5}),([0-9]{1,5})]")

internal fun museFocusedWindow(dump: String, packageName: String): String? {
    if (displayPattern.findAll(dump).any { it.groupValues[1] != "0" }) return null
    val windows = focusPattern.findAll(dump).map { it.groupValues[1] }.distinct().toList()
    val window = windows.singleOrNull() ?: return null
    return window.takeIf { componentPattern.find(window)?.groupValues?.get(1) == packageName }
}

internal fun parseLocalAdbNodes(xml: String, packageName: String): List<LocalAdbNode>? {
    val nodes = mutableListOf<LocalAdbNode>()
    var insideHierarchy = false
    var closedHierarchy = false
    var protectedDepth: Int? = null
    return try {
        val parser = Xml.newPullParser().apply { setInput(xml.reader()) }
        while (parser.next() != XmlPullParser.END_DOCUMENT) {
            if (parser.eventType == XmlPullParser.END_TAG && parser.depth == 1 && parser.name == "hierarchy") {
                closedHierarchy = true
            }
            if (parser.eventType == XmlPullParser.END_TAG && parser.depth == protectedDepth) {
                protectedDepth = null
            }
            if (parser.eventType != XmlPullParser.START_TAG) continue
            if (parser.depth == 1) {
                if (insideHierarchy || parser.name != "hierarchy") return null
                insideHierarchy = true
            }
            if (parser.name != "node") continue
            if (parser.getAttributeValue(null, "package") != packageName) return null
            if (protectedDepth != null) continue
            if (parser.getAttributeValue(null, "password") == "true") {
                protectedDepth = parser.depth
                continue
            }
            val label = parser.getAttributeValue(null, "text").orEmpty().ifBlank {
                parser.getAttributeValue(null, "content-desc").orEmpty()
            }.trim().replace(whitespacePattern, " ").take(120)
            val bounds = parseBounds(parser.getAttributeValue(null, "bounds").orEmpty())
            if (label.isBlank() || bounds == null || nodes.size >= MAX_NODES) continue
            val clickable = parser.getAttributeValue(null, "clickable") == "true" &&
                parser.getAttributeValue(null, "enabled") == "true"
            nodes += LocalAdbNode(label, clickable, bounds)
        }
        if (closedHierarchy) nodes else null
    } catch (e: XmlPullParserException) {
        Logger.w("LocalWirelessDebug", "Could not parse the device UI tree")
        null
    } catch (e: IOException) {
        Logger.w("LocalWirelessDebug", "Could not read the device UI tree")
        null
    }
}

private fun parseBounds(value: String): LocalAdbBounds? {
    val (left, top, right, bottom) = boundsPattern.matchEntire(value)?.destructured ?: return null
    val bounds = LocalAdbBounds(left.toInt(), top.toInt(), right.toInt(), bottom.toInt())
    return bounds.takeIf { it.left < it.right && it.top < it.bottom }
}
