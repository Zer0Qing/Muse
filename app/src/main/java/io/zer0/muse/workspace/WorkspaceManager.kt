package io.zer0.muse.workspace

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import io.zer0.common.Hashing
import io.zer0.common.Logger
import io.zer0.common.ProcessWriteGate
import io.zer0.common.Result
import io.zer0.common.resultOf
import io.zer0.muse.data.artifact.ArtifactRepository
import io.zer0.muse.data.artifact.WORKSPACE_FILE_ARTIFACT_TYPE
import io.zer0.muse.data.artifact.WorkspaceArtifactMove
import io.zer0.muse.data.artifact.WorkspaceArtifactReferenceUpdate
import io.zer0.muse.data.artifact.WorkspaceFileArtifact
import io.zer0.muse.terminal.TerminalJobRegistry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID

/**
 * 工作区管理器。
 *
 * 工作区由若干条「挂载」组成，每条挂载是一块单独授权的目录，自带能力位
 * （能否列目录、能否读、能否写）。默认挂载 [WorkspaceMount.MAIN_ID] 指向应用沙盒内的
 * 固定目录，路径不写前缀时一律落到它上面——老数据、老工具调用、老模型习惯全部照常。
 *
 * 路径语法：`挂载标识:/相对路径`。前缀只认已注册的标识，`a/b.jpg` 这种普通相对路径
 * 不会被误判成挂载。
 *
 * 安全边界：每条挂载的 [WorkspaceFs] 自己负责把相对路径钉在自己的根目录里；
 * 本类额外做三道校验——能力位、`..` 段、会话可见范围。
 *
 * @param context 应用 Context（用于定位 filesDir）
 */
