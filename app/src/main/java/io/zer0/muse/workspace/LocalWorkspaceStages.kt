package io.zer0.muse.workspace

import io.zer0.common.AppJson
import io.zer0.common.Logger
import io.zer0.common.ProcessWriteGate
import io.zer0.muse.data.AtomicFileStore
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable
import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

internal class LocalWorkspaceStages(
    private val records: File,
    private val active: MutableSet<Path> = processStages,
) {
    @Serializable
    enum class ContentType { DIRECTORY, FILE }

    data class Stage(val directory: Path, val record: File, val owner: String, val fileKey: String?, val type: ContentType) {
        val content: Path get() = directory.resolve(CONTENT)
    }

    @Serializable
    private data class Record(val root: String, val parent: String, val owner: String, val fileKey: String?, val type: ContentType)

    fun begin(root: Path, parent: Path, type: ContentType): Stage {
        val realRoot = root.toRealPath()
        if (!parent.startsWith(realRoot) || parent.toRealPath() != parent) {
            throw WorkspaceIoException("暂存位置不在当前挂载内")
        }
        val id = UUID.randomUUID().toString()
        val owner = UUID.randomUUID().toString()
        val record = File(records, "$id.json")
        val directory = parent.resolve("$PREFIX$id")
        check(active.add(directory))
        var reserved: Stage? = null
        var ready = false
        try {
            Files.createDirectory(directory)
            val stage = Stage(directory, record, owner, readDirectoryKey(directory), type)
            reserved = stage
            val entry = Record(realRoot.toString(), realRoot.relativize(parent).toString(), owner, stage.fileKey, type)
            AtomicFileStore.writeText(record, AppJson.encodeToString(Record.serializer(), entry))
            AtomicFileStore.writeText(directory.resolve(OWNER_FILE).toFile(), owner)
            ready = true
            return stage
        } finally {
            if (!ready) {
                val stage = reserved
                if (stage != null) abandonReservation(stage) else active.remove(directory)
            }
        }
    }

    fun complete(stage: Stage) {
        try {
            if (removeOwnedStage(stage)) Files.deleteIfExists(stage.record.toPath())
        } catch (error: Exception) {
            Logger.w(TAG, "工作区暂存等待下次清理：${error.javaClass.simpleName}")
        } finally {
            active.remove(stage.directory)
        }
    }

    private fun abandonReservation(stage: Stage) {
        try {
            // 登记失败时还没有写入内容，可以直接尝试移除本次创建的空目录。
            if (!removeOwnedStage(stage) && sameDirectory(stage.directory, stage.fileKey)) {
                Files.delete(stage.directory)
            }
            if (Files.notExists(stage.directory, LinkOption.NOFOLLOW_LINKS)) Files.deleteIfExists(stage.record.toPath())
        } catch (error: Exception) {
            Logger.w(TAG, "无法清理未使用的工作区暂存：${error.javaClass.simpleName}")
        } finally {
            active.remove(stage.directory)
        }
    }

    fun recover(root: Path, checkActive: () -> Unit) {
        if (ProcessWriteGate.restoring) return
        val files = records.listFiles()?.takeIf { it.isNotEmpty() } ?: return
        val realRoot = runCatching { root.toRealPath() }
            .onFailure { Logger.w(TAG, "无法核对暂存挂载：${it.javaClass.simpleName}") }.getOrNull() ?: return
        val generation = ProcessWriteGate.generation
        val checkRecovery = {
            checkActive()
            if (ProcessWriteGate.restoring || ProcessWriteGate.generation != generation) {
                throw IOException("暂存恢复已暂停")
            }
        }
        for (file in files) {
            checkActive()
            if (ProcessWriteGate.restoring || ProcessWriteGate.generation != generation) return
            recoverRecord(realRoot, file, checkRecovery)
        }
    }

    fun isActive(path: Path): Boolean = path in active

    private fun recoverRecord(root: Path, file: File, checkActive: () -> Unit) {
        val id = file.name.removeSuffix(".json")
        if (!file.name.endsWith(".json") || !UUID_PATTERN.matches(id)) return
        try {
            if (file.length() !in 1L..MAX_RECORD_BYTES) return
            val record = AppJson.decodeFromString(Record.serializer(), file.readText())
            if (record.root != root.toString() || !UUID_PATTERN.matches(record.owner)) return
            val relativeParent = root.fileSystem.getPath(record.parent)
            if (relativeParent.isAbsolute || relativeParent.any { it.toString() == ".." }) return
            val parent = root.resolve(relativeParent).normalize()
            if (!parent.startsWith(root)) return
            val stage = Stage(parent.resolve("$PREFIX$id"), file, record.owner, record.fileKey, record.type)
            if (!active.add(stage.directory)) return
            try {
                checkActive()
                if (Files.notExists(stage.directory, LinkOption.NOFOLLOW_LINKS) ||
                    (parent.toRealPath() == parent && removeOwnedStage(stage, checkActive))
                ) {
                    Files.deleteIfExists(file.toPath())
                }
            } finally {
                active.remove(stage.directory)
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            Logger.w(TAG, "保留尚无法清理的工作区暂存记录：${error.javaClass.simpleName}")
        }
    }

    private fun removeOwnedStage(stage: Stage, checkActive: () -> Unit = {}): Boolean {
        val (directory, _, owner, fileKey, type) = stage
        if (Files.notExists(directory, LinkOption.NOFOLLOW_LINKS)) return true
        if (!sameDirectory(directory, fileKey)) return false
        val marker = directory.resolve(OWNER_FILE)
        if (fileKey != null && Files.notExists(marker, LinkOption.NOFOLLOW_LINKS)) {
            // 只有原目录仍在且为空时，才能收尾标记删除后中断的清理。
            checkActive()
            Files.delete(directory)
            return true
        }
        if (!matchesOwner(marker, owner)) return false
        val content = stage.content
        if (Files.newDirectoryStream(directory).use { entries -> entries.any { it != marker && it != content } }) return false
        when (type) {
            ContentType.DIRECTORY -> {
                if (!Files.notExists(content, LinkOption.NOFOLLOW_LINKS) && !Files.isDirectory(content, LinkOption.NOFOLLOW_LINKS)) return false
                removeWorkspaceCopyTree(content, checkActive)
            }
            ContentType.FILE -> {
                if (!Files.notExists(content, LinkOption.NOFOLLOW_LINKS) && !Files.isRegularFile(content, LinkOption.NOFOLLOW_LINKS)) return false
                checkActive()
                Files.deleteIfExists(content)
            }
        }
        checkActive()
        Files.delete(marker)
        Files.delete(directory)
        return true
    }

    private fun sameDirectory(directory: Path, fileKey: String?): Boolean =
        Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS) && directory.toRealPath() == directory &&
            (fileKey == null || readDirectoryKey(directory) == fileKey)

    private fun readDirectoryKey(directory: Path): String? =
        Files.readAttributes(directory, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS).fileKey()?.toString()

    private fun matchesOwner(marker: Path, owner: String): Boolean {
        if (!Files.isRegularFile(marker, LinkOption.NOFOLLOW_LINKS)) return false
        val expected = owner.toByteArray(Charsets.UTF_8)
        if (Files.size(marker) != expected.size.toLong()) return false
        return DataInputStream(Files.newInputStream(marker, LinkOption.NOFOLLOW_LINKS)).use { input ->
            val actual = ByteArray(expected.size)
            input.readFully(actual)
            actual.contentEquals(expected) && input.read() < 0
        }
    }

    companion object {
        const val CONTENT = "content"
        private const val PREFIX = ".muse-copy-"
        private const val OWNER_FILE = ".owner"
        private const val TAG = "LocalWorkspaceStages"
        private const val MAX_RECORD_BYTES = 32_768L
        private val UUID_PATTERN = Regex("[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}")
        private val processStages = ConcurrentHashMap.newKeySet<Path>()
    }
}

internal fun removeWorkspaceCopyTree(stage: Path, checkActive: () -> Unit = {}) {
    if (Files.notExists(stage, LinkOption.NOFOLLOW_LINKS)) return
    Files.walkFileTree(stage, object : SimpleFileVisitor<Path>() {
        override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
            checkActive()
            if (dir.toRealPath() != dir) throw IOException("暂存目录已变化")
            return FileVisitResult.CONTINUE
        }

        override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
            checkActive()
            if (file.parent.toRealPath() != file.parent) throw IOException("暂存路径已变化")
            Files.deleteIfExists(file)
            return FileVisitResult.CONTINUE
        }

        override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult {
            checkActive()
            if (exc != null) throw exc
            if (dir.toRealPath() != dir) throw IOException("暂存目录已变化")
            Files.deleteIfExists(dir)
            return FileVisitResult.CONTINUE
        }
    })
}
