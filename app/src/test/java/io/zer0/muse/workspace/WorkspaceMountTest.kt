package io.zer0.muse.workspace

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import io.zer0.muse.tools.TerminalExecTool
import io.zer0.muse.tools.ToolExecutionContext
import io.zer0.muse.tools.ToolRegistry
import io.zer0.muse.tools.ToolRiskLevel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeNoException
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 工作区挂载层回归测试。
 *
 * 覆盖：默认挂载可用、路径前缀解析、只读挂载拒绝写、越界路径拒绝、
 * 会话可见范围限制、标识校验与移除。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class WorkspaceMountTest {

    private lateinit var manager: WorkspaceManager

    private lateinit var context: Context

    /** 一个外部目录，用来模拟「用户自己选的一块地方」。 */
    private lateinit var externalDir: File

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        manager = WorkspaceManager(context)
        externalDir = File(context.filesDir, "external-doc").apply { mkdirs() }
    }

    /** 挂一块只读的外部目录。 */
    private suspend fun mountReadOnly(id: String = "docs"): WorkspaceMount {
        val mount = WorkspaceMount(
            id = id,
            label = "文档",
            provider = MountProvider.LOCAL,
            rootPath = externalDir.absolutePath,
            capabilities = WorkspaceMount.READ_ONLY_CAPABILITIES,
            createdAt = System.currentTimeMillis(),
        )
        val result = manager.upsertMount(mount)
        assertTrue("挂载应成功: $result", result is WorkspaceMountStore.MountStoreResult.Success)
        return mount
    }

    @Test
    fun restoredWorkspaceRulesRetainRestrictionsAndReplaceRevocationTokens() = runTest {
        val bindings = WorkspaceSessionBindingStore(context)
        bindings.replaceScope("denied", emptySet())
        bindings.replaceScope("limited", setOf("main"))
        val snapshot = bindings.backupSnapshot()
        File(context.filesDir, "workspace_session_mounts.json").delete()
        bindings.restoreSnapshot(snapshot, setOf("denied", "limited"))
        assertEquals(emptySet<String>(), bindings.allowedMountIds("denied"))
        assertEquals(setOf("main"), bindings.allowedMountIds("limited"))
        bindings.restoreSnapshot(null, setOf("legacy"))
        assertEquals(emptySet<String>(), bindings.allowedMountIds("legacy"))
    }

    @Test
    fun defaultMountIsAlwaysPresent() = runTest {
        val mounts = manager.mounts()
        assertEquals(2, mounts.size)
        assertEquals(WorkspaceMount.MAIN_ID, mounts.first().id)
        assertTrue(mounts.first().canWrite)
    }

    @Test
    fun removingTheLastAllowedMountKeepsTheConversationRestricted() = runTest {
        val mount = mountReadOnly()
        assertTrue(manager.setSessionMounts("limited", setOf(mount.id)))
        val root = manager.listDir("", manager.sessionMountIds("limited")) as WorkspaceManager.ListResult.Success
        assertEquals(listOf(mount.id), root.entries.map { it.mountId })
        val reopened = WorkspaceManager(context)
        assertTrue(reopened.removeMount(mount.id))
        assertNull(manager.findMount(mount.id))
        assertEquals(emptySet<String>(), manager.sessionMountIds("limited"))
        assertNull(manager.sessionMountIds("other"))
        assertTrue(manager.listDir("docs:/") is WorkspaceManager.ListResult.Error)
        assertTrue(manager.upsertMount(mount) is WorkspaceMountStore.MountStoreResult.Success)
        assertTrue(manager.listDir("docs:/", manager.sessionMountIds("limited")) is WorkspaceManager.ListResult.Error)
    }

    @Test
    fun safRegistrationDowngradesToConfirmedReadAccessAndReauthorizesTheSameId() = runTest {
        val uri = Uri.parse("content://example.documents/tree/notes")
        val grants = FakeTreeGrants(offered = TREE_READ)
        val workspace = WorkspaceManager(context, grants)

        val created = workspace.registerSafDirectory(uri, "notes", "Notes")
        assertTrue(created is WorkspaceMountStore.MountStoreResult.Success)
        val readOnly = requireNotNull(workspace.findMount("notes"))
        assertTrue(readOnly.canRead)
        assertFalse(readOnly.canWrite)
        assertEquals(TREE_READ, readOnly.ownedGrantModes)
        assertTrue(workspace.setSessionMounts("limited", setOf(readOnly.id)))

        grants.held = 0
        assertTrue(requireNotNull(workspace.findMount("notes")).capabilities.isEmpty())
        assertTrue(workspace.listDir("notes:/") is WorkspaceManager.ListResult.Error)
        grants.offered = TREE_READ or TREE_WRITE
        assertTrue(workspace.registerSafDirectory(uri, "other-id", "Notes") is WorkspaceMountStore.MountStoreResult.Success)
        assertTrue(requireNotNull(workspace.findMount("notes")).canWrite)
        assertNull(workspace.findMount("other-id"))
        assertEquals(setOf("notes"), workspace.sessionMountIds("limited"))
    }

    @Test
    fun removingSafMountReleasesOnlyItsOwnPersistedModes() = runTest {
        val uri = Uri.parse("content://example.documents/tree/notes")
        val grants = FakeTreeGrants(offered = TREE_READ or TREE_WRITE).apply { held = TREE_READ }
        val workspace = WorkspaceManager(context, grants)
        assertTrue(workspace.registerSafDirectory(uri, "notes", "Notes") is WorkspaceMountStore.MountStoreResult.Success)
        assertEquals(TREE_WRITE, workspace.findMount("notes")?.ownedGrantModes)

        grants.rejectRelease = true
        assertFalse(workspace.removeMount("notes"))
        assertNotNull(workspace.findMount("notes"))
        grants.rejectRelease = false
        assertTrue(workspace.removeMount("notes"))
        assertNull(workspace.findMount("notes"))
        assertEquals(TREE_READ, grants.held)
    }

    @Test
    fun legacyToolsAndCommandLaunchesRespectAnExplicitEmptyScope() = runTest {
        val registry = ToolRegistry(context)
        var calls = 0
        registry.register(ToolRegistry.ToolDef("terminal_exec", "Test terminal", emptyMap(), riskLevel = ToolRiskLevel.HIGH)) {
            calls++
            "started"
        }
        registry.register(ToolRegistry.ToolDef("read_file", "Test file reader", emptyMap(), riskLevel = ToolRiskLevel.SAFE)) {
            calls++
            "read"
        }
        assertTrue(manager.replaceSessionMountScope("limited", emptySet()))
        val limited = ToolExecutionContext(scope = "main", spaceId = "default", sessionId = "limited")
        val other = limited.copy(sessionId = "other")
        val bindings = WorkspaceSessionBindingStore(context)
        assertTrue(registry.execute("terminal_exec", emptyMap(), limited).isError)
        assertTrue(registry.execute("read_file", emptyMap(), limited).isError)
        assertNull(bindings.startUnrestrictedCommand("limited") { "started" })
        assertFalse(registry.execute("terminal_exec", emptyMap(), other).isError)
        assertFalse(registry.execute("read_file", emptyMap(), other).isError)
        assertEquals(2, calls)
        assertTrue(manager.replaceSessionMountScope("limited", null))
        assertEquals("started", bindings.startUnrestrictedCommand("limited") { "started" })
    }

    @Test
    fun revocationStopsOnlyTheBoundSessionAndNeverReleasesItsOldResult() = runTest {
        val bindings = WorkspaceSessionBindingStore(context)
        val affectedProcess = FakeTerminalProcess()
        val otherProcess = FakeTerminalProcess()
        val affectedStarted = CompletableDeferred<Unit>()
        val otherStarted = CompletableDeferred<Unit>()
        val finishCollection = CompletableDeferred<Unit>()
        val affected = async {
            bindings.withUnrestrictedProcess("affected", { affectedProcess }) { _, revoked ->
                affectedStarted.complete(Unit)
                finishCollection.await()
                assertTrue(revoked.isCompleted)
                "old output"
            }
        }
        val other = async {
            bindings.withUnrestrictedProcess("other", { otherProcess }) { _, revoked ->
                otherStarted.complete(Unit)
                finishCollection.await()
                assertFalse(revoked.isCompleted)
                "other output"
            }
        }
        affectedStarted.await()
        otherStarted.await()

        assertTrue(manager.replaceSessionMountScope("affected", emptySet()))
        assertFalse(affectedProcess.isAlive())
        assertTrue(otherProcess.isAlive())
        assertTrue(manager.replaceSessionMountScope("affected", null))
        finishCollection.complete(Unit)

        assertNull(affected.await())
        assertEquals("other output", other.await())
    }

    @Test
    fun revokedTerminalToolReturnsAnErrorAndDiscardsSpilledOutput() = runTest {
        val bindings = WorkspaceSessionBindingStore(context)
        val outputDirectory = File(context.filesDir, "terminal-scope-test")
        val process = FakeTerminalProcess("private output\n".repeat(2_000), running = false)
        val captured = CompletableDeferred<Unit>()
        val finishCollection = CompletableDeferred<Unit>()
        val result = async {
            TerminalExecTool.execute(mapOf("command" to "echo"), externalDir, outputDirectory) { _, collect ->
                bindings.withUnrestrictedProcess("limited", { process }) { current, revoked ->
                    val outcome = collect(current, revoked)
                    captured.complete(Unit)
                    finishCollection.await()
                    outcome
                }
            }
        }
        captured.await()
        assertEquals(1, outputDirectory.listFiles()?.size)
        assertTrue(manager.replaceSessionMountScope("limited", emptySet()))
        finishCollection.complete(Unit)

        val outcome = result.await()
        assertTrue(outcome.isError)
        assertEquals("workspace_directory_scope", outcome.details["errorType"])
        assertFalse(outcome.content.contains("private output"))
        assertTrue(outputDirectory.listFiles().orEmpty().isEmpty())
    }

    @Test
    fun exportRefusesAFileUriAndLeavesTheExistingDestinationIntact() = runTest {
        assertEquals(WorkspaceManager.OpResult.Success, manager.writeFile("report.txt", "new report"))
        val existing = File(externalDir, "report.txt").apply { writeText("previous report") }

        val result = manager.exportToNewDocument("report.txt", Uri.fromFile(existing))

        assertEquals(WorkspaceManager.FileExportResult.FAILED, result)
        assertEquals("previous report", existing.readText())
    }

    @Test
    fun scriptRevocationStopsOnlyTheBoundProcessAndDeletesItsUndeliveredOutputs() = runTest {
        val stopped = FakeTerminalProcess()
        val unaffected = FakeTerminalProcess()
        val firstReady = CompletableDeferred<Unit>()
        val secondReady = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        val firstFile = File(context.filesDir, "script-revoked-output.txt")
        val secondFile = File(context.filesDir, "script-unaffected-output.txt")
        val first = async {
            WorkspaceScriptScope.execute(context, "first-script") {
                WorkspaceScriptScope.useProcess({ stopped }) { _, scope ->
                    firstFile.writeText("unfinished")
                    requireNotNull(scope).trackOutput(firstFile)
                    firstReady.complete(Unit)
                    finish.await()
                    "First result"
                }
            }
        }
        val second = async {
            WorkspaceScriptScope.execute(context, "second-script") {
                WorkspaceScriptScope.useProcess({ unaffected }) { _, scope ->
                    secondFile.writeText("result")
                    requireNotNull(scope).trackOutput(secondFile)
                    secondReady.complete(Unit)
                    finish.await()
                    "Second result"
                }
            }
        }
        firstReady.await()
        secondReady.await()

        assertTrue(manager.replaceSessionMountScope("first-script", emptySet()))
        assertFalse(stopped.isAlive())
        assertTrue(unaffected.isAlive())
        assertTrue(manager.replaceSessionMountScope("first-script", null))
        finish.complete(Unit)
        assertNull(first.await())
        assertEquals("Second result", second.await())
        assertFalse(firstFile.exists())
        assertTrue(secondFile.exists())
    }

    @Test
    fun aScriptWaitingToLaunchCannotUseAReopenedScopeFromAnOlderInvocation() = runTest {
        val preparing = CompletableDeferred<Unit>()
        val allowLaunch = CompletableDeferred<Unit>()
        val launched = AtomicBoolean(false)
        val old = async {
            WorkspaceScriptScope.execute(context, "old-script") {
                preparing.complete(Unit)
                allowLaunch.await()
                WorkspaceScriptScope.useProcess(
                    launch = {
                        launched.set(true)
                        FakeTerminalProcess(running = false)
                    },
                    collect = { _, _ -> "unexpected output" },
                )
            }
        }
        preparing.await()

        assertTrue(manager.replaceSessionMountScope("old-script", emptySet()))
        assertNull(WorkspaceScriptScope.execute(context, "old-script") { "blocked" })
        assertTrue(manager.replaceSessionMountScope("old-script", null))
        allowLaunch.complete(Unit)

        assertNull(old.await())
        assertFalse(launched.get())
        assertEquals("new invocation", WorkspaceScriptScope.execute(context, "old-script") { "new invocation" })
    }

    @Test
    fun legacyWorkspaceBindingsUpgradeAndKeepTheRevocationTokenOnReopen() = runTest {
        val file = File(context.filesDir, "workspace_session_mounts.json")
        file.writeText("""{"legacy-session":[]}""")
        val store = WorkspaceSessionBindingStore(context)
        assertEquals(emptySet<String>(), store.allowedMountIds("legacy-session"))
        assertTrue(store.replaceScope("legacy-session", null))
        assertEquals(
            WorkspaceOutput.Revoked,
            store.withUnrestrictedOutput("legacy-session", "") { "legacy" },
        )
        assertTrue(store.replaceScope("legacy-session", emptySet()))
        assertTrue(store.replaceScope("legacy-session", null))
        val reopenedStore = WorkspaceSessionBindingStore(context)
        assertEquals(WorkspaceOutput.Revoked, reopenedStore.withUnrestrictedOutput("legacy-session", "") { "old" })
        assertEquals(
            WorkspaceOutput.Delivered("new"),
            WorkspaceScriptScope.execute(context, "legacy-session") {
                val scope = requireNotNull(kotlinx.coroutines.currentCoroutineContext()[WorkspaceScriptScope])
                reopenedStore.withUnrestrictedOutput("legacy-session", scope.authorizationToken) { "new" }
            },
        )
    }

    @Test
    fun revocationWhilePreparingTheScriptResponseDiscardsAlreadyCapturedOutput() = runTest {
        val captured = CompletableDeferred<Unit>()
        val publish = CompletableDeferred<Unit>()
        val output = File(context.filesDir, "script-pending-output.txt")
        val result = async {
            WorkspaceScriptScope.execute(context, "pending-script") {
                WorkspaceScriptScope.useProcess({ FakeTerminalProcess(running = false) }) { _, scope ->
                    output.writeText("private output")
                    requireNotNull(scope).trackOutput(output)
                }
                captured.complete(Unit)
                publish.await()
                "private output"
            }
        }
        captured.await()
        assertTrue(output.exists())
        assertTrue(manager.replaceSessionMountScope("pending-script", emptySet()))
        publish.complete(Unit)

        assertNull(result.await())
        assertFalse(output.exists())
    }

    @Test
    fun previewDoesNotReturnATruncatedCopyOfAnOversizedFile() = runTest {
        assertEquals(WorkspaceManager.OpResult.Success, manager.writeFile("sample.txt", "four"))
        assertNull(manager.readPreviewBytes("sample.txt", maxBytes = 3))
        assertEquals("four", manager.readPreviewBytes("sample.txt", maxBytes = 4)?.decodeToString())
    }

    private class FakeTerminalProcess(stdout: String = "", running: Boolean = true) : Process() {
        private val live = AtomicBoolean(running)
        private val output = ByteArrayInputStream(stdout.encodeToByteArray())

        override fun getOutputStream() = ByteArrayOutputStream()
        override fun getInputStream() = output
        override fun getErrorStream() = ByteArrayInputStream(ByteArray(0))
        override fun waitFor(): Int = exitValue()
        override fun exitValue(): Int {
            if (isAlive()) throw IllegalThreadStateException("Process is still running")
            return 0
        }
        override fun isAlive(): Boolean = live.get()
        override fun destroy() {
            live.set(false)
        }
        override fun destroyForcibly(): Process = apply { destroy() }
    }

    private class FakeTreeGrants(var offered: Int) : WorkspaceTreeGrants {
        var held = 0
        var rejectRelease = false

        override fun modes(uri: Uri): Int = held

        override fun persist(uri: Uri, modes: Int) {
            if ((modes and offered) != modes) throw SecurityException("Requested modes unavailable")
            held = held or modes
        }

        override fun release(uri: Uri, modes: Int) {
            if (rejectRelease) throw SecurityException("Release failed")
            held = held and modes.inv()
        }
    }

    @Test
    fun builtInToolOutputsMountIsListedReadOnly() = runTest {
        val mounts = manager.mounts()
        val toolOutputs = mounts.first { it.id == WorkspaceMountStore.TOOL_OUTPUTS_MOUNT_ID }
        assertTrue("内置工具输出挂载应可列出", toolOutputs.canList)
        assertTrue("内置工具输出挂载应可读取", toolOutputs.canRead)
        assertTrue("内置工具输出挂载不可写", toolOutputs.isReadOnly)
        assertTrue("内置挂载应标记为系统项", toolOutputs.system)
    }

    @Test
    fun defaultRootViewListsToolOutputsMount() = runTest {
        val result = manager.listDir("")
        assertTrue("列默认根目录应成功: $result", result is WorkspaceManager.ListResult.Success)
        val paths = (result as WorkspaceManager.ListResult.Success).entries.map { it.relativePath }
        assertTrue("默认根视图应包含工具输出挂载: $paths", paths.contains("tool_outputs:/"))
    }

    /**
     * 条目必须自带「自己在哪块挂载上」。
     *
     * 删除确认的文案分流全押在这三个字段上：默认工作区里删的多半是导入副本，
     * 用户自己挂进来的目录删下去就是手机上的原文件。界面拿不到这个信息，
     * 就只能用一句「不可撤销」把两种相反的风险说成同一件事。
     */
    @Test
    fun entriesCarryTheirMountIdentity() = runTest {
        File(manager.rootDir, "note.txt").writeText("导入副本示例", Charsets.UTF_8)
        val mount = WorkspaceMount(
            id = "photos",
            label = "相册",
            provider = MountProvider.LOCAL,
            rootPath = externalDir.absolutePath,
            capabilities = WorkspaceMount.DEFAULT_CAPABILITIES,
            createdAt = System.currentTimeMillis(),
        )
        assertTrue("用户挂载应成功", manager.upsertMount(mount) is WorkspaceMountStore.MountStoreResult.Success)

        val entries = (manager.listDir("") as WorkspaceManager.ListResult.Success).entries
        val mainEntry = entries.first { it.name == "note.txt" }
        assertEquals("默认工作区的条目应归到 main", WorkspaceMount.MAIN_ID, mainEntry.mountId)
        assertTrue("默认工作区是系统内置挂载", mainEntry.mountSystem)

        val mountEntry = entries.first { it.relativePath == "photos:/" }
        assertTrue("用户自己挂的目录不能算系统挂载", !mountEntry.mountSystem)
        assertEquals("删除确认要说清是哪块目录，得带上展示名", "相册", mountEntry.mountLabel)
    }

    @Test
    fun toolOutputsMountRejectsWrite() = runTest {
        val result = manager.writeFile("tool_outputs:/a.txt", "x")
        assertTrue("内置工具输出挂载必须拒绝写入: $result", result is WorkspaceManager.OpResult.Error)
        assertTrue("提示里应说明只读: $result", (result as WorkspaceManager.OpResult.Error).message.contains("只读"))
    }

    @Test
    fun toolOutputFilesAreReadableThroughTheMount() = runTest {
        val dir = File(context.filesDir, WorkspaceMountStore.TOOL_OUTPUTS_MOUNT_ID).apply { mkdirs() }
        File(dir, "capture.txt").writeText("工具长输出", Charsets.UTF_8)
        val result = manager.readFile("tool_outputs:/capture.txt")
        assertTrue("工具输出挂载应可读: $result", result is WorkspaceManager.ReadResult.Success)
        assertEquals("工具长输出", (result as WorkspaceManager.ReadResult.Success).content)
    }

    @Test
    fun builtInToolOutputsMountCannotBeRemovedOrRenamed() = runTest {
        val id = WorkspaceMountStore.TOOL_OUTPUTS_MOUNT_ID
        assertTrue("内置挂载不可删除", !manager.removeMount(id))
        val renamed = WorkspaceMount(
            id = id,
            label = "改名试试",
            provider = MountProvider.LOCAL,
            rootPath = externalDir.absolutePath,
        )
        val upsert = manager.upsertMount(renamed)
        assertTrue("内置挂载不可改名: $upsert", upsert is WorkspaceMountStore.MountStoreResult.Error)
        assertTrue("内置挂载应仍在列表里", manager.mounts().any { it.id == id })
    }

    @Test
    fun pathWithoutPrefixResolvesToDefaultMount() = runTest {
        val write = manager.writeFile("note.txt", "hello")
        assertTrue("写入应成功: $write", write is WorkspaceManager.OpResult.Success)
        val direct = manager.readFile("note.txt")
        val prefixed = manager.readFile("main:/note.txt")
        assertEquals(
            (direct as WorkspaceManager.ReadResult.Success).content,
            (prefixed as WorkspaceManager.ReadResult.Success).content,
        )
    }

    @Test
    fun `writeIfSnapshot refuses to overwrite a changed file`() = runTest {
        manager.writeFile("notes.md", "original")
        val expected = WorkspaceManager.WriteSnapshot.Existing("original")
        manager.writeFile("notes.md", "changed by user")

        val result = manager.writeFileIfSnapshot("notes.md", expected, "candidate")

        assertTrue("changed snapshot must be refused: $result", result is WorkspaceManager.OpResult.Error)
        val current = manager.readFile("notes.md") as WorkspaceManager.ReadResult.Success
        assertEquals("changed by user", current.content)
    }

    @Test
    fun `writeIfSnapshot creates a file only while it is still missing`() = runTest {
        val expected = WorkspaceManager.WriteSnapshot.Missing
        val first = manager.writeFileIfSnapshot("new.md", expected, "candidate")
        val retry = manager.writeFileIfSnapshot("new.md", expected, "stale candidate")

        assertTrue("missing target should accept the candidate", first is WorkspaceManager.OpResult.Success)
        assertTrue("the same missing snapshot cannot overwrite a newly created file", retry is WorkspaceManager.OpResult.Error)
        val current = manager.readFile("new.md") as WorkspaceManager.ReadResult.Success
        assertEquals("candidate", current.content)
    }

    @Test
    fun readOnlyMountRejectsWrite() = runTest {
        mountReadOnly()
        val result = manager.writeFile("docs:/a.txt", "x")
        assertTrue("只读挂载必须拒绝写入: $result", result is WorkspaceManager.OpResult.Error)
        val message = (result as WorkspaceManager.OpResult.Error).message
        assertTrue("提示里应说明只读: $message", message.contains("只读"))
    }

    @Test
    fun readOnlyMountStillAllowsRead() = runTest {
        mountReadOnly()
        File(externalDir, "a.txt").writeText("来自外部目录", Charsets.UTF_8)
        val result = manager.readFile("docs:/a.txt")
        assertTrue("只读挂载应可读: $result", result is WorkspaceManager.ReadResult.Success)
        assertEquals("来自外部目录", (result as WorkspaceManager.ReadResult.Success).content)
    }

    @Test
    fun parentSegmentIsRejected() = runTest {
        mountReadOnly()
        val result = manager.readFile("docs:/../escape.txt")
        assertTrue("含 .. 的路径必须拒绝: $result", result is WorkspaceManager.ReadResult.Error)
    }

    @Test
    fun listDirShowsMountPrefixedPaths() = runTest {
        mountReadOnly()
        File(externalDir, "inner").mkdirs()
        val result = manager.listDir("docs:/")
        assertTrue("列目录应成功: $result", result is WorkspaceManager.ListResult.Success)
        val names = (result as WorkspaceManager.ListResult.Success).entries.map { it.relativePath }
        assertTrue("子项路径应带挂载前缀: $names", names.any { it == "docs:/inner" })
    }

    @Test
    fun sessionScopeBlocksUnlistedMount() = runTest {
        mountReadOnly()
        manager.setSessionMounts("session-a", setOf(WorkspaceMount.MAIN_ID))
        val scope = manager.sessionMountIds("session-a")
        assertNotNull(scope)
        val blocked = manager.listDir("docs:/", scope)
        assertTrue("范围外的挂载应被拒绝: $blocked", blocked is WorkspaceManager.ListResult.Error)
        val allowed = manager.listDir("", scope)
        assertTrue("范围内的默认挂载应可用: $allowed", allowed is WorkspaceManager.ListResult.Success)
    }

    @Test
    fun invalidMountIdIsRejected() = runTest {
        val bad = WorkspaceMount(
            id = "Docs!",
            label = "坏标识",
            provider = MountProvider.LOCAL,
            rootPath = externalDir.absolutePath,
        )
        val result = manager.upsertMount(bad)
        assertTrue("非法标识应被拒绝: $result", result is WorkspaceMountStore.MountStoreResult.Error)
    }

    @Test
    fun removingMountDropsItFromRegistry() = runTest {
        mountReadOnly()
        assertTrue(manager.removeMount("docs"))
        assertEquals(2, manager.mounts().size)
        val result = manager.listDir("docs:/")
        assertTrue("移除后的挂载不应再可用: $result", result is WorkspaceManager.ListResult.Error)
    }

    @Test
    fun defaultMountCannotBeRemoved() = runTest {
        assertTrue(!manager.removeMount(WorkspaceMount.MAIN_ID))
        assertEquals(2, manager.mounts().size)
    }

    @Test
    fun grepRejectsPathWithParentSegment() = runTest {
        mountReadOnly()
        val result = manager.grep("needle", "docs:/../escape.md")
        assertTrue("含 .. 的路径要给出错误而不是抛异常: $result", result is WorkspaceManager.GrepResult.Error)
    }

    @Test
    fun grepOnMountOutsideScopeReturnsError() = runTest {
        mountReadOnly()
        File(externalDir, "a.md").writeText("needle", Charsets.UTF_8)
        val result = manager.grep("needle", "docs:/", scope = setOf(WorkspaceMount.MAIN_ID))
        assertTrue("范围外的挂载要给出错误而不是抛异常: $result", result is WorkspaceManager.GrepResult.Error)
    }

    @Test
    fun grepOnReadOnlyMountStillFindsMatches() = runTest {
        mountReadOnly()
        File(externalDir, "a.md").writeText("needle\nother", Charsets.UTF_8)
        val result = manager.grep("needle", "docs:/")
        assertTrue("只读挂载应可搜: $result", result is WorkspaceManager.GrepResult.Success)
        assertEquals(1, (result as WorkspaceManager.GrepResult.Success).matches.size)
    }

    @Test
    fun grepWithoutPathSpansAllVisibleMounts() = runTest {
        mountReadOnly()
        File(externalDir, "a.md").writeText("needle", Charsets.UTF_8)
        manager.writeFile("b.txt", "needle here")
        val result = manager.grep("needle") as WorkspaceManager.GrepResult.Success
        assertEquals("两处命中都要收进来: ${result.matches}", 2, result.matches.size)
        assertTrue(
            "命中的路径要带挂载前缀: ${result.matches.map { it.path }}",
            result.matches.any { it.path.startsWith("docs:/") },
        )
    }

    @Test
    fun copyBetweenMountsCarriesContent() = runTest {
        mountReadOnly()
        File(externalDir, "src.txt").writeText("跨挂载内容", Charsets.UTF_8)
        val result = manager.copy("docs:/src.txt", "copied.txt")
        assertTrue("跨挂载复制应成功: $result", result is WorkspaceManager.OpResult.Success)
        val back = manager.readFile("copied.txt")
        assertEquals("跨挂载内容", (back as WorkspaceManager.ReadResult.Success).content)
    }

    @Test
    fun crossMountCopyOverLimitLeavesThePreviousDestinationAvailable() = runTest {
        mountReadOnly()
        RandomAccessFile(File(externalDir, "large.bin"), "rw").use {
            it.setLength(WorkspaceManager.MAX_WRITE_BYTES + 1)
        }
        val target = File(manager.rootDir, "copy.bin").apply {
            parentFile?.mkdirs()
            writeText("previous")
        }

        val result = manager.copy("docs:/large.bin", target.name)

        assertTrue(result is WorkspaceManager.OpResult.Error)
        assertEquals("previous", target.readText())
        assertFalse(target.parentFile?.list().orEmpty().any { it.startsWith(".muse-write-") || it.startsWith(".muse-copy-") })
    }

    @Test
    fun readOnlyMountListingLeavesRecordedWorkspaceStageInPlace() = runTest {
        mountReadOnly()
        val root = externalDir.toPath().toRealPath()
        val records = File(context.noBackupFilesDir, "workspace-stages")
        val previousProcess = LocalWorkspaceStages(records, mutableSetOf())
        val stage = previousProcess.begin(root, root, LocalWorkspaceStages.ContentType.FILE)
        stage.content.toFile().writeText("partial")

        assertTrue(manager.listDir("docs:/") is WorkspaceManager.ListResult.Success)

        assertTrue(Files.exists(stage.content))
        assertTrue(stage.record.exists())
    }

    @Test
    fun localStreamFailureKeepsTheOriginalAndAllowsRetry() = runTest {
        val fs = LocalWorkspaceFs(externalDir)
        val target = File(externalDir, "report.txt").apply { writeText("previous") }
        val failed = runCatching {
            fs.writeStream(target.name, InterruptedWorkspaceStream(IOException("ENOSPC")), 100)
        }.exceptionOrNull()

        assertTrue(failed is WorkspaceIoException)
        assertEquals(WORKSPACE_STORAGE_FULL, failed?.message)
        assertEquals("previous", target.readText())
        assertEquals(listOf(target.name), externalDir.list().orEmpty().toList())
        assertEquals(5L, fs.writeStream(target.name, "retry".byteInputStream(), 100))
        assertEquals("retry", target.readText())
    }

    @Test
    fun cancelledLocalWriteClearsItsTemporaryFileAndKeepsTheOriginal() = runTest {
        val fs = LocalWorkspaceFs(externalDir)
        val target = File(externalDir, "report.txt").apply { writeText("previous") }
        val cancelled = runCatching {
            fs.writeStream(target.name, InterruptedWorkspaceStream(CancellationException("cancelled")), 100)
        }.exceptionOrNull()

        assertTrue(cancelled is CancellationException)
        assertEquals("previous", target.readText())
        assertEquals(listOf(target.name), externalDir.list().orEmpty().toList())
    }

    @Test
    fun localDirectoryCopyPublishesNestedFilesAndEmptyDirectories() = runTest {
        val fs = LocalWorkspaceFs(externalDir)
        val source = File(externalDir, "source").apply { mkdir() }
        File(source, "nested/empty").mkdirs()
        File(source, "nested/content.txt").writeText("complete")

        fs.copy("source", "copies/target")

        assertTrue(File(externalDir, "copies/target/nested/empty").isDirectory)
        assertEquals("complete", File(externalDir, "copies/target/nested/content.txt").readText())
        assertEquals(listOf("target"), File(externalDir, "copies").list().orEmpty().toList())
        assertEquals("complete", File(source, "nested/content.txt").readText())
    }

    @Test
    fun localDirectoryCopyCancellationRemovesStagingAndAllowsRetry() = runTest {
        val source = File(externalDir, "source").apply { mkdir() }
        val target = File(externalDir, "target")
        File(source, "content.txt").writeText("complete")

        val failure = runCatching {
            copyLocalWorkspaceDirectory(source.toPath(), target.toPath()) {
                val copied = externalDir.listFiles().orEmpty().any { directory ->
                    directory.name.startsWith(".muse-copy-") && File(directory, "content/content.txt").length() > 0
                }
                if (copied) throw CancellationException("cancel staged copy")
            }
        }.exceptionOrNull()

        assertTrue(failure is CancellationException)
        assertFalse(target.exists())
        assertEquals(listOf("source"), externalDir.list().orEmpty().toList())
        LocalWorkspaceFs(externalDir).copy("source", "target")
        assertEquals("complete", File(target, "content.txt").readText())
    }

    @Test
    fun localDirectoryCopyPreservesDestinationCreatedDuringStaging() {
        val source = File(externalDir, "source").apply { mkdir() }
        val target = File(externalDir, "target")
        File(source, "content.txt").writeText("copy")

        val failure = runCatching {
            copyLocalWorkspaceDirectory(source.toPath(), target.toPath()) {
                if (target.mkdir()) File(target, "keep.txt").writeText("existing")
            }
        }.exceptionOrNull()

        assertTrue(failure is IOException)
        assertEquals("existing", File(target, "keep.txt").readText())
        assertFalse(File(target, "content.txt").exists())
        assertEquals(setOf("source", "target"), externalDir.list().orEmpty().toSet())
    }

    @Test
    fun localDirectoryCopyKeepsInternalLinkInsideTheCopy() = runTest {
        val source = File(externalDir, "source").apply { mkdir() }
        val sourceFile = File(source, "content.txt").apply { writeText("original") }
        try {
            Files.createSymbolicLink(File(source, "shortcut").toPath(), sourceFile.toPath())
        } catch (error: IOException) {
            assumeNoException("Host cannot create symbolic links", error)
        } catch (error: UnsupportedOperationException) {
            assumeNoException("Host does not support symbolic links", error)
        }

        LocalWorkspaceFs(externalDir).copy("source", "target")
        sourceFile.writeText("changed after copying")

        val copiedLink = File(externalDir, "target/shortcut")
        assertTrue(Files.isSymbolicLink(copiedLink.toPath()))
        assertEquals("original", copiedLink.readText())
    }

    private class InterruptedWorkspaceStream(private val error: Exception) : InputStream() {
        private var firstRead = true

        override fun read(): Int = throw UnsupportedOperationException("Only buffered reads are used")

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (!firstRead) throw error
            firstRead = false
            buffer[offset] = 1
            return 1
        }
    }
}
