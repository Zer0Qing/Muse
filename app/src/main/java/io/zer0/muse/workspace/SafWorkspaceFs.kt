package io.zer0.muse.workspace

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import androidx.documentfile.provider.DocumentFile
import io.zer0.common.Logger
import io.zer0.common.Result
import io.zer0.common.resultOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.InputStream

/**
 * 挂在系统授权目录上的文件系统。
 *
 * 系统分区存储之后，「相册」「下载」这些目录拿不到 [java.io.File]，
 * 只能拿到一个目录 URI，再用文档句柄逐层访问。安全边界由那次授权本身保证：
 * 所有查找都从授权根开始逐段下钻，不拼绝对路径，也就没有越界可言。
 *
 * 写文件用 `wa` 模式追加；部分提供方不支持时把原内容和追加内容流式写入暂存。
 *
 * @param context 应用 Context，用于取 ContentResolver
 * @param treeUri 用户授权目录的持久化 URI
 */
@Suppress("TooManyFunctions")
class SafWorkspaceFs internal constructor(
    private val context: Context,
    private val treeUri: Uri,
    private val stages: SafWorkspaceStages?,
) : WorkspaceFs {
    constructor(context: Context, treeUri: Uri) : this(context, treeUri, null)

    private val root: DocumentFile = DocumentFile.fromTreeUri(context, treeUri)
        ?: throw WorkspaceIoException("无法打开授权目录")
    private val stageAccess = AndroidSafStageAccess(context, treeUri)

    private fun recoverStages(checkActive: () -> Unit) = stages?.recover(treeUri.toString(), stageAccess, checkActive)

    private fun backend(parent: DocumentFile, checkActive: () -> Unit, replaceExisting: Boolean = true): SafDocumentBackend =
        SafDocumentBackend(context, parent, checkActive, replaceExisting, stages, treeUri)

    /** 逐段下钻到目标文档。 */
    private fun find(relative: String): DocumentFile? {
        val segments = relative.split('/').filter { it.isNotEmpty() && it != "." }
        if (segments.any { it == ".." }) return null
        var current: DocumentFile = root
        for (segment in segments) {
            current = current.findFile(segment) ?: return null
        }
        return current
    }

    /** 找到目标文档的父目录与末段名字。 */
    private fun findParent(relative: String): Pair<DocumentFile, String>? {
        val segments = relative.split('/').filter { it.isNotEmpty() && it != "." }
        if (segments.isEmpty() || segments.any { it == ".." }) return null
        var current: DocumentFile = root
        for (segment in segments.dropLast(1)) {
            current = current.findFile(segment)?.takeIf { it.isDirectory } ?: return null
        }
        return current to segments.last()
    }

    /** 逐级创建目录，返回最终目录。 */
    private fun ensureDirectory(relative: String): DocumentFile? {
        val segments = relative.split('/').filter { it.isNotEmpty() && it != "." }
        if (segments.any { it == ".." }) return null
        var current: DocumentFile = root
        for (segment in segments) {
            val existing = current.findFile(segment)
            current = when {
                existing == null -> current.createDirectory(segment) ?: return null
                existing.isDirectory -> existing
                else -> return null
            }
        }
        return current
    }

    override suspend fun list(relative: String): List<FsEntry> = withContext(Dispatchers.IO) {
        val operation = currentCoroutineContext()
        recoverStages { operation.ensureActive() }
        val dir = find(relative) ?: throw WorkspaceIoException("目录不存在: $relative")
        if (!dir.isDirectory) throw WorkspaceIoException("不是文件夹: $relative")
        val base = relative.trim('/')
        dir.listFiles().map { doc ->
            val name = doc.name ?: "(未命名)"
            FsEntry(
                name = name,
                relativePath = if (base.isEmpty()) name else "$base/$name",
                isDirectory = doc.isDirectory,
                size = if (doc.isFile) doc.length() else 0L,
                lastModified = doc.lastModified(),
            )
        }.sortedWith(compareByDescending<FsEntry> { it.isDirectory }.thenBy { it.name.lowercase() })
    }

    override suspend fun exists(relative: String): Boolean = withContext(Dispatchers.IO) {
        if (relative.isBlank()) root.exists() else find(relative)?.exists() == true
    }

    override suspend fun isDirectory(relative: String): Boolean = withContext(Dispatchers.IO) {
        if (relative.isBlank()) root.isDirectory else find(relative)?.isDirectory == true
    }

    override suspend fun size(relative: String): Long = withContext(Dispatchers.IO) {
        find(relative)?.takeIf { it.isFile }?.length() ?: 0L
    }

    override suspend fun lastModified(relative: String): Long = withContext(Dispatchers.IO) {
        find(relative)?.takeIf { it.isFile }?.lastModified() ?: 0L
    }

    override suspend fun readText(relative: String): String = withContext(Dispatchers.IO) {
        val doc = find(relative) ?: throw WorkspaceIoException("文件不存在: $relative")
        if (!doc.isFile) throw WorkspaceIoException("不是文件: $relative")
        workspaceIo("读取") {
            context.contentResolver.openInputStream(doc.uri)?.use { input ->
                input.readBytes().toString(Charsets.UTF_8)
            } ?: throw WorkspaceIoException("无法打开文件: $relative")
        }
    }

    override suspend fun readBytes(relative: String): ByteArray? = withContext(Dispatchers.IO) {
        val doc = find(relative) ?: return@withContext null
        if (!doc.isFile) return@withContext null
        runCatching {
            context.contentResolver.openInputStream(doc.uri)?.use { it.readBytes() }
        }.getOrNull()
    }

    override suspend fun contentUri(relative: String): android.net.Uri? = withContext(Dispatchers.IO) {
        val doc = find(relative) ?: return@withContext null
        if (!doc.isFile) return@withContext null
        doc.uri
    }

    override suspend fun readHead(relative: String, maxBytes: Int): ByteArray? = withContext(Dispatchers.IO) {
        val doc = find(relative) ?: return@withContext null
        if (!doc.isFile) return@withContext null
        runCatching {
            context.contentResolver.openInputStream(doc.uri)?.use { input ->
                val buf = ByteArray(maxBytes.coerceAtLeast(1))
                var filled = 0
                while (filled < buf.size) {
                    val n = input.read(buf, filled, buf.size - filled)
                    if (n < 0) break
                    filled += n
                }
                if (filled == buf.size) buf else buf.copyOf(filled)
            }
        }.getOrNull()
    }

    override suspend fun readTextRange(relative: String, offsetChars: Int, lengthChars: Int): String = withContext(Dispatchers.IO) {
        // 分页读在授权目录上先整份读进来再切片：这里的文件通常是文档与图片说明，
        // 超过上限的读取由上层拦截，不会把大文件拖进内存。
        val text = readText(relative)
        val start = offsetChars.coerceIn(0, text.length)
        val end = (start + lengthChars.coerceAtLeast(1)).coerceAtMost(text.length)
        text.substring(start, end)
    }

    override suspend fun writeText(relative: String, content: String, append: Boolean): Unit = withContext(Dispatchers.IO) {
        val parentAndName = findParent(relative) ?: throw WorkspaceIoException("路径非法: $relative")
        val (parent, name) = parentAndName
        val operation = currentCoroutineContext()
        val checkActive = { operation.ensureActive() }
        recoverStages(checkActive)
        val bytes = content.toByteArray(Charsets.UTF_8)
        backend(parent, checkActive).use { documentBackend ->
            val coordinator = SafWriteCoordinator(documentBackend, checkActive)
            if (append && parent.findFile(name) != null) {
                coordinator.append(name, bytes)
            } else {
                coordinator.writeStream(name, bytes.inputStream(), bytes.size.toLong())
            }
        }
        Unit
    }

    override suspend fun writeStream(relative: String, source: InputStream, maxBytes: Long, replaceExisting: Boolean): Long =
        withContext(Dispatchers.IO) {
            val parentAndName = findParent(relative) ?: throw WorkspaceIoException("路径非法: $relative")
            val (parent, name) = parentAndName
            val operation = currentCoroutineContext()
            val checkActive = { operation.ensureActive() }
            recoverStages(checkActive)
            backend(parent, checkActive, replaceExisting).use { documentBackend ->
                SafWriteCoordinator(documentBackend, checkActive).writeStream(name, source, maxBytes)
            }
        }

    /**
     * 删除一个文件或目录。
     *
     * 不能只报一句「删除失败」就完：`DocumentFile.delete()` 内部把异常吞成 false，
     * 而真实原因恰恰是用户能行动的那部分信息。失败后再走一次 `contentResolver.delete`：
     * 要么真的删掉了（上一档返 false 但文件其实可删），要么拿到原始异常，
     * 具体怎么翻成给人看的话见 [safDeleteReason]。
     */
    override suspend fun delete(relative: String): Unit = withContext(Dispatchers.IO) {
        val doc = find(relative) ?: throw WorkspaceIoException("路径不存在: $relative")
        if (doc.delete()) return@withContext
        val retry = runCatching { context.contentResolver.delete(doc.uri, null, null) }
        if (retry.isSuccess) return@withContext
        throw WorkspaceIoException(safDeleteReason(relative, retry.exceptionOrNull()))
    }

    override suspend fun mkdirs(relative: String): Unit = withContext(Dispatchers.IO) {
        ensureDirectory(relative) ?: throw WorkspaceIoException("目录创建失败: $relative")
    }

    override suspend fun move(from: String, to: String): Unit = withContext(Dispatchers.IO) {
        val src = find(from) ?: throw WorkspaceIoException("源路径不存在: $from")
        if (src.isDirectory && to.startsWith("$from/", ignoreCase = true)) {
            throw WorkspaceIoException("不能把目录移动到自身的子目录")
        }
        val fromParent = findParent(from) ?: throw WorkspaceIoException("路径非法: $from")
        val toParentAndName = findParent(to) ?: throw WorkspaceIoException("目标路径非法: $to")
        val (toParent, toName) = toParentAndName
        if (toParent.findFile(toName) != null) throw WorkspaceIoException("目标已存在: $to")
        if (fromParent.first.uri == toParent.uri && src.renameTo(toName)) {
            if (matchesChild(toParent, toName, src.uri)) return@withContext
            val originalName = fromParent.second
            if (toParent.findFile(originalName) == null &&
                src.renameTo(originalName) &&
                matchesChild(toParent, originalName, src.uri)
            ) {
                throw WorkspaceIoException("系统目录更改了目标名称，已恢复原文件名")
            }
            throw WorkspaceIoException("系统目录更改了目标名称，请在目标目录检查文件")
        }
        copy(from, to)
        if (!src.delete()) throw WorkspaceIoException("移动后清理失败: $from")
    }

    private fun matchesChild(parent: DocumentFile, name: String, uri: Uri): Boolean {
        val resolved = parent.findFile(name)?.uri ?: return false
        if (resolved == uri) return true
        if (resolved.authority != uri.authority) return false
        return resultOf { DocumentsContract.getDocumentId(resolved) == DocumentsContract.getDocumentId(uri) }
            .onError { _, error -> Logger.w("SafWorkspaceFs", "无法核对重命名后的文件", error) }
            .getOrNull() == true
    }

    override suspend fun copy(from: String, to: String): Unit = withContext(Dispatchers.IO) {
        val src = find(from) ?: throw WorkspaceIoException("源路径不存在: $from")
        if (src.isDirectory && to.startsWith("$from/", ignoreCase = true)) {
            throw WorkspaceIoException("不能把目录复制到自身的子目录")
        }
        val (parent, name) = findParent(to) ?: throw WorkspaceIoException("目标路径非法: $to")
        if (parent.findFile(name) != null) throw WorkspaceIoException("目标已存在: $to")
        val operation = currentCoroutineContext()
        val checkActive = { operation.ensureActive() }
        recoverStages(checkActive)
        workspaceIo("复制") { copyDocument(src, parent, name, checkActive) }
    }

    /** 递归复制一个文档到目标目录下。 */
    private fun copyDocument(src: DocumentFile, parent: DocumentFile, name: String, checkActive: () -> Unit) {
        checkActive()
        if (src.isDirectory) copyDirectory(src, parent, name, checkActive) else copyFile(src, parent, name, checkActive)
    }

    private fun copyDirectory(src: DocumentFile, parent: DocumentFile, name: String, checkActive: () -> Unit) {
        backend(parent, checkActive, replaceExisting = false).use { documentBackend ->
            val stage = documentBackend.createDirectoryStage()
            try {
                copyDirectoryContents(src.uri, stage, checkActive)
                checkActive()
            } catch (error: Exception) {
                val cleaned = documentBackend.discardStage()
                if (cleaned || error is CancellationException) throw error
                throw WorkspaceIoException("复制未完成，暂存目录保留为 ${stage.name.orEmpty()}。", error)
            }
            documentBackend.beginPublication()
            if (parent.findFile(name) != null) throw WorkspaceIoException("目标已存在，完整副本保留为 ${stage.name.orEmpty()}。")
            val stageName = stage.name ?: throw WorkspaceIoException("无法核对暂存目录")
            if (stage.renameTo(name)) {
                if (!matchesChild(parent, name, stage.uri)) throw WorkspaceIoException("无法核对改名后的目录，请检查目标位置")
                documentBackend.finishRename()
                return
            }
            if (!matchesChild(parent, stageName, stage.uri) || parent.findFile(name) != null) {
                throw WorkspaceIoException("无法核对目录发布状态，请检查目标位置")
            }
            publishDirectoryByCopy(stage, parent, name, checkActive)
            documentBackend.finishCopy()
        }
    }

    private fun publishDirectoryByCopy(stage: DocumentFile, parent: DocumentFile, name: String, checkActive: () -> Unit) {
        val dir = parent.createDirectory(name)
            ?: throw WorkspaceIoException("无法创建目标目录，完整副本保留为 ${stage.name.orEmpty()}。")
        val createdName = dir.name
        try {
            if (createdName != name) throw WorkspaceIoException("系统目录更改了目标目录名")
            copyDirectoryContents(stage.uri, dir, checkActive)
            checkActive()
            if (!matchesChild(parent, name, dir.uri)) throw WorkspaceIoException("无法核对复制后的目标目录")
        } catch (error: Exception) {
            val cleaned = runCatching {
                createdName != null && matchesChild(parent, createdName, dir.uri) && dir.delete()
            }.onFailure { Logger.w("SafWorkspaceFs", "系统目录未完成的副本留待核对：${it.javaClass.simpleName}") }.getOrDefault(false)
            if (error is CancellationException) throw error
            val hint = if (cleaned) "目录未发布。" else "请检查 ${createdName ?: name}。"
            throw WorkspaceIoException("$hint 完整副本保留为 ${stage.name.orEmpty()}。", error)
        }
    }

    private fun copyDirectoryContents(
        src: Uri,
        target: DocumentFile,
        checkActive: () -> Unit,
        ancestors: MutableSet<Uri> = mutableSetOf(),
    ) {
        if (!ancestors.add(src)) throw WorkspaceIoException("源目录有循环引用")
        try {
            val children = stageAccess.children(src.toString()) ?: throw WorkspaceIoException("无法完整读取源目录")
            for (child in children) {
                checkActive()
                val uri = Uri.parse(child.uri)
                if (child.directory) {
                    val dir = target.createDirectory(child.name) ?: throw WorkspaceIoException("无法复制子目录")
                    if (dir.name != child.name) throw WorkspaceIoException("系统目录更改了子目录名")
                    copyDirectoryContents(uri, dir, checkActive, ancestors)
                } else {
                    copyIntoNewDirectory(uri, target, child.name, checkActive)
                }
            }
        } finally {
            ancestors.remove(src)
        }
    }

    private fun copyIntoNewDirectory(uri: Uri, target: DocumentFile, name: String, checkActive: () -> Unit) {
        val file = target.createFile(MIME_BINARY, name) ?: throw WorkspaceIoException("无法复制文件")
        if (file.name != name) throw WorkspaceIoException("系统目录更改了文件名")
        val source = context.contentResolver.openInputStream(uri) ?: throw WorkspaceIoException("无法读取源文件")
        source.use { input ->
            val output = context.contentResolver.openOutputStream(file.uri, "wt") ?: throw WorkspaceIoException("无法写入副本")
            output.use { copyWorkspaceStream(input, it, Long.MAX_VALUE, checkActive) }
        }
    }

    private fun copyFile(src: DocumentFile, parent: DocumentFile, name: String, checkActive: () -> Unit) {
        workspaceIo("复制") {
            openInput(src).use { input ->
                backend(parent, checkActive, replaceExisting = false).use { documentBackend ->
                    SafWriteCoordinator(documentBackend, checkActive).writeStream(name, input, Long.MAX_VALUE)
                }
            }
        }
    }

    /** 打开源文档的读取流。 */
    private fun openInput(src: DocumentFile): InputStream =
        context.contentResolver.openInputStream(src.uri) ?: throw WorkspaceIoException("无法读取 ${src.name}")

    override suspend fun walkFiles(relative: String, limit: Int): List<String> = withContext(Dispatchers.IO) {
        val out = mutableListOf<String>()
        val start = if (relative.isBlank()) {
            root
        } else {
            find(relative) ?: throw WorkspaceIoException("目录不存在: $relative")
        }
        val base = relative.trim('/')
        fun visit(dir: DocumentFile) {
            for (doc in dir.listFiles()) {
                if (out.size >= limit) return
                val name = doc.name ?: continue
                val rel = if (base.isEmpty()) name else "$base/$name"
                if (doc.isDirectory) {
                    if (!name.startsWith(".")) visit(doc)
                } else {
                    out.add(rel)
                }
            }
        }
        visit(start)
        out
    }

    companion object {
        /** 通用二进制类型：避免部分提供方按类型自动追加扩展名。 */
        internal const val MIME_BINARY = "application/octet-stream"
    }
}

