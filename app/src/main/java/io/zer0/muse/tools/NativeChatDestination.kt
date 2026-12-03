package io.zer0.muse.tools

internal sealed interface NativeChatDestination {
    val path: String

    enum class Page(override val path: String, val linkLabel: String) : NativeChatDestination {
        DIAGNOSTICS("diagnostics", "打开运行诊断"),
        MODEL_SETTINGS("model_settings", "打开模型设置"),
        AGENT_SETTINGS("agent_settings", "打开助手设置"),
        SCHEDULED_TASKS("scheduled_tasks", "打开定时任务"),
        ARTIFACTS("artifacts", "打开产物库"),
    }

    data class Artifact(val id: String) : NativeChatDestination {
        override val path: String get() = "artifact/$id"
    }

    data class Task(val id: String) : NativeChatDestination {
        override val path: String get() = "task/$id"
    }

    val url: String get() = "$PREFIX$path"

    val markdownLabel: String get() = when (this) {
        is Page -> linkLabel
        is Artifact -> "查看产物"
        is Task -> "查看任务"
    }

    companion object {
        const val TOOL_NAME = "suggest_native_page"
        private const val PREFIX = "muse://open/"
        private val identifier = Regex("[A-Za-z0-9_-]{1,96}")
        val targets: List<String> get() = Page.entries.map { it.path } + listOf("artifact", "task")

        fun isNativeUrl(url: String): Boolean = url.startsWith("muse:", ignoreCase = true)

        fun parse(url: String): NativeChatDestination? {
            if (!url.startsWith(PREFIX)) return null
            val path = url.removePrefix(PREFIX)
            val target = path.substringBefore('/')
            val id = path.substringAfter('/', missingDelimiterValue = "")
            return fromTarget(target, id.takeIf { it.isNotEmpty() })?.takeIf { it.url == url }
        }

        fun fromTarget(target: String, id: String?): NativeChatDestination? {
            if (id == null) return Page.entries.firstOrNull { it.path == target }
            if (!identifier.matches(id)) return null
            return when (target) {
                "artifact" -> Artifact(id)
                "task" -> Task(id)
                else -> null
            }
        }
    }
}
