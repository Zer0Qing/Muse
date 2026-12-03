package io.zer0.muse.diagnostic

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.zip.ZipFile

/**
 * 诊断导出包的打包内容验证。
 *
 * 重点不是 zip 格式,而是「用户点一下导出,后台唤醒状态也会一起过来」这条链路:
 * [DiagnosticExporter.buildDiagnosticZip] 必须把 background-work.txt 放进包里,
 * 快照保留后台调度状态并排除采集异常原文。
 *
 * 采集本身在测试环境必然失败(没有 Koin、WorkManager 未初始化),这正好覆盖
 * 「采集失败不影响整包导出」这条降级路径。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class DiagnosticExporterZipTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    private fun entriesOf(zip: File): Map<String, String> = ZipFile(zip).use { zipFile ->
        zipFile.entries().asSequence()
            .filter { entry -> !entry.isDirectory }
            .associate { entry -> entry.name to zipFile.getInputStream(entry).bufferedReader().readText() }
    }

    @Test
    fun `diagnostic zip carries the background work snapshot`() = runBlocking {
        val zip = checkNotNull(DiagnosticExporter.buildDiagnosticZip(context))
        try {
            val entries = entriesOf(zip)
            assertTrue("缺少设备信息", entries.containsKey("device-info.txt"))
            assertTrue("缺少后台唤醒快照", entries.containsKey("background-work.txt"))
            val snapshot = entries.getValue("background-work.txt")
            assertTrue("快照缺少表头", snapshot.startsWith("# Muse 后台唤醒快照"))
            assertTrue("快照缺少任务计数", snapshot.contains("work_count="))
            assertTrue("快照缺少采集状态", snapshot.contains("collection="))
            assertFalse(snapshot.contains("work_manager_error="))
        } finally {
            zip.delete()
        }
    }

    @Test
    fun `archive projects persisted traces instead of copying private fields`() = runBlocking {
        GenerationTrace.init(context)
        GenerationTrace.clearForTest()
        try {
            GenerationTrace.noteStreamEnd("done", "private-finish-detail")
            GenerationTrace.record(
                GenerationTrace.GenerationSummary(
                    sessionId = "private-session",
                    modelId = "private-model@sample.invalid",
                    providerType = "OPENAI",
                    outcome = "completed",
                    elapsedMs = 125,
                    ttftMs = 42,
                    contentChars = 98,
                    reasoningChars = 32,
                    toolCallCount = 1,
                    round = 1,
                    uiFlushCount = 3,
                ),
            )
            val zip = checkNotNull(DiagnosticExporter.buildDiagnosticZip(context))
            try {
                val entries = entriesOf(zip)
                assertEquals(setOf("device-info.txt", "background-work.txt", "generation-trace.jsonl"), entries.keys)
                val trace = entries.getValue("generation-trace.jsonl")
                assertTrue(trace.contains("\"elapsedMs\":125"))
                assertTrue(trace.contains("\"providerType\":\"OPENAI\""))
                assertTrue(trace.contains("\"finishReason\":\"other\""))
                assertFalse(trace.contains("private-"))
                assertFalse(trace.contains("sessionHash"))
                assertFalse(trace.contains("modelId"))
            } finally {
                zip.delete()
            }
        } finally {
            GenerationTrace.clearForTest()
        }
    }
}
