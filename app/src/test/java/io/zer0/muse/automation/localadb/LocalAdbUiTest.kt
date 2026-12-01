package io.zer0.muse.automation.localadb

import io.zer0.ai.core.ToolDefinition
import io.zer0.muse.tools.ToolExposurePolicy
import io.zer0.muse.tools.ToolPermissionResolver
import io.zer0.muse.tools.ToolRiskLevel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = android.app.Application::class)
class LocalAdbUiTest {
    @Test
    fun onlyMuseOnTheDefaultDisplayIsAccepted() {
        val muse = "mCurrentFocus=Window{e447 u0 io.zer0.muse/io.zer0.muse.MainActivity}"
        val settings = "mCurrentFocus=Window{817c u0 com.android.settings/.Settings}"
        assertEquals("e447 u0 io.zer0.muse/io.zer0.muse.MainActivity", museFocusedWindow(muse, PACKAGE))
        assertNull(museFocusedWindow(settings, PACKAGE))
        assertNull(museFocusedWindow("$muse\n$settings", PACKAGE))
        assertNull(museFocusedWindow("mTopFocusedDisplayId=3\n$muse", PACKAGE))
        assertNull(museFocusedWindow(muse.replace("u0 io.zer0.muse/", "u0 fake.io.zer0.muse/"), PACKAGE))
    }

    @Test
    fun readableNodesExcludePasswordSubtreesAndForeignWindows() {
        val button = """<node package="$PACKAGE" text=" Continue " enabled="true" clickable="true" bounds="[10,20][40,80]" />"""
        val sensitive = """<node package="$PACKAGE" text="" password="true"><node package="$PACKAGE" text="secret" /></node>"""
        val tree = requireNotNull(parseLocalAdbNodes("<hierarchy>$sensitive$button</hierarchy>", PACKAGE))
        val node = tree.single()
        assertEquals("Continue", node.label)
        assertTrue(node.clickable)
        assertEquals(25, node.bounds.centerX)
        assertEquals(50, node.bounds.centerY)
        val foreign = """<node package="com.android.settings" text="Foreign" />"""
        assertNull(parseLocalAdbNodes("<hierarchy>$button$foreign</hierarchy>", PACKAGE))
        assertNull(parseLocalAdbNodes("<hierarchy>$button", PACKAGE))
    }

    @Test
    fun toolParametersCannotSpecifyShellCommandsOrRawCoordinates() {
        val observation = "00000000-0000-0000-0000-000000000000"
        assertEquals(LocalAdbUiCommand.Read, LocalAdbUiCommand.parse(mapOf("action" to "read")))
        assertEquals(
            LocalAdbUiCommand.Tap(observation, 2),
            LocalAdbUiCommand.parse(mapOf("action" to "tap", "observation" to observation, "node" to "2")),
        )
        assertNull(LocalAdbUiCommand.parse(mapOf("action" to "tap", "node" to "2")))
        assertNull(LocalAdbUiCommand.parse(mapOf("action" to "tap", "observation" to observation, "x" to "1", "y" to "2")))
        assertNull(LocalAdbUiCommand.parse(mapOf("action" to "shell")))
        assertFalse(LocalWirelessDebugging.validPort(5555))
        assertFalse(LocalWirelessDebugging.validPort(65536))
        assertTrue(LocalWirelessDebugging.validPort(37123))
    }

    @Test
    fun ordinaryChatDoesNotExposeTheDebugToolButAnExplicitRequestDoes() {
        val names = (1..24).map { "fixture_tool_$it" } + LOCAL_ADB_UI_TOOL
        val tools = names.map { ToolDefinition(it, it, """{"type":"object"}""") }
        assertFalse(ToolExposurePolicy.filterToolsForRequest("你好", tools).any { it.name == LOCAL_ADB_UI_TOOL })
        assertTrue(
            ToolExposurePolicy.filterToolsForRequest("用本机无线调试查看 Muse", tools)
                .any { it.name == LOCAL_ADB_UI_TOOL },
        )
        assertEquals(ToolRiskLevel.HIGH, ToolPermissionResolver.riskLevelFor(LOCAL_ADB_UI_TOOL))
    }

    private companion object {
        const val PACKAGE = "io.zer0.muse"
    }
}
