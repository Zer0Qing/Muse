package io.zer0.muse.workspace

import android.content.Context
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import io.zer0.common.Logger
import kotlinx.coroutines.CancellationException
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID

/**
 * 发布优先改名，以免在目标目录再占用一份完整文件的空间。
 * 提供方不支持暂存改名时，复制失败会回收新建的副本并尝试恢复原文件名。
 */
internal class SafDocumentBackend(
    private val context: Context,
    private val parent: DocumentFile,
    private val checkActive: () -> Unit,
    private val replaceExisting: Boolean = true,
    private val stages: SafWorkspaceStages? = null,
    private val tree: Uri = parent.uri,
) : SafWriteBackend, AutoCloseable {
    private val stageAccess = AndroidSafStageAccess(context, tree)
    private var stage: SafStageDocument? = null
    private var tracked: SafWorkspaceStages.Handle? = null

    private fun childById(documentId: String): DocumentFile? = parent.listFiles().singleOrNull { it.uri.toString() == documentId }

    override fun openRead(documentId: String): InputStream {
        val doc = childById(documentId) ?: throw WorkspaceIoException("旧内容无法读取")
        return context.contentResolver.openInputStream(doc.uri)
            ?: throw WorkspaceIoException("旧内容无法读取")
    }

    override fun openWrite(documentId: String, mode: String): OutputStream {
        val doc = childById(documentId) ?: throw WorkspaceIoException("写入目标不存在")
        val expected = stage
        if (expected != null && expected.uri == documentId && doc.name != expected.name) {
            throw WorkspaceIoException("暂存文件已变化")
        }
        return context.contentResolver.openOutputStream(doc.uri, mode)
            ?: throw if (mode == "wa") UnsupportedModeException() else WorkspaceIoException("无法写入目标文件")
    }

    override fun createDocument(name: String): String {
        val doc = parent.createFile(SafWorkspaceFs.Companion.MIME_BINARY, name)
            ?: throw WorkspaceIoException("无法创建写入暂存: $name")
        registerStage(doc, name, directory = false)
        return doc.uri.toString()
    }

    fun createDirectoryStage(): DocumentFile {
        val name = safWorkspaceStageName()
        val created = parent.createDirectory(name) ?: throw WorkspaceIoException("无法创建目录复制暂存")
        registerStage(created, name, directory = true)
        return created
    }

    private fun registerStage(doc: DocumentFile, requestedName: String, directory: Boolean) {
        if (doc.isDirectory != directory) throw WorkspaceIoException("系统目录返回的暂存类型不匹配")
        val name = doc.name?.takeIf { it.startsWith(requestedName) }
            ?: throw WorkspaceIoException("系统目录未保留暂存文件名")
        val identity = SafStageDocument(doc.uri.toString(), name, directory)
        stage = identity
        try {
            tracked = stages?.begin(tree.toString(), parent.uri.toString(), identity)
        } catch (error: Exception) {
            discardStage()
            throw error
        }
    }

    fun beginPublication() {
        checkActive()
        tracked?.let { stages?.setPhase(it, SafWorkspaceStages.Phase.PUBLISHING) }
    }

    fun finishRename() {
        runCatching { tracked?.let { stages?.forget(it) } }
            .onFailure { Logger.w("SafDocumentBackend", "系统目录发布完成，保留待核对记录：${it.javaClass.simpleName}") }
    }

    fun finishCopy() {
        runCatching {
            tracked?.let { stages?.setPhase(it, SafWorkspaceStages.Phase.DISPOSABLE) }
            if (!discardStage()) Logger.w("SafDocumentBackend", "结果已核对，暂存留待重新打开目录时清理")
        }.onFailure { Logger.w("SafDocumentBackend", "保留暂存以便下次核对：${it.javaClass.simpleName}") }
    }

    fun discardStage(): Boolean = runCatching {
        val handle = tracked
        if (handle != null && stages != null) return@runCatching stages.reclaim(handle, stageAccess)
        val expected = stage ?: return@runCatching false
        val doc = childById(expected.uri) ?: return@runCatching false
        doc.name == expected.name && doc.isDirectory == expected.directory && doc.delete()
    }.onFailure { Logger.w("SafDocumentBackend", "系统目录暂存留待核对：${it.javaClass.simpleName}") }.getOrDefault(false)

    override fun close() {
        tracked?.let { stages?.release(it) }
    }

    override fun publish(stagingId: String, targetName: String): SafWriteBackend.PublishResult {
        val stagingName = displayName(stagingId)
        val staging = childById(stagingId)?.takeIf { it.name == stagingName }
            ?: return SafWriteBackend.PublishResult.Failed(null, stagingName)
        beginPublication()
        val target = parent.findFile(targetName)
        if (target != null && !replaceExisting) {
            return SafWriteBackend.PublishResult.Failed(null, stagingName, cause = WorkspaceIoException("目标已存在"))
        }
        if (target?.isDirectory == true) {
            return SafWriteBackend.PublishResult.Failed(null, stagingName, cause = WorkspaceIoException("目标是文件夹"))
        }
        val retainedName = target?.let {
            val candidate = "$targetName.muse-original-${UUID.randomUUID()}"
            if (!it.renameTo(candidate)) return SafWriteBackend.PublishResult.Failed(null, stagingName)
            val actualName = it.name ?: candidate
            if (actualName == targetName || childById(it.uri.toString())?.name != actualName) {
                return SafWriteBackend.PublishResult.Failed(
                    actualName,
                    stagingName,
                    cause = WorkspaceIoException("无法核对保留的原文件，请检查目标目录"),
                )
            }
            actualName
        }

        var replacement: SafStageDocument? = null
        try {
            checkActive()
            if (staging.renameTo(targetName)) {
                if (staging.name == targetName && childById(staging.uri.toString())?.name == targetName) {
                    finishRename()
                    return SafWriteBackend.PublishResult.Published(staging.uri.toString())
                }
                throw WorkspaceIoException("系统目录更改了目标文件名")
            }
            if (childById(stagingId)?.name != stagingName || parent.findFile(targetName) != null) {
                throw WorkspaceIoException("无法核对发布状态，请检查目标目录")
            }
            val created = parent.createFile(SafWorkspaceFs.Companion.MIME_BINARY, targetName)
                ?: throw WorkspaceIoException("无法创建目标文件")
            val createdName = created.name ?: throw WorkspaceIoException("无法核对新建文件")
            replacement = SafStageDocument(created.uri.toString(), createdName, directory = false)
            if (createdName != targetName) throw WorkspaceIoException("系统目录更改了目标文件名")
            val resolver = context.contentResolver
            val input = resolver.openInputStream(staging.uri) ?: throw WorkspaceIoException("无法读取暂存文件")
            input.use { source ->
                val output = resolver.openOutputStream(created.uri, "wt") ?: throw WorkspaceIoException("无法写入目标文件")
                output.use { copyWorkspaceStream(source, it, Long.MAX_VALUE, checkActive) }
            }
            checkActive()
            if (childById(created.uri.toString())?.name != targetName) {
                throw WorkspaceIoException("无法核对复制后的目标文件")
            }
            finishCopy()
            return SafWriteBackend.PublishResult.Published(created.uri.toString())
        } catch (error: Exception) {
            val incompleteName = replacement?.let { candidate ->
                val current = childById(candidate.uri)
                if (current != null && current.name == candidate.name && current.isFile && current.delete()) null else candidate.name
            }
            val restored = target != null && incompleteName == null &&
                parent.findFile(targetName) == null && target.renameTo(targetName) &&
                childById(target.uri.toString())?.name == targetName
            if (error is CancellationException) {
                if (incompleteName == null && (target == null || restored)) finishCopy()
                throw error
            }
            return SafWriteBackend.PublishResult.Failed(
                retainedOriginalName = if (restored) null else target?.name ?: retainedName,
                stagingName = staging.name ?: stagingName,
                incompleteName = incompleteName,
                cause = error,
            )
        }
    }

    override fun delete(documentId: String): Boolean = stage?.uri == documentId && discardStage()

    override fun find(name: String): String? =
        parent.findFile(name)?.uri?.toString()

    override fun displayName(documentId: String): String = stage?.takeIf { it.uri == documentId }?.name ?: "暂存文件"
}