/**
 * 把 SAF 删除失败的原因翻成能行动的一句话。
 *
 * 放在文件级而不是类成员：构造 [SafWorkspaceFs] 需要一个真实 treeUri 与 Context，
 * 把判据绑在那上面只会让人不写测试。此处它是纯函数。
 *
 * `OperationNotImplementedException` 按**类名**比对：它在 API 26 引入，局部单元环上
 * 未必能加载到这个类型，名字比对不需要额外的 mock。
 *
 * 两类异常必须说成两回事：
 *  - Android 11+ 删其他应用拥有的媒体时抛 RecoverableSecurityException（继承
 *    SecurityException）。那不是「不准删」，是「要你再确认一次」；
 *  - OperationNotImplementedException 基本就是只授了读权限的目录。
 */
internal fun safDeleteReason(relative: String, cause: Throwable?): String {
    val name = relative.substringAfterLast('/')
    return when {
        cause is SecurityException ->
            "删除被系统拦下：「$name」属于其他应用，Android 要你再确认一次。请在系统弹窗里批准，或到相册/文件管理器里删除"

        cause?.javaClass?.name == OPERATION_NOT_IMPLEMENTED_CLASS ->
            "删不了「$name」：这个目录只提供了读取能力（挂载时可能只给了读权限）"

        cause == null -> "删除失败：$name"

        else -> "删除失败：$name（${cause.message ?: cause.javaClass.simpleName}）"
    }
}

/** android.content.OperationNotImplementedException 的全限定名。 */
private const val OPERATION_NOT_IMPLEMENTED_CLASS = "android.content.OperationNotImplementedException"
