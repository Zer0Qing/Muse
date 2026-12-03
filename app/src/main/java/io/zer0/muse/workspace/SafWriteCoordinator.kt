package io.zer0.muse.workspace

import io.zer0.common.Logger
import kotlinx.coroutines.CancellationException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.SequenceInputStream
import java.util.UUID

/**
 * SAF 写入后端。生产实现持有 ContentResolver；测试替身只模拟文档流与发布能力。
 * 文档句柄用不透明 id 表示，避免把 Android DocumentFile 带入状态机。
 */
internal interface SafWriteBackend {
    fun openRead(documentId: String): InputStream
    fun openWrite(documentId: String, mode: String): OutputStream
    fun createDocument(name: String): String
    /**
     * 发布已完整暂存的文档。成功时目标名必须指向新内容；失败时若旧件已改名保留，
     * 返回其实际文件名，供调用方明确告知用户。
     */
    fun publish(stagingId: String, targetName: String): PublishResult
    fun delete(documentId: String): Boolean
    fun find(name: String): String?
    fun displayName(documentId: String): String = documentId

    sealed interface PublishResult {
        data class Published(val stagingId: String) : PublishResult
        data class Failed(
            val retainedOriginalName: String?,
            val stagingName: String?,
            val incompleteName: String? = null,
            val cause: Exception? = null,
        ) : PublishResult
    }
}

/**
 * 工作区写入协议：先把新数据完整流式写入暂存，再由后端发布。
 * 上限按流入字节判断，不把 256 MiB 级文件整体读入内存。
 */
internal class SafWriteCoordinator(
    private val backend: SafWriteBackend,
    private val checkActive: () -> Unit = {},
) {

    /** 完整写入。maxBytes 限制的是新数据的字节数。 */
    fun writeStream(name: String, source: InputStream, maxBytes: Long): Long {
        checkActive()
        val stagingId = workspaceIo("创建暂存") { backend.createDocument(safWorkspaceStageName()) }
        val written = try {
            backend.openWrite(stagingId, "wt").use { output ->
                copyWorkspaceStream(source, output, maxBytes, checkActive)
            }.also { checkActive() }
        } catch (error: Exception) {
            val cleaned = runCatching { backend.delete(stagingId) }.getOrElse {
                Logger.w("SafWriteCoordinator", "无法清理未完成的系统目录写入", it)
                false
            }
            if (!cleaned) Logger.w("SafWriteCoordinator", "系统目录保留了未完成的暂存")
            if (error is CancellationException) throw error
            val reason = when {
                workspaceStorageFull(error) -> WORKSPACE_STORAGE_FULL
                error is WorkspaceIoException -> error.message ?: "写入暂存失败"
                else -> "写入暂存失败"
            }
            val hint = if (cleaned) reason else "$reason 未完成的文件保留为 ${backend.displayName(stagingId)}"
            throw WorkspaceIoException(hint, error)
        }

        return when (val result = workspaceIo("发布写入") { backend.publish(stagingId, name) }) {
            is SafWriteBackend.PublishResult.Published -> written
            is SafWriteBackend.PublishResult.Failed -> {
                val hint = buildList {
                    val cause = result.cause
                    add(when {
                        cause != null && workspaceStorageFull(cause) -> WORKSPACE_STORAGE_FULL
                        cause is WorkspaceIoException && !cause.message.isNullOrBlank() -> cause.message.orEmpty()
                        else -> "写入未完成。"
                    })
                    result.retainedOriginalName?.let { add("原文件保留为 $it。") }
                    result.incompleteName?.let { add("未完成的副本保留为 $it。") }
                    result.stagingName?.let { add("完整暂存文件保留为 $it。") }
                }.joinToString(" ")
                throw WorkspaceIoException(
                    hint,
                    result.cause,
                )
            }
        }
    }

    /** 追加优先使用 wa 流式写入；不支持时退回流式暂存发布协议。 */
    fun append(name: String, bytes: ByteArray) {
        val existing = backend.find(name) ?: throw WorkspaceIoException("追加目标不存在: $name")
        val output = try {
            backend.openWrite(existing, "wa")
        } catch (_: UnsupportedModeException) {
            null
        } catch (error: Exception) {
            throw WorkspaceIoException("追加打开失败，原件未改动: $name", error)
        }
        if (output != null) {
            try {
                output.use { it.write(bytes) }
                return
            } catch (error: Exception) {
                throw WorkspaceIoException("追加写入中途失败，原件可能已变化: $name", error)
            }
        }
        val oldStream = try {
            backend.openRead(existing)
        } catch (error: Exception) {
            throw WorkspaceIoException("旧内容无法读取，已停止追加: $name", error)
        }
        SequenceInputStream(oldStream, bytes.inputStream()).use { writeStream(name, it, Long.MAX_VALUE) }
    }
}

class UnsupportedModeException : IOException("open mode not supported")

internal fun safWorkspaceStageName(): String = "Muse-stage-${UUID.randomUUID()}"