class WorkspaceManager internal constructor(
    private val context: Context,
    private val treeGrants: WorkspaceTreeGrants,
    private val artifacts: ArtifactRepository? = null,
) {
    constructor(context: Context) : this(context, AndroidWorkspaceTreeGrants(context.contentResolver))

    internal constructor(context: Context, artifacts: ArtifactRepository) :
        this(context, AndroidWorkspaceTreeGrants(context.contentResolver), artifacts)

    /**
     * 默认挂载的根目录。
     *
     * 位置由 [WorkspaceLocation] 决定：默认仍是私有目录（历史路径不变），
     * 用户在界面上主动选了「放到下载目录」并且拿到「所有文件访问」之后才换成 `Download/Muse`。
     */
    val rootDir: File = WorkspaceLocation.resolve(context)

    private val mountStore = WorkspaceMountStore(context)

    private val bindingStore = WorkspaceSessionBindingStore(context)
    private val localStages = LocalWorkspaceStages(File(context.noBackupFilesDir, "workspace-stages"))
    private val safStages = SafWorkspaceStages(File(context.noBackupFilesDir, "workspace-saf-stages"))

    /**
     * 按路径分配的写锁。同一文件的读—改—写串行，不同文件并行。
     *
     * 约定：`受锁方法内部不要再调用会加锁的公开方法` —— 这里用的是不可重入的
     * [kotlinx.coroutines.sync.Mutex]，重入会等到超时。
     */
    private val pathLocks = WorkspacePathLock()
    private val fileReferences = Mutex()

    internal suspend fun <T> withFileReferences(block: suspend () -> T): T = fileReferences.withLock { block() }

    // ── 挂载管理 ──────────────────────────────────────────────────────────────

    /** 全部挂载，默认挂载排第一。 */
    suspend fun mounts(): List<WorkspaceMount> = withContext(Dispatchers.IO) {
        mountStore.mounts().map(::withCurrentGrant)
    }

    /** 按标识查一条挂载。 */
    suspend fun findMount(id: String): WorkspaceMount? = withContext(Dispatchers.IO) {
        mountStore.find(id)?.let(::withCurrentGrant)
    }

    /**
     * 新增或更新一条挂载。
     *
     * 只登记授权，不动磁盘上的文件。
     */
    suspend fun upsertMount(mount: WorkspaceMount): WorkspaceMountStore.MountStoreResult = mutateMounts {
        val previous = mountStore.find(mount.id)
        if (previous != null && (previous.provider != mount.provider ||
                previous.rootPath != mount.rootPath || previous.treeUri != mount.treeUri)
        ) {
            return@mutateMounts WorkspaceMountStore.MountStoreResult.Error("目录位置已变化，请重新添加目录")
        }
        if (mount.provider == MountProvider.SAF && !withCurrentGrant(mount).canRead) {
            return@mutateMounts WorkspaceMountStore.MountStoreResult.Error("目录授权不可用，请重新选择目录")
        }
        mountStore.upsert(mount)
    }

    suspend fun registerSafDirectory(uri: Uri, id: String, label: String): WorkspaceMountStore.MountStoreResult = mutateMounts {
        if (!DocumentsContract.isTreeUri(uri)) {
            return@mutateMounts WorkspaceMountStore.MountStoreResult.Error("请选择一个目录")
        }
        val existing = mountStore.mounts().firstOrNull { it.provider == MountProvider.SAF && it.treeUri == uri.toString() }
        if (existing == null && mountStore.find(id) != null) {
            return@mutateMounts WorkspaceMountStore.MountStoreResult.Error("目录标识已存在，请重新添加")
        }
        val before = currentGrantModes(uri)
            ?: return@mutateMounts WorkspaceMountStore.MountStoreResult.Error("无法核对系统目录授权")
        val confirmedModes = when {
            acquireTreeGrant(uri, TREE_READ or TREE_WRITE) -> TREE_READ or TREE_WRITE
            acquireTreeGrant(uri, TREE_READ) -> TREE_READ
            else -> return@mutateMounts WorkspaceMountStore.MountStoreResult.Error("无法保存目录授权，请重新选择目录")
        }
        val after = currentGrantModes(uri)
            ?: return@mutateMounts WorkspaceMountStore.MountStoreResult.Error("无法核对系统目录授权")
        val added = after and before.inv()
        if ((after and TREE_READ) == 0) {
            releaseTreeGrant(uri, added)
            return@mutateMounts WorkspaceMountStore.MountStoreResult.Error("无法保存目录授权，请重新选择目录")
        }
        val mount = (existing ?: WorkspaceMount(
            id = id,
            label = label,
            provider = MountProvider.SAF,
            treeUri = uri.toString(),
            createdAt = System.currentTimeMillis(),
        )).copy(
            capabilities = if ((after and confirmedModes and TREE_WRITE) != 0) WorkspaceMount.DEFAULT_CAPABILITIES
                else WorkspaceMount.READ_ONLY_CAPABILITIES,
            ownedGrantModes = (existing?.let { it.ownedGrantModes ?: before } ?: 0) or added,
        )
        val result = mountStore.upsert(mount)
        if (result is WorkspaceMountStore.MountStoreResult.Error) releaseTreeGrant(uri, added)
        result
    }

    /**
     * 移除一条挂载。
     *
     * 同时清掉各会话里对它的引用，避免留下悬空标识。
     *
     * @return 是否真的删掉了一条
     */
    suspend fun removeMount(id: String): Boolean = mutateMounts {
        val mount = mountStore.find(id) ?: return@mutateMounts false
        if (mount.system) return@mutateMounts false
        if (mount.provider == MountProvider.SAF) {
            val uri = mount.treeUri?.takeIf(String::isNotBlank)?.let(Uri::parse)
            if (uri != null && !releaseTreeGrant(uri, mount.ownedGrantModes ?: (TREE_READ or TREE_WRITE))) {
                return@mutateMounts false
            }
        }
        if (!bindingStore.forgetMount(id)) return@mutateMounts false
        mountStore.remove(id)
    }

    private suspend fun <T> mutateMounts(block: suspend () -> T): T = withContext(Dispatchers.IO) {
        mountMutationLock.withLock { withContext(NonCancellable) { block() } }
    }

    private fun acquireTreeGrant(uri: Uri, modes: Int): Boolean = resultOf { treeGrants.persist(uri, modes) }
        .onError { _, error -> Logger.w(TAG, "无法保存系统目录授权", error) }.isSuccess

    private fun releaseTreeGrant(uri: Uri, modes: Int): Boolean {
        if (modes == 0) return true
        val heldModes = resultOf { treeGrants.modes(uri) and modes }
            .onError { _, error -> Logger.w(TAG, "无法核对待撤销的目录授权", error) }
            .getOrNull() ?: return false
        if (heldModes == 0) return true
        return resultOf { treeGrants.release(uri, heldModes) }
            .onError { _, error -> Logger.w(TAG, "无法撤销系统目录授权", error) }
            .isSuccess
    }

    private fun currentGrantModes(uri: Uri): Int? = resultOf { treeGrants.modes(uri) }
        .onError { _, error -> Logger.w(TAG, "无法核对系统目录授权", error) }
        .getOrNull()

    private fun withCurrentGrant(mount: WorkspaceMount): WorkspaceMount {
        if (mount.provider != MountProvider.SAF) return mount
        val uri = mount.treeUri?.takeIf(String::isNotBlank)?.let(Uri::parse)
        val modes = uri?.let(::currentGrantModes) ?: 0
        if ((modes and TREE_READ) == 0) return mount.copy(capabilities = emptySet())
        if ((modes and TREE_WRITE) == 0) return mount.copy(capabilities = mount.capabilities - MountCapability.WRITE)
        return mount
    }

    /** 记录一次使用时间，供界面排序。 */
    suspend fun touchMount(id: String) {
        mountStore.touch(id)
    }

    /** 某个会话可用的挂载标识；null 表示不限制。 */
    suspend fun sessionMountIds(sessionId: String?): Set<String>? = bindingStore.allowedMountIds(sessionId)

    /** 设置某个会话可用的挂载；传空集合表示取消限制。 */
    suspend fun setSessionMounts(sessionId: String, ids: Set<String>): Boolean =
        replaceSessionMountScope(sessionId, ids.takeIf { it.isNotEmpty() })

    internal suspend fun replaceSessionMountScope(sessionId: String, ids: Set<String>?): Boolean = mutateMounts {
        if (!mountStore.mountIds().containsAll(ids.orEmpty()) || !bindingStore.replaceScope(sessionId, ids)) {
            return@mutateMounts false
        }
        if (ids != null) TerminalJobRegistry.workspaceJobs.stopSession(sessionId)
        true
    }

    // ── 内部：解析目标 ────────────────────────────────────────────────────────

    /** 一次解析的结果：落在哪条挂载、相对路径、用哪个文件系统。 */
    private class Target(
        val mount: WorkspaceMount,
        val relative: String,
        val fs: WorkspaceFs,
        val display: String,
    )

    /**
     * 把一条用户路径解析成可执行的目标。
     *
     * 三段校验：挂载是否存在、本会话是否可见、能力位是否满足；再拒绝 `..` 段。
     *
     * @param path 原始路径，可带 `mount:/` 前缀
     * @param need 本次操作需要的能力，null 表示不校验
     * @param scope 本会话可用的挂载集合，null 表示不限制
     * @param allowRoot 是否允许直接指向挂载根目录
     */
    private suspend fun target(path: String, need: MountCapability?, scope: Set<String>?, allowRoot: Boolean): Target {
        val available = mountStore.mounts()
        val ids = available.mapTo(mutableSetOf()) { it.id }
        val trimmed = path.trim()
        val explicitId = when {
            trimmed.endsWith(':') -> trimmed.dropLast(1)
            else -> trimmed.substringBefore(WorkspacePathParser.PREFIX_SEPARATOR, "")
        }
        if (WorkspaceMount.isValidId(explicitId) && explicitId !in ids) {
            throw WorkspaceIoException("挂载不存在: $explicitId")
        }
        val parsed = WorkspacePathParser.parse(path, ids)
        val mountId = parsed.mountId ?: WorkspacePathParser.DEFAULT_MOUNT_ID
        val configured = available.firstOrNull { it.id == mountId } ?: throw WorkspaceIoException("挂载不存在: $mountId")
        checkVisible(configured, scope)
        val mount = withCurrentGrant(configured)
        if (configured.provider == MountProvider.SAF && mount.capabilities.isEmpty()) {
            throw WorkspaceIoException("「${configured.label}」的目录授权不可用，请重新选择该目录")
        }
        checkCapability(mount, need)
        checkPath(parsed, allowRoot)
        return Target(mount, parsed.relative, fsFor(mount), displayOf(mount, parsed.relative))
    }

    /** 会话可见范围校验。 */
    private fun checkVisible(mount: WorkspaceMount, scope: Set<String>?) {
        if (scope != null && mount.id !in scope) {
            throw WorkspaceIoException("「${mount.label}」不在本会话可用范围")
        }
    }

    /** 能力位校验。 */
    private fun checkCapability(mount: WorkspaceMount, need: MountCapability?) {
        if (need != null && need !in mount.capabilities) {
            throw WorkspaceIoException(deniedMessage(mount, need))
        }
    }

    /** 路径段校验：拒绝 `..`；按需拒绝挂载根目录本身。 */
    private fun checkPath(parsed: WorkspacePath, allowRoot: Boolean) {
        if (WorkspacePathParser.hasParentSegment(parsed.relative)) {
            throw WorkspaceIoException("路径不能包含 ..")
        }
        if (!allowRoot && parsed.isMountRoot) {
            throw WorkspaceIoException("该操作不能直接作用于挂载根目录")
        }
    }

    /** 能力不足时的提示语。 */
    private fun deniedMessage(mount: WorkspaceMount, need: MountCapability): String = when (need) {
        MountCapability.WRITE -> "「${mount.label}」是只读挂载，不能写入、删除或移动"
        MountCapability.READ -> "「${mount.label}」没有读取权限"
        MountCapability.LIST -> "「${mount.label}」不能列目录"
    }

    private fun fsFor(mount: WorkspaceMount): WorkspaceFs = when (mount.provider) {
        MountProvider.LOCAL -> {
            val root = mount.rootPath?.takeIf { it.isNotBlank() }
                ?: throw WorkspaceIoException("挂载「${mount.label}」缺少目录路径")
            LocalWorkspaceFs(File(root), localStages.takeIf { mount.canWrite })
        }
        MountProvider.SAF -> {
            val uri = mount.treeUri?.takeIf { it.isNotBlank() }
                ?: throw WorkspaceIoException("挂载「${mount.label}」缺少目录授权")
            SafWorkspaceFs(context, Uri.parse(uri), safStages.takeIf { mount.canWrite })
        }
    }

    /** 默认挂载用相对路径，其他挂载加回前缀，便于调用方原样回传。 */
    private fun displayOf(mount: WorkspaceMount, relative: String): String =
        if (mount.id == WorkspaceMount.MAIN_ID) relative else WorkspacePathParser.format(mount.id, relative)

    // ── 内部：路径锁 ──────────────────────────────────────────────────────────

    /** 在 [t] 这条路径的锁内执行 [block]。 */
    private suspend fun <T> lockedBy(t: Target, block: suspend () -> T): T = pathLocks.withLock(t.mount.id, t.relative, t.display, block)

    /**
     * 同时在两条路径的锁内执行 [block]（移动、复制这类要改两头的操作）。
     *
     * 按键排序获取，`A→B` 与 `B→A` 并发时两边都从同一个键开始，不会互等。
     */
    private suspend fun <T> lockedByBoth(first: Target, second: Target, block: suspend () -> T): T =
        lockedByPaths(first, second, block = block)

    private suspend fun <T> lockedByPaths(vararg targets: Target, block: suspend () -> T): T {
        val ordered = targets.associateBy { pathLocks.keyOf(it.mount.id, it.relative) }.toSortedMap().values.toList()
        suspend fun lockNext(index: Int): T = if (index == ordered.size) block() else {
            lockedBy(ordered[index]) { lockNext(index + 1) }
        }
        return lockNext(0)
    }

    // ── 目录与文件 ────────────────────────────────────────────────────────────

    /**
     * 列目录。
     *
     * 默认挂载的根目录额外带上其余挂载：根目录是所有入口的起点，
     * 只列一个盘的内容会让别的挂载在默认视图里隐身。
     *
     * @param relativePath 相对路径，可带挂载前缀，空串表示默认挂载根目录
     * @param scope 本会话可用的挂载集合，null 表示不限制
     */
    suspend fun listDir(relativePath: String, scope: Set<String>? = null): ListResult = withContext(Dispatchers.IO) {
        try {
            if ((relativePath.isBlank() || relativePath.trim() == "/") &&
                scope != null && WorkspaceMount.MAIN_ID !in scope
            ) return@withContext ListResult.Success(otherMountEntries(scope))
            val t = target(relativePath, MountCapability.LIST, scope, allowRoot = true)
            val entries = t.fs.list(t.relative).map { entry ->
                WorkspaceEntry(
                    name = entry.name,
                    relativePath = displayOf(t.mount, entry.relativePath),
                    isDirectory = entry.isDirectory,
                    size = entry.size,
                    lastModified = entry.lastModified,
                    mountId = t.mount.id,
                    mountLabel = t.mount.label,
                    mountSystem = t.mount.system,
                )
            }
            val atDefaultRoot = t.mount.id == WorkspaceMount.MAIN_ID && t.relative.isEmpty()
            ListResult.Success(if (atDefaultRoot) otherMountEntries(scope) + entries else entries)
        } catch (e: WorkspaceIoException) {
            ListResult.Error(e.message ?: "列目录失败")
        }
    }

    /** 根视图里的其余挂载入口：一条挂载一行，回传路径写成 `挂载标识:/` 即落在该挂载。 */
    private suspend fun otherMountEntries(scope: Set<String>?): List<WorkspaceEntry> = mountStore.mounts()
        .filter { it.id != WorkspaceMount.MAIN_ID }
        .filter { scope == null || it.id in scope }
        .map(::withCurrentGrant)
        .filter { it.canList }
        .map { mount ->
            WorkspaceEntry(
                name = mount.id,
                relativePath = WorkspacePathParser.format(mount.id, ""),
                isDirectory = true,
                size = 0L,
                lastModified = mount.lastUsedAt,
                mountId = mount.id,
                mountLabel = mount.label,
                mountSystem = mount.system,
            )
        }

    /**
     * 读之前的统一类型判定（工作区媒体修复的核心）。
     *
     * 返回 null 表示可以当文本读；非 null 是要拦下的结果。
     * 只读文件头 [WorkspaceFileSniffer.HEAD_BYTES]，**不整读文件**：工作区允许导入到
     * [MAX_IMPORT_BYTES]，为了判类型先把视频读进内存等于把一个 bug 换成另一个。
     */
    private suspend fun notTextResult(t: Target): ReadResult.NotText? {
        val head = t.fs.readHead(t.relative, WorkspaceFileSniffer.HEAD_BYTES) ?: return null
        val size = runCatching { t.fs.size(t.relative) }.getOrDefault(head.size.toLong())
        val sniffed = WorkspaceFileSniffer.sniff(head, size)
        if (sniffed.kind == WorkspaceFileKind.TEXT) return null
        val mime = sniffed.mimeType.ifBlank {
            WorkspaceFileSniffer.guessMime(t.display.substringAfterLast('/'))
        }
        return ReadResult.NotText(
            display = t.display,
            kind = sniffed.kind,
            mimeType = mime,
            sizeBytes = size,
            note = sniffed.note,
        )
    }

    /** 媒体读取需要的宿主 Context（OCR 与转写要过 ContentResolver）。 */
    internal val mediaContext: Context get() = context

    /**
     * 工作区里一个**非文本**文件的读取所需信息。
     *
     * 路径校验、能力位、会话可见范围全部沿用 [target]，不在外面再拼一次路径——
     * 「助手直接读工作区图片」不能变成第二条绕过边界的通道。
     */
    data class MediaTarget(
        val display: String,
        val kind: WorkspaceFileKind,
        val mimeType: String,
        val sizeBytes: Long,
        val uri: android.net.Uri?,
    )

    /**
     * 解析媒体目标。
     *
     * @return 文本文件、不存在或无权读取时返回 null，调用方按普通（文本）路径处理即可。
     */
    suspend fun resolveMedia(relativePath: String, scope: Set<String>? = null): MediaTarget? = withContext(Dispatchers.IO) {
        try {
            val t = target(relativePath, MountCapability.READ, scope, allowRoot = false)
            val notText = notTextResult(t) ?: return@withContext null
            MediaTarget(
                display = t.display,
                kind = notText.kind,
                mimeType = notText.mimeType,
                sizeBytes = notText.sizeBytes,
                uri = runCatching { t.fs.contentUri(t.relative) }.getOrNull(),
            )
        } catch (e: WorkspaceIoException) {
            Logger.d(TAG, "resolveMedia 读不到: ${e.message}")
            null
        }
    }

    /**
     * 读文本文件（上限 [MAX_READ_BYTES]）。
     *
     * 整份读要过路径锁：同一份文件正在被写时，读到的必须是写完之后的内容，
     * 不能是截断到一半的中间态。`workspace_edit` 的读—判—写另见 [editFile]。
     */
    suspend fun readFile(relativePath: String, scope: Set<String>? = null): ReadResult = withContext(Dispatchers.IO) {
        try {
            val t = target(relativePath, MountCapability.READ, scope, allowRoot = false)
            lockedBy(t) {
                if (!t.fs.exists(t.relative) || t.fs.isDirectory(t.relative)) {
                    return@lockedBy ReadResult.Error("文件不存在: ${t.display}")
                }
                // 类型判定先于大小判定：一张 3MB 的 PNG 不该回「文件过大」，
                // 它本来就不是给文本读接口用的。
                notTextResult(t)?.let { return@lockedBy it }
                val size = t.fs.size(t.relative)
                if (size > MAX_READ_BYTES) {
                    return@lockedBy ReadResult.Error("文件过大($size 字节),读取上限为 $MAX_READ_BYTES 字节")
                }
                ReadResult.Success(t.fs.readText(t.relative))
            }
        } catch (e: WorkspaceIoException) {
            ReadResult.Error(e.message ?: "读取失败")
        }
    }

    /** Read the prior text state for a staged workspace update without changing the target. */
    suspend fun readSnapshotForWrite(relativePath: String, scope: Set<String>? = null): WriteSnapshot = withContext(Dispatchers.IO) {
        try {
            val target = target(relativePath, MountCapability.WRITE, scope, allowRoot = false)
            lockedBy(target) {
                if (!target.fs.exists(target.relative)) return@lockedBy WriteSnapshot.Missing
                if (target.fs.isDirectory(target.relative)) {
                    return@lockedBy WriteSnapshot.Refused("目标是目录: ${target.display}")
                }
                notTextResult(target)?.let {
                    return@lockedBy WriteSnapshot.Refused("目标不是文本文件(${it.kind}): ${target.display}")
                }
                val size = target.fs.size(target.relative)
                if (size > MAX_READ_BYTES) {
                    return@lockedBy WriteSnapshot.Refused("目标过大($size 字节)，无法安全暂存")
                }
                WriteSnapshot.Existing(target.fs.readText(target.relative))
            }
        } catch (e: WorkspaceIoException) {
            WriteSnapshot.Refused(e.message ?: "无法读取写入基线")
        }
    }

    /** 读文本文件；大文件按字符区间分页。 */
    suspend fun readFilePage(
        relativePath: String,
        offsetChars: Int? = null,
        lengthChars: Int? = null,
        scope: Set<String>? = null,
    ): ReadResult = withContext(Dispatchers.IO) {
        try {
            val t = target(relativePath, MountCapability.READ, scope, allowRoot = false)
            lockedBy(t) {
                if (!t.fs.exists(t.relative) || t.fs.isDirectory(t.relative)) {
                    return@lockedBy ReadResult.Error("文件不存在: ${t.display}")
                }
                notTextResult(t)?.let { return@lockedBy it }
                val paginated = offsetChars != null || lengthChars != null || t.fs.size(t.relative) > MAX_READ_BYTES
                val content = if (paginated) {
                    t.fs.readTextRange(
                        relative = t.relative,
                        offsetChars = offsetChars ?: 0,
                        lengthChars = lengthChars ?: io.zer0.muse.tools.TOOL_OUTPUT_READ_PAGE_CHARS,
                    )
                } else {
                    t.fs.readText(t.relative)
                }
                ReadResult.Success(
                    content = content,
                    offsetChars = if (paginated) (offsetChars ?: 0) else 0,
                    totalChars = if (paginated) -1 else content.length,
                    // revision 只用大小 + 修改时间：不为此多读一遍文件（大文件读一遍的代价比这高得多）
                    revision = "${t.fs.size(t.relative)}:${t.fs.lastModified(t.relative)}",
                )
            }
        } catch (e: WorkspaceIoException) {
            ReadResult.Error(e.message ?: "读取失败")
        }
    }

    internal suspend fun readTextSnapshot(relativePath: String, maxChars: Int, scope: Set<String>?): String? = withContext(Dispatchers.IO) {
        require(maxChars in 1..(MAX_READ_BYTES / 4).toInt())
        try {
            val target = target(relativePath, MountCapability.READ, scope, allowRoot = false)
            lockedBy(target) {
                if (notTextResult(target) != null) return@lockedBy null
                val maxBytes = maxChars * 4
                val bytes = target.fs.readHead(target.relative, maxBytes + 1) ?: return@lockedBy null
                if (bytes.size > maxBytes) return@lockedBy null
                Charsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString()
                    .takeIf { it.length <= maxChars }
            }
        } catch (error: WorkspaceIoException) {
            io.zer0.common.Logger.w("WorkspaceManager", "Unable to read text snapshot: ${error.javaClass.simpleName}")
            null
        } catch (error: java.nio.charset.CharacterCodingException) {
            io.zer0.common.Logger.w("WorkspaceManager", "Snapshot contains invalid UTF-8: ${error.javaClass.simpleName}")
            null
        }
    }

    /** 只读确认工作区里已有该相对路径，供附件复用受控副本时避免重复复制。 */
    suspend fun resolveExisting(relativePath: String, scope: Set<String>? = null): String? = withContext(Dispatchers.IO) {
        runCatching {
            val t = target(relativePath, MountCapability.READ, scope, allowRoot = false)
            t.relative.takeIf { t.fs.exists(it) }
        }.getOrNull()
    }

    /** 读原始字节（文档预览等二进制场景）。 */
    suspend fun readBytes(relativePath: String, scope: Set<String>? = null): ByteArray? = withContext(Dispatchers.IO) {
        runCatching {
            val t = target(relativePath, MountCapability.READ, scope, allowRoot = false)
            t.fs.readBytes(t.relative)
        }.getOrNull()
    }

    internal suspend fun readPreviewBytes(relativePath: String, maxBytes: Int, scope: Set<String>? = null): ByteArray? = withContext(Dispatchers.IO) {
        try {
            val file = target(relativePath, MountCapability.READ, scope, allowRoot = false)
            lockedBy(file) {
                file.fs.readHead(file.relative, maxBytes + 1)?.takeIf { it.size <= maxBytes }
            }
        } catch (error: WorkspaceIoException) {
            Logger.w(TAG, "无法读取文件预览", error)
            null
        }
    }

    internal suspend fun generatedFileState(relativePath: String, sessionId: String): GeneratedFileState = withContext(Dispatchers.IO) {
        try {
            val file = target(relativePath, MountCapability.WRITE, sessionMountIds(sessionId), allowRoot = false)
            lockedBy(file) {
                if (!file.fs.exists(file.relative)) return@lockedBy GeneratedFileState.Missing(file.display)
                checkCapability(file.mount, MountCapability.READ)
                val bytes = readGeneratedFileBytes(file)
                if (bytes == null) GeneratedFileState.Unavailable
                else GeneratedFileState.Existing(io.zer0.common.Hashing.sha256Hex(bytes))
            }
        } catch (error: WorkspaceIoException) {
            Logger.w(TAG, "Unable to inspect generated file target: ${error.javaClass.simpleName}")
            GeneratedFileState.Unavailable
        }
    }

    internal suspend fun readGeneratedFile(relativePath: String, scope: Set<String>?): ByteArray? = withContext(Dispatchers.IO) {
        try {
            val file = target(relativePath, MountCapability.READ, scope, allowRoot = false)
            lockedBy(file) { readGeneratedFileBytes(file) }
        } catch (error: WorkspaceIoException) {
            Logger.w(TAG, "Unable to read reviewed generated file: ${error.javaClass.simpleName}")
            null
        }
    }

    private suspend fun readGeneratedFileBytes(file: Target): ByteArray? {
        val size = file.fs.size(file.relative)
        if (size !in 1L..MAX_WRITE_BYTES) return null
        return file.fs.readHead(file.relative, size.toInt() + 1)?.takeIf { it.size.toLong() == size }
    }

    internal sealed interface GeneratedFileState {
        data class Missing(val path: String) : GeneratedFileState
        data class Existing(val sha256: String) : GeneratedFileState
        data object Unavailable : GeneratedFileState
    }

    /** 同一路径的检查和写入串行，已有目标保留原件。 */
    internal suspend fun createGeneratedFile(relativePath: String, bytes: ByteArray, sessionId: String): GeneratedFileResult =
        withContext(Dispatchers.IO) {
            if (bytes.isEmpty() || bytes.size.toLong() > MAX_WRITE_BYTES) {
                return@withContext GeneratedFileResult.Failed("产物为空或超过工作区写入上限")
            }
            try {
                val scope = sessionMountIds(sessionId)
                val file = target(relativePath, MountCapability.WRITE, scope, allowRoot = false)
                lockedBy(file) {
                    if (file.fs.exists(file.relative)) return@lockedBy GeneratedFileResult.Failed("目标已存在")
                    bytes.inputStream().use {
                        file.fs.writeStream(file.relative, it, MAX_WRITE_BYTES, replaceExisting = false)
                    }
                    GeneratedFileResult.Created(file.display)
                }
            } catch (error: WorkspaceIoException) {
                GeneratedFileResult.Failed(error.message ?: "无法写入工作区产物")
            }
        }

    internal sealed interface GeneratedFileResult {
        data class Created(val path: String) : GeneratedFileResult
        data class Failed(val reason: String) : GeneratedFileResult
    }

    suspend fun writeFile(relativePath: String, content: String, scope: Set<String>? = null): OpResult = withContext(Dispatchers.IO) {
        if (content.toByteArray(Charsets.UTF_8).size.toLong() > MAX_WRITE_BYTES) {
            return@withContext OpResult.Error("内容过大,写入上限为 $MAX_WRITE_BYTES 字节")
        }
        try {
            val t = target(relativePath, MountCapability.WRITE, scope, allowRoot = false)
            lockedBy(t) { t.fs.writeText(t.relative, content, append = false) }
            OpResult.Success
        } catch (e: WorkspaceIoException) {
            OpResult.Error(e.message ?: "写入失败")
        }
    }

    suspend fun writeFileIfSnapshot(relativePath: String, expected: WriteSnapshot, content: String, scope: Set<String>? = null): OpResult =
        withContext(Dispatchers.IO) {
            if (content.toByteArray(Charsets.UTF_8).size.toLong() > MAX_WRITE_BYTES) {
                return@withContext OpResult.Error("内容过大,写入上限为 $MAX_WRITE_BYTES 字节")
            }
            if (expected is WriteSnapshot.Refused) {
                return@withContext OpResult.Error(expected.reason)
            }
            try {
                val target = target(relativePath, MountCapability.WRITE, scope, allowRoot = false)
                lockedBy(target) {
                    val current = when {
                        !target.fs.exists(target.relative) -> WriteSnapshot.Missing
                        target.fs.isDirectory(target.relative) ->
                            return@lockedBy OpResult.Error("目标已变成目录: ${target.display}")
                        else -> {
                            notTextResult(target)?.let {
                                return@lockedBy OpResult.Error("目标已变成非文本文件: ${target.display}")
                            }
                            val size = target.fs.size(target.relative)
                            if (size > MAX_READ_BYTES) {
                                return@lockedBy OpResult.Error("目标过大($size 字节)，无法安全核对")
                            }
                            WriteSnapshot.Existing(target.fs.readText(target.relative))
                        }
                    }
                    val unchanged = when (expected) {
                        is WriteSnapshot.Existing -> current is WriteSnapshot.Existing && current.content == expected.content
                        WriteSnapshot.Missing -> current is WriteSnapshot.Missing
                        is WriteSnapshot.Refused -> false
                    }
                    if (!unchanged) {
                        return@lockedBy OpResult.Error("目标内容已变化，候选未写入")
                    }
                    target.fs.writeText(target.relative, content, append = false)
                    OpResult.Success
                }
            } catch (e: WorkspaceIoException) {
                OpResult.Error(e.message ?: "写入失败")
            }
        }

    /**
     * 读—改—写：在同一把路径锁内读完整个文件、交给 [decide] 判定、按判定结果写回。
     *
     * 锁必须盖住从读到写的整段，否则两个并发调用会各自读到旧内容再各自写回，
     * 后写的那次把先写的那次丢掉，而两边都返回成功。
     *
     * @param relativePath 文件路径
     * @param scope 本会话可用的挂载集合，null 表示不限制
     * @param decide 在完整原文上做判定；只做纯计算，不要再发起会加锁的调用
     */
    suspend fun editFile(relativePath: String, scope: Set<String>? = null, decide: (original: String) -> EditDecision): EditResult =
        withContext(Dispatchers.IO) {
            try {
                val t = target(relativePath, MountCapability.READ, scope, allowRoot = false)
                lockedBy(t) {
                    // 文本编辑对二进制文件就是破坏：拿 UTF-8 读出乱码再写回去，图片会直接坏掉。
                    notTextResult(t)?.let {
                        return@lockedBy EditResult.Failed("${it.display} 不是文本文件(${it.kind})，workspace_edit 只能改文本")
                    }
                    val size = t.fs.size(t.relative)
                    if (size > MAX_READ_BYTES) {
                        return@lockedBy EditResult.Failed("文件过大($size 字节),读取上限为 $MAX_READ_BYTES 字节")
                    }
                    if (!t.fs.exists(t.relative) || t.fs.isDirectory(t.relative)) {
                        return@lockedBy EditResult.Failed("文件不存在: ${t.display}")
                    }
                    commitEdit(relativePath, scope, t.fs.readText(t.relative), decide)
                }
            } catch (e: WorkspaceIoException) {
                EditResult.Failed(e.message ?: "编辑失败")
            }
        }

    /** [editFile] 持锁段的后半：判定 + 写回。调用方必须已经持有该路径的锁。 */
    private suspend fun commitEdit(
        relativePath: String,
        scope: Set<String>?,
        original: String,
        decide: (original: String) -> EditDecision,
    ): EditResult {
        val decision = decide(original)
        if (decision is EditDecision.Abort) return EditResult.Rejected(decision.message)
        val content = (decision as EditDecision.Commit).content
        if (content.toByteArray(Charsets.UTF_8).size.toLong() > MAX_WRITE_BYTES) {
            return EditResult.Failed("内容过大,写入上限为 $MAX_WRITE_BYTES 字节")
        }
        // 写回前才判写权限：只读挂载上读取是合法的，该报的是「不能写」。
        val writable = target(relativePath, MountCapability.WRITE, scope, allowRoot = false)
        writable.fs.writeText(writable.relative, content, append = false)
        return EditResult.Applied(original, content)
    }

    /** 追加写入。 */
    suspend fun appendFile(relativePath: String, content: String, scope: Set<String>? = null): OpResult = withContext(Dispatchers.IO) {
        if (content.toByteArray(Charsets.UTF_8).size.toLong() > MAX_WRITE_BYTES) {
            return@withContext OpResult.Error("内容过大,单次追加上限为 $MAX_WRITE_BYTES 字节")
        }
        try {
            val t = target(relativePath, MountCapability.WRITE, scope, allowRoot = false)
            lockedBy(t) { t.fs.writeText(t.relative, content, append = true) }
            OpResult.Success
        } catch (e: WorkspaceIoException) {
            OpResult.Error(e.message ?: "追加失败")
        }
    }

    /** 删除文件或目录（目录递归）。 */
    suspend fun delete(relativePath: String, scope: Set<String>? = null): OpResult = withContext(Dispatchers.IO) {
        try {
            val t = target(relativePath, MountCapability.WRITE, scope, allowRoot = false)
            lockedBy(t) { t.fs.delete(t.relative) }
            OpResult.Success
        } catch (e: WorkspaceIoException) {
            OpResult.Error(e.message ?: "删除失败")
        }
    }

    /** 创建目录（含多级）。 */
    suspend fun mkdir(relativePath: String, scope: Set<String>? = null): OpResult = withContext(Dispatchers.IO) {
        try {
            val t = target(relativePath, MountCapability.WRITE, scope, allowRoot = false)
            lockedBy(t) { t.fs.mkdirs(t.relative) }
            OpResult.Success
        } catch (e: WorkspaceIoException) {
            OpResult.Error(e.message ?: "目录创建失败")
        }
    }

    /** 移动或重命名（限同一条挂载内）。源与目标两条路径都上锁。 */
    suspend fun move(from: String, to: String, scope: Set<String>? = null): OpResult = withContext(Dispatchers.IO) {
        try {
            val src = target(from, MountCapability.WRITE, scope, allowRoot = false)
            val dst = target(to, MountCapability.WRITE, scope, allowRoot = false)
            if (src.mount.id != dst.mount.id) {
                return@withContext OpResult.Error("不能跨挂载移动,请改用复制")
            }
            withFileReferences {
                recoverPendingFileReferences()
                lockedByBoth(src, dst) { moveWithReferences(src, dst) }
            }
        } catch (e: WorkspaceIoException) {
            OpResult.Error(e.message ?: "移动失败")
        }
    }

    private suspend fun moveWithReferences(src: Target, dst: Target): OpResult {
        val repository = artifacts
        if (repository == null) {
            src.fs.move(src.relative, dst.relative)
            return OpResult.Success
        }
        val includesChildren = src.fs.isDirectory(src.relative)
        val changes = resultOf {
            repository.workspaceFileReferenceChanges(src.mount.id, src.relative, dst.relative, includesChildren)
        }.onError { _, error -> Logger.w(TAG, "无法核对待移动文件的产物引用", error) }.getOrNull()
            ?: return OpResult.Error("无法核对产物卡片，请重试")
        if (changes.isEmpty()) {
            src.fs.move(src.relative, dst.relative)
            return OpResult.Success
        }
        if (!src.fs.exists(src.relative) || dst.fs.exists(dst.relative)) {
            return OpResult.Error("源文件不存在或目标已存在")
        }
        val identity = src.mount.artifactMoveIdentity()
        val digests = mutableMapOf<String, String?>()
        val recorded = changes.map { change ->
            val original = checkNotNull(WorkspaceFileArtifact.decode(change.previous))
            val destination = checkNotNull(WorkspaceFileArtifact.decode(change.next))
            val hash = digests.getOrPut(original.path) {
                resultOf {
                    fileFingerprint(target(original.path, MountCapability.READ, setOf(src.mount.id), allowRoot = false))
                }.onError { _, error -> Logger.w(TAG, "无法核对产物文件内容: ${error?.javaClass?.simpleName}") }.getOrNull()
            }
            val verifiedHash = hash?.takeIf { original.contentSha256 == null || it == original.contentSha256 }
            val intent = WorkspaceArtifactMove(src.display, dst.display, destination.path, identity, verifiedHash)
            change.copy(next = original.copy(pendingMove = intent).encode())
        }
        val publish = changes.zip(recorded) { change, entry -> change.copy(previous = entry.next) }
        val rollback = recorded.map { it.copy(previous = it.next, next = it.previous) }
        currentCoroutineContext().ensureActive()
        return withContext(NonCancellable) {
            val recordedIntent = resultOf { repository.updateWorkspaceFileReferences(recorded) }
                .onError { _, error -> Logger.w(TAG, "保存产物移动记录失败", error) }
            if (recordedIntent.isError) return@withContext OpResult.Error("无法保存产物移动记录，请重试")
            val moved = resultOf { src.fs.move(src.relative, dst.relative) }
            if (moved is Result.Error) {
                if (src.fs.exists(src.relative) && !dst.fs.exists(dst.relative)) clearMoveIntents(repository, rollback)
                return@withContext OpResult.Error(moved.message)
            }
            val updated = resultOf { repository.updateWorkspaceFileReferences(publish) }
                .onError { _, error -> Logger.w(TAG, "更新移动后的产物引用失败", error) }
            if (updated.isSuccess) {
                OpResult.Success
            } else {
                val restored = resultOf { dst.fs.move(dst.relative, src.relative) }
                    .onError { _, error -> Logger.w(TAG, "无法恢复产物的原文件位置", error) }
                if (restored.isSuccess) {
                    clearMoveIntents(repository, rollback)
                    OpResult.Error("产物卡片更新失败，文件已恢复到原位置")
                } else {
                    OpResult.Error("文件已移到 ${dst.display}，产物卡片的位置待核对")
                }
            }
        }
    }

    private suspend fun clearMoveIntents(repository: ArtifactRepository, rollback: List<WorkspaceArtifactReferenceUpdate>) {
        resultOf { repository.updateWorkspaceFileReferences(rollback) }
            .onError { _, error -> Logger.w(TAG, "清除产物移动记录失败", error) }
    }

    internal suspend fun recoverFileReferences() = withContext(Dispatchers.IO) {
        withFileReferences { recoverPendingFileReferences() }
    }

    internal suspend fun isArtifactFileAvailable(file: WorkspaceFileArtifact, sessionId: String): Boolean =
        withContext(Dispatchers.IO) {
            if (file.pendingMove != null) return@withContext false
            resultOf {
                val source = target(file.path, MountCapability.READ, sessionMountIds(sessionId), allowRoot = false)
                val digest = file.contentSha256
                if (digest != null) fileFingerprint(source) == digest
                else source.fs.readHead(source.relative, 1) != null
            }.onError { _, error -> Logger.w(TAG, "无法打开产物文件: ${error?.javaClass?.simpleName}") }
                .getOrNull() == true
        }

    internal enum class RelinkArtifactResult { SAVED, FILE_UNAVAILABLE, DIFFERENT_FILE, RECORD_CHANGED, FAILED }

    internal suspend fun relinkArtifactFile(
        id: String,
        expectedContent: String,
        selectedPath: String,
    ): RelinkArtifactResult = withContext(Dispatchers.IO) {
        val repository = artifacts ?: return@withContext RelinkArtifactResult.FAILED
        if (ProcessWriteGate.restoring) return@withContext RelinkArtifactResult.FAILED
        val generation = ProcessWriteGate.generation
        withFileReferences {
            resultOf {
                val card = repository.getById(id)
                if (card == null || card.type != WORKSPACE_FILE_ARTIFACT_TYPE || card.content != expectedContent) {
                    return@resultOf RelinkArtifactResult.RECORD_CHANGED
                }
                val file = WorkspaceFileArtifact.decode(card.content) ?: return@resultOf RelinkArtifactResult.RECORD_CHANGED
                mountMutationLock.withLock {
                    val selected = try {
                        target(selectedPath, MountCapability.READ, sessionMountIds(card.sessionId), allowRoot = false)
                    } catch (error: WorkspaceIoException) {
                        Logger.w(TAG, "无法读取重新选择的产物文件: ${error.javaClass.simpleName}")
                        return@withLock RelinkArtifactResult.FILE_UNAVAILABLE
                    }
                    lockedBy(selected) {
                        val digest = fileFingerprint(selected) ?: return@lockedBy RelinkArtifactResult.FILE_UNAVAILABLE
                        val name = selected.relative.substringAfterLast('/')
                        if (!matchesArtifactFile(file, selected, name, digest)) return@lockedBy RelinkArtifactResult.DIFFERENT_FILE
                        if (ProcessWriteGate.restoring || ProcessWriteGate.generation != generation) return@lockedBy RelinkArtifactResult.FAILED
                        val updated = file.copy(path = selected.display, fileName = name, pendingMove = null, contentSha256 = digest)
                        if (repository.updateWorkspaceFileReference(id, expectedContent, updated)) RelinkArtifactResult.SAVED
                        else RelinkArtifactResult.RECORD_CHANGED
                    }
                }
            }.onError { _, error -> Logger.w(TAG, "无法更新产物文件位置", error) }
                .getOrNull() ?: RelinkArtifactResult.FAILED
        }
    }

    private suspend fun matchesArtifactFile(file: WorkspaceFileArtifact, selected: Target, name: String, digest: String): Boolean {
        file.recoverySha256?.let { return digest == it }
        return selected.fs.size(selected.relative) == file.sizeBytes &&
            name.substringAfterLast('.', "").equals(file.fileName.substringAfterLast('.', ""), ignoreCase = true)
    }

    private suspend fun recoverPendingFileReferences() {
        val repository = artifacts ?: return
        val generation = ProcessWriteGate.generation
        if (ProcessWriteGate.restoring) return
        val rows = resultOf { repository.pendingWorkspaceFileReferences() }
            .onError { _, error -> Logger.w(TAG, "无法读取未完成的产物移动", error) }
            .getOrNull() ?: return
        for ((row, file) in rows) {
            val pending = file.pendingMove ?: continue
            resultOf {
                resolveInterruptedMove(file, pending) { recovered ->
                    if (!ProcessWriteGate.restoring && ProcessWriteGate.generation == generation) {
                        repository.updateWorkspaceFileReferences(listOf(WorkspaceArtifactReferenceUpdate(row.id, row.content, recovered.encode())))
                    }
                }
            }
                .onError { _, error -> Logger.w(TAG, "恢复产物引用失败", error) }
        }
    }

    private suspend fun resolveInterruptedMove(
        file: WorkspaceFileArtifact,
        pending: WorkspaceArtifactMove,
        writeReference: suspend (WorkspaceFileArtifact) -> Unit,
    ) {
        val src = target(pending.sourceRoot, MountCapability.READ, scope = null, allowRoot = false)
        if (src.mount.artifactMoveIdentity() != pending.mountIdentity) return
        val scope = setOf(src.mount.id)
        val dst = target(pending.destinationRoot, MountCapability.READ, scope, allowRoot = false)
        if (dst.mount.artifactMoveIdentity() != pending.mountIdentity) return
        val moved = file.afterMove(src.mount.id, src.relative, dst.relative, includesChildren = true) ?: return
        if (moved.path != pending.destinationPath || pending.sha256 == null) return
        val oldFile = target(file.path, MountCapability.READ, scope, allowRoot = false)
        val newFile = target(moved.path, MountCapability.READ, scope, allowRoot = false)
        lockedByPaths(src, dst, oldFile, newFile) {
            val sourceExists = src.fs.exists(src.relative)
            val destinationExists = dst.fs.exists(dst.relative)
            when {
                sourceExists && !destinationExists && fileFingerprint(oldFile) == pending.sha256 ->
                    writeReference(file.copy(pendingMove = null))
                !sourceExists && destinationExists && fileFingerprint(newFile) == pending.sha256 ->
                    writeReference(moved.copy(pendingMove = null))
                else -> Unit
            }
        }
    }

    private suspend fun fileFingerprint(file: Target): String? {
        val size = file.fs.size(file.relative)
        // 产物写入有上限。多读一个字节可识别提供方过期的文件大小。
        if (size !in 0L..MAX_WRITE_BYTES) return null
        return file.fs.readHead(file.relative, size.toInt() + 1)
            ?.takeIf { it.size.toLong() == size }
            ?.let { Hashing.sha256Hex(it) }
    }

    /** 复制（同一挂载内直接复制，跨挂载流式搬运）。源与目标两条路径都上锁。 */
    suspend fun copy(from: String, to: String, scope: Set<String>? = null): OpResult = withContext(Dispatchers.IO) {
        try {
            val src = target(from, MountCapability.READ, scope, allowRoot = false)
            val dst = target(to, MountCapability.WRITE, scope, allowRoot = false)
            lockedByBoth(src, dst) { copyLocked(src, dst) }
        } catch (e: WorkspaceIoException) {
            OpResult.Error(e.message ?: "复制失败")
        }
    }

    /** 持锁段内的复制本体。 */
    private suspend fun copyLocked(src: Target, dst: Target): OpResult {
        if (src.mount.id == dst.mount.id) {
            src.fs.copy(src.relative, dst.relative)
            return OpResult.Success
        }
        if (src.fs.isDirectory(src.relative)) return OpResult.Error("跨挂载只能复制单个文件")
        val input = workspaceIo("读取源文件") {
            src.fs.contentUri(src.relative)
                ?.let(context.contentResolver::openInputStream)
        } ?: return OpResult.Error("读取源文件失败: ${src.display}")
        input.use { dst.fs.writeStream(dst.relative, it, MAX_WRITE_BYTES) }
        return OpResult.Success
    }

    // ── 搜索 ──────────────────────────────────────────────────────────────────

    /**
     * 在工作区内搜索内容。
     *
     * 遍历本会话可见的挂载，逐文件扫描。跳过超限文件、二进制文件与无法解码的文件。
     *
     * @param pattern 要找的文本，或正则（[isRegex] 为真时）
     * @param relativePath 搜索起点，默认全部挂载根目录
     * @param scope 本会话可用的挂载集合，null 表示不限制
     */
    suspend fun grep(
        pattern: String,
        relativePath: String = "",
        isRegex: Boolean = false,
        maxResults: Int = DEFAULT_GREP_MAX_RESULTS,
        scope: Set<String>? = null,
    ): GrepResult = withContext(Dispatchers.IO) {
        if (pattern.isEmpty()) return@withContext GrepResult.Error("pattern 不能为空")
        val regex = if (isRegex) {
            matchOrNull(pattern) ?: return@withContext GrepResult.Error("正则语法错误: $pattern")
        } else {
            null
        }
        try {
            val starts = resolveGrepStarts(relativePath, scope)
            val matches = mutableListOf<GrepMatch>()
            var scanned = 0
            var truncated = false
            for (start in starts) {
                if (matches.size >= maxResults) {
                    truncated = true
                    break
                }
                val outcome = scanMount(start, regex, pattern, maxResults, matches)
                scanned += outcome.scanned
                if (outcome.reachedCap) truncated = true
            }
            GrepResult.Success(matches, scanned, truncated)
        } catch (e: WorkspaceIoException) {
            GrepResult.Error(e.message ?: "搜索失败")
        }
    }

    /** 一次扫描的结果：扫了多少文件、是否撞上命中上限。 */
    private data class ScanOutcome(val scanned: Int, val reachedCap: Boolean)

    /** 搜索起点：一条路径对应一个挂载；空路径时展开到所有可见挂载。 */
    private suspend fun resolveGrepStarts(relativePath: String, scope: Set<String>?): List<Target> {
        val ids = mountStore.mountIds()
        val parsed = WorkspacePathParser.parse(relativePath, ids)
        if (parsed.mountId != null || parsed.relative.isNotEmpty()) {
            return listOf(target(relativePath, MountCapability.READ, scope, allowRoot = true))
        }
        return mountStore.mounts()
            .filter { scope == null || it.id in scope }
            .map(::withCurrentGrant)
            .filter { MountCapability.READ in it.capabilities }
            .map { Target(it, "", fsFor(it), it.id) }
    }

    /** 扫描一条挂载，把命中追加到 [out]。 */
    private suspend fun scanMount(
        start: Target,
        regex: Regex?,
        pattern: String,
        maxResults: Int,
        out: MutableList<GrepMatch>,
    ): ScanOutcome {
        val files = try {
            start.fs.walkFiles(start.relative, MAX_GREP_FILES)
        } catch (e: WorkspaceIoException) {
            Logger.w(TAG, "grep 遍历失败: ${e.message}")
            return ScanOutcome(0, false)
        }
        var scanned = 0
        for (rel in files) {
            if (out.size >= maxResults) return ScanOutcome(scanned, true)
            scanned++
            if (collectHits(start, rel, regex, pattern, maxResults, out)) return ScanOutcome(scanned, true)
        }
        return ScanOutcome(scanned, false)
    }

    /** 扫一个文件并把命中写进 [out]；返回是否因为达到上限而要停。 */
    private suspend fun collectHits(
        start: Target,
        rel: String,
        regex: Regex?,
        pattern: String,
        maxResults: Int,
        out: MutableList<GrepMatch>,
    ): Boolean {
        val size = runCatching { start.fs.size(rel) }.getOrDefault(0L)
        if (size > MAX_GREP_FILE_BYTES) return false
        if (!isReadableTextForGrep(start, rel, size)) return false
        val text = runCatching { start.fs.readText(rel) }.getOrNull() ?: return false
        val display = displayOf(start.mount, rel)
        text.lineSequence().forEachIndexed { idx, line ->
            if (out.size >= maxResults) return@forEachIndexed
            val hit = if (regex != null) regex.containsMatchIn(line) else line.contains(pattern)
            if (hit) out.add(GrepMatch(display, idx + 1, line.take(MAX_GREP_LINE_CHARS)))
        }
        return out.size >= maxResults
    }

    /**
     * grep 前的类型判定。
     *
     * 与 workspace_read 共用 [WorkspaceFileSniffer]，不再另写一份 NUL 规则（两处各写一份
     * 就是本次事故的根源）。只读文件头，不为了判类型先把整份文件拉进内存。
     *
     * @return 可以当文本搜索时返回 true
     */
    private suspend fun isReadableTextForGrep(start: Target, rel: String, size: Long): Boolean {
        val head = runCatching { start.fs.readHead(rel, WorkspaceFileSniffer.HEAD_BYTES) }.getOrNull()
            ?: return false
        return WorkspaceFileSniffer.sniff(head, size).kind == WorkspaceFileKind.TEXT
    }

    /** 编译正则，语法非法时返回 null。 */
    private fun matchOrNull(pattern: String): Regex? = try {
        Regex(pattern)
    } catch (e: Exception) {
        Logger.w(TAG, "grep 正则编译失败: ${e.message}")
        null
    }

    // ── 导入 ──────────────────────────────────────────────────────────────────

    /**
     * 从系统文件选择器选中的 URI 导入一个文件。
     *
     * 流式拷贝，不把整个文件读进内存；目标重名时自动追加序号。
     * 序号判定与落盘在同一次持锁内完成（见 [importInto]）：
     * 只锁写入的话，两个并发导入会算出同一个序号，后写的那次把先写的覆盖掉。
     * URI 只在本次调用期间读取，不保留长期授权。
     *
     * @param uri 系统选择器返回的文件 URI
     * @param targetDirectory 目标目录，空串表示默认挂载根目录
     * @param displayName 可选目标文件名，为空时向系统查询
     */
    suspend fun importFile(uri: Uri, targetDirectory: String, displayName: String? = null, scope: Set<String>? = null): FileImportResult =
        withContext(Dispatchers.IO) {
            try {
                val dir = target(targetDirectory, MountCapability.WRITE, scope, allowRoot = true)
                val rawName = displayName?.trim()?.takeIf { it.isNotEmpty() }
                    ?: queryDisplayName(uri)
                    ?: "imported-file"
                importInto(dir, sanitizeImportedName(rawName), uri, scope)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: WorkspaceIoException) {
                FileImportResult.Error(e.message ?: "文件导入失败")
            } catch (e: Exception) {
                Logger.w(TAG, "importFile 失败: ${e.message}", e)
                FileImportResult.Error("文件导入失败: ${e.message}")
            }
        }

    /** 导出到系统文件选择器刚创建的文档；失败时尝试移除本次创建的副本。 */
    internal suspend fun exportToNewDocument(relativePath: String, destination: Uri, scope: Set<String>? = null): FileExportResult =
        withContext(Dispatchers.IO) {
            if (!DocumentsContract.isDocumentUri(context, destination)) return@withContext FileExportResult.FAILED
            val resolver = context.contentResolver
            var completed = false
            var distinctDocument = true
            var cleanupFailed = false
            try {
                val source = target(relativePath, MountCapability.READ, scope, allowRoot = false)
                lockedBy(source) {
                    val sourceUri = source.fs.contentUri(source.relative)
                        ?: throw WorkspaceIoException("找不到要导出的文件")
                    if (sourceUri == destination) {
                        distinctDocument = false
                        throw WorkspaceIoException("导出位置与原文件相同")
                    }
                    val input = resolver.openInputStream(sourceUri) ?: throw WorkspaceIoException("无法读取原文件")
                    input.use { stream ->
                        val output = resolver.openOutputStream(destination)
                            ?: throw WorkspaceIoException("无法写入所选位置")
                        val operation = currentCoroutineContext()
                        output.use { copyWorkspaceStream(stream, it, Long.MAX_VALUE) { operation.ensureActive() } }
                    }
                }
                completed = true
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Logger.w(TAG, "导出工作区文件失败", error)
            } finally {
                if (!completed && distinctDocument) {
                    cleanupFailed = withContext(NonCancellable) {
                        resultOf { DocumentsContract.deleteDocument(resolver, destination) }
                            .onError { _, error -> Logger.w(TAG, "无法清理未完成的导出文件", error) }
                            .getOrNull() != true
                    }
                }
            }
            when {
                completed -> FileExportResult.SAVED
                cleanupFailed -> FileExportResult.INCOMPLETE
                else -> FileExportResult.FAILED
            }
        }

    internal enum class FileExportResult { SAVED, FAILED, INCOMPLETE }

    /**
     * 持锁的导入本体：先在「目标目录 + 基础文件名」这把锁下算序号，再落盘。
     *
     * 对外层这把基础名锁，是为了让同名的并发导入排队而不是各自算出一模一样的序号；
     * 对实际文件名再取一把锁，是为了跟显式写这个文件的调用也串行。
     * 两把锁只有导入这条路径会同时持有，且顺序固定（先基础名、后实际名）；
     * 若与 move/copy 这类双路径操作碰到同一对路径，最坏是一次等锁超时，不会永久挂住。
     */
    private suspend fun importInto(dir: Target, safeName: String, uri: Uri, scope: Set<String>?): FileImportResult {
        val base = target(displayOf(dir.mount, joinRelative(dir.relative, safeName)), MountCapability.WRITE, scope, allowRoot = false)
        return lockedBy(base) {
            val candidateRel = uniqueName(dir, safeName)
            val dest = target(displayOf(dir.mount, candidateRel), MountCapability.WRITE, scope, allowRoot = false)
            if (pathLocks.keyOf(dest.mount.id, dest.relative) == pathLocks.keyOf(base.mount.id, base.relative)) {
                streamInto(dest, uri)
            } else {
                lockedBy(dest) { streamInto(dest, uri) }
            }
        }
    }

    /** 把 URI 流式拷进 [dest]（调用方负责持锁）。 */
    private suspend fun streamInto(dest: Target, uri: Uri): FileImportResult {
        val input = context.contentResolver.openInputStream(uri)
            ?: return FileImportResult.Error("无法读取所选文件")
        var bytes = 0L
        input.use { stream -> bytes = dest.fs.writeStream(dest.relative, stream, MAX_IMPORT_BYTES) }
        return FileImportResult.Success(dest.display, bytes)
    }

    /** 在目标目录里找一个不冲突的文件名。 */
    private suspend fun uniqueName(dir: Target, safeName: String): String {
        var candidate = joinRelative(dir.relative, safeName)
        if (!dir.fs.exists(candidate)) return candidate
        val dot = safeName.lastIndexOf('.')
        val stem = if (dot > 0) safeName.substring(0, dot) else safeName
        val extension = if (dot > 0) safeName.substring(dot) else ""
        var suffix = 1
        while (true) {
            candidate = joinRelative(dir.relative, "$stem ($suffix)$extension")
            if (!dir.fs.exists(candidate)) return candidate
            suffix++
        }
    }

    /** 把目录相对路径与文件名接起来。 */
    private fun joinRelative(parent: String, name: String): String = if (parent.isEmpty()) name else "$parent/$name"

    private fun queryDisplayName(uri: Uri): String? = runCatching {
        context.contentResolver.query(
            uri,
            arrayOf(android.provider.OpenableColumns.DISPLAY_NAME),
            null,
            null,
            null,
        )?.use { cursor ->
            if (cursor.moveToFirst()) {
                val index = cursor.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                if (index >= 0) cursor.getString(index) else null
            } else {
                null
            }
        }
    }.onFailure { Logger.w(TAG, "读取导入文件名失败: ${it.message}") }.getOrNull()

    private fun sanitizeImportedName(raw: String): String {
        val leaf = raw.trim().substringAfterLast('/').substringAfterLast('\\')
        val cleaned = leaf
            .replace(Regex("[\\u0000-\\u001F]"), "_")
            .replace("..", "_")
            .trim()
        return cleaned.take(MAX_FILE_NAME_LENGTH).ifBlank { "imported-file-${UUID.randomUUID().toString().take(8)}" }
    }

    // ── 结果类型（便于 UI/工具统一处理）──────────────────────────────────────

    /**
     * 工作区内的一条目录/文件条目。
     *
     * @param name 显示名（不含路径）
     * @param relativePath 可回传的路径：默认挂载为相对路径，其他挂载带 `mount:/` 前缀
     * @param isDirectory 是否为目录
     * @param size 字节数（目录恒为 0）
     * @param lastModified 最后修改时间戳（毫秒）
     * @param mountId 条目所在挂载的标识（`main` = 默认工作区）
     * @param mountLabel 挂载展示名；删除确认得说清“这是哪块目录”
     * @param mountSystem 是否系统内置挂载。
     *   内置工作区里的文件要么是导入时的副本、要么是 Muse 自己写的；
     *   用户自己挂进来的目录指向的是手机上的**原目录**，删下去就是真删。
     *   界面必须按这个区分文案，不然一句「不可撤销」同时说错了两种情况。
     */
    data class WorkspaceEntry(
        val name: String,
        val relativePath: String,
        val isDirectory: Boolean,
        val size: Long,
        val lastModified: Long,
        val mountId: String = WorkspaceMount.MAIN_ID,
        val mountLabel: String = "",
        val mountSystem: Boolean = true,
    )

    /**
     * 一条内容命中。
     *
     * @param path 文件路径
     * @param lineNumber 行号（1 起）
     * @param line 命中行内容
     */
    data class GrepMatch(
        val path: String,
        val lineNumber: Int,
        val line: String,
    )

    /** [grep] 的结果。 */
    sealed class GrepResult {
        /**
         * @param matches 命中列表（最多 maxResults 条）
         * @param scannedFiles 实际扫描的文件数
         * @param truncated 是否因命中数达到上限而提前停止
         */
        data class Success(
            val matches: List<GrepMatch>,
            val scannedFiles: Int,
            val truncated: Boolean,
        ) : GrepResult()

        data class Error(val message: String) : GrepResult()
    }

    /** listDir 结果。 */
    sealed class ListResult {
        data class Success(val entries: List<WorkspaceEntry>) : ListResult()

        data class Error(val message: String) : ListResult()
    }

    /** readFile 结果。 */
    sealed class ReadResult {
        /**
         * @param offsetChars 本次读取的起始字符位
         * @param totalChars 文件总字符数
         * @param revision 版本指纹（大小 + 修改时间）；同内容同 revision
         */
        data class Success(
            val content: String,
            val offsetChars: Int = 0,
            val totalChars: Int = content.length,
            val revision: String = "",
        ) : ReadResult()

        /**
         * 目标不是文本：已按内容嗅探判出类型，**没有**解码。
         *
         * 以前这条路会把二进制当 UTF-8 读，返回一堆 U+FFFD 加「还有后续内容」提示，
         * 模型一轮一轮翻页烧 token。现在给调用方一个能据以分流的确定结论。
         *
         * @param display 给用户看的路径
         * @param kind 内容类型
         * @param mimeType 猜出的 MIME，可能为空
         * @param sizeBytes 文件字节数
         * @param note 补充说明（如 UTF-16 编码提醒）
         */
        data class NotText(
            val display: String,
            val kind: WorkspaceFileKind,
            val mimeType: String,
            val sizeBytes: Long,
            val note: String? = null,
        ) : ReadResult()

        data class Error(val message: String) : ReadResult()
    }

    sealed class WriteSnapshot {
        data class Existing(val content: String) : WriteSnapshot()
        data object Missing : WriteSnapshot()
        data class Refused(val reason: String) : WriteSnapshot()
    }

    /** 通用操作（write/delete/mkdir/move/copy）结果。 */
    sealed class OpResult {
        object Success : OpResult()

        data class Error(val message: String) : OpResult()
    }

    /**
     * 读—改—写里「改」这一步的结论，由 [editFile] 的调用方在完整原文上给出。
     */
    sealed class EditDecision {
        /** 放弃写入，[message] 原样回给调用方；文件保持原样。 */
        data class Abort(val message: String) : EditDecision()

        /** 写回 [content]。 */
        data class Commit(val content: String) : EditDecision()
    }

    /** [editFile] 的结果。 */
    sealed class EditResult {
        /** 已写回；[original] 与 [updated] 供调用方渲染 diff。 */
        data class Applied(val original: String, val updated: String) : EditResult()

        /** 判定阶段拒绝，文件未改动。 */
        data class Rejected(val message: String) : EditResult()

        /** 读或写失败（含等锁超时）。 */
        data class Failed(val message: String) : EditResult()
    }

    /** 文件导入结果。 */
    sealed class FileImportResult {
        data class Success(val relativePath: String, val bytes: Long) : FileImportResult()

        data class Error(val message: String) : FileImportResult()
    }

    companion object {
        private const val TAG = "WorkspaceManager"
        private val mountMutationLock = Mutex()

        /** 默认挂载的目录名。 */

        /** 读取文件大小上限：1MB。 */
        const val MAX_READ_BYTES: Long = 1L * 1024 * 1024

        /** 写入文件大小上限：10MB。 */
        const val MAX_WRITE_BYTES: Long = 10L * 1024 * 1024

        /** 文件导入上限：256MB，流式复制不产生整文件内存峰值。 */
        const val MAX_IMPORT_BYTES: Long = 256L * 1024 * 1024

        private const val MAX_FILE_NAME_LENGTH = 180
    }
}

/** grep 单文件大小上限：超过则不读。 */
private const val MAX_GREP_FILE_BYTES: Long = 2L * 1024 * 1024

/** grep 最多检查的文件数。 */
private const val MAX_GREP_FILES: Int = 2000

/** grep 默认命中数上限。 */
private const val DEFAULT_GREP_MAX_RESULTS: Int = 100

/** grep 命中行截断长度。 */
private const val MAX_GREP_LINE_CHARS: Int = 400
