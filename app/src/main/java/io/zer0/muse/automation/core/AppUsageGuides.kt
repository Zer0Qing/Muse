package io.zer0.muse.automation.core

/** 界面确认后才提供语义导航，坐标和操作目标仍以当次读屏为准。 */
internal object AppUsageGuides {
    private data class Guide(
        val packageName: String,
        val landmarks: List<Set<String>>,
        val hint: String,
    )

    private val byPackage = listOf(
        Guide(
            packageName = "com.android.settings",
            landmarks = listOf(setOf("搜索设置", "搜尋設定", "Search settings")),
            hint = "查找系统条目时，可在设置搜索里输入用户所说的功能名。打开结果后，重新读屏确认页面标题。",
        ),
        Guide(
            packageName = "com.android.deskclock",
            landmarks = listOf(
                setOf("闹钟", "鬧鐘", "Alarm"),
                setOf("秒表", "碼錶", "Stopwatch"),
            ),
            hint = "按任务选择当前画面中的标签：指定时刻用闹钟，指定时长用计时器。查看已有记录时保留原计时状态。",
        ),
    ).associateBy(Guide::packageName)

    fun hintFor(screen: ScreenInfo): String? {
        if (screen.incompleteReason != null || screen.requiresUserAction()) return null
        // 后台屏可能只有控件树。仅当树内包名一致时才用它判定当前应用。
        val packageName = screen.packageName
            ?: screen.nodes.mapNotNull(UiNode::packageName).distinct().singleOrNull()
            ?: return null
        val guide = byPackage[packageName] ?: return null
        val labels = screen.nodes.asSequence()
            .filter { it.packageName == packageName && it.isEnabled && !it.isEditable }
            .flatMap { sequenceOf(it.text, it.contentDescription) }
            .filterNotNull()
            .map { it.trim().lowercase() }
            .toSet()
        return guide.hint.takeIf {
            guide.landmarks.all { alternatives -> alternatives.any { it.lowercase() in labels } }
        }
    }
}
