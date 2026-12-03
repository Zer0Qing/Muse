package io.zer0.muse.automation.core

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppUsageGuidesTest {
    @Test
    fun settingsUsesTheObservedSearchControl() {
        val screen = ScreenInfo(
            packageName = SETTINGS,
            nodes = listOf(UiNode(contentDescription = "Search settings", packageName = SETTINGS)),
        )

        assertTrue(screen.toSummary(maxNodes = 1).contains("应用使用指南：查找系统条目"))
        assertNull(AppUsageGuides.hintFor(screen.copy(nodes = emptyList())))
        assertNull(AppUsageGuides.hintFor(screen.copy(packageName = "com.example.settings")))
    }

    @Test
    fun isolatedDisplayUsesAPackageOnlyWhenItsTreeAgrees() {
        val screen = ScreenInfo(
            source = "shell-display:8",
            nodes = listOf(
                UiNode(text = " 闹钟 ", packageName = CLOCK),
                UiNode(contentDescription = "Stopwatch", packageName = CLOCK),
            ),
        )

        assertTrue(screen.toSummary().contains("指定时长用计时器"))
        assertNull(AppUsageGuides.hintFor(screen.copy(nodes = screen.nodes.take(1))))
        val mixedTree = screen.copy(nodes = screen.nodes + UiNode(text = "弹窗", packageName = "com.example.other"))
        assertNull(AppUsageGuides.hintFor(mixedTree))
    }

    @Test
    fun protectedIncompleteAndForeignControlsNeverTriggerTheGuide() {
        val landmark = UiNode(text = "搜索设置", packageName = SETTINGS)
        val screen = ScreenInfo(packageName = SETTINGS, nodes = listOf(landmark))
        val unavailableScreens = listOf(
            screen.copy(incompleteReason = "控件树中断"),
            screen.copy(nodes = screen.nodes + UiNode(isProtectedInput = true, packageName = SETTINGS)),
            screen.copy(nodes = screen.nodes + UiNode(packageName = "com.android.permissioncontroller")),
            screen.copy(nodes = listOf(landmark.copy(packageName = "com.example.other"))),
            screen.copy(nodes = listOf(landmark.copy(isEditable = true))),
        )

        unavailableScreens.forEach { assertFalse(it.toSummary().contains("应用使用指南")) }
    }

    private companion object {
        const val SETTINGS = "com.android.settings"
        const val CLOCK = "com.android.deskclock"
    }
}
