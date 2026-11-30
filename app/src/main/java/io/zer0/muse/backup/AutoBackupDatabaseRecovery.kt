package io.zer0.muse.backup

import android.content.Context
import io.zer0.common.AppJson
import io.zer0.common.Logger
import io.zer0.muse.data.AtomicFileStore
import kotlinx.coroutines.sync.Mutex
import kotlinx.serialization.Serializable
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.UUID

internal val autoBackupOperationMutex = Mutex()

internal class AutoBackupDatabaseRecovery private constructor(
    private val savedFiles: Map<File, File?>,
    private val directory: File,
) {
    fun restore() {
        savedFiles.forEach { (target, saved) ->
            if (saved == null) {
                Files.deleteIfExists(target.toPath())
            } else {
                saved.copyTo(target, overwrite = true)
            }
        }
    }

    fun markCommitted() {
        AtomicFileStore.writeText(File(directory, COMMITTED), "committed")
    }

    companion object {
        fun capture(databases: List<File>, directory: File): AutoBackupDatabaseRecovery {
            check(directory.mkdirs()) { "无法创建恢复保护副本目录" }
            val files = databases.flatMap(::databaseFiles)
            return AutoBackupDatabaseRecovery(
                files.associateWith { current ->
                    // WAL 可能含尚未写进主库文件的已提交内容。
                    if (current.exists()) current.copyTo(File(directory, current.name)) else null
                }, directory,
            )
        }

        fun captureDurable(databases: List<File>, directory: File, settingsFile: File): AutoBackupDatabaseRecovery {
            val recovery = capture(databases, directory)
            val targets = databases.flatMap(::databaseFiles) + settingsFile
            check(targets.map { it.name }.distinct().size == targets.size) { "恢复副本文件名重复" }
            if (settingsFile.exists()) settingsFile.copyTo(File(directory, settingsFile.name))
            val entries = targets.map { target ->
                val saved = File(directory, target.name)
                if (saved.isFile) {
                    FileOutputStream(saved, true).use { it.fd.sync() }
                    RecoveryEntry(target.name, sha256(saved))
                } else {
                    RecoveryEntry(target.name, null)
                }
            }
            AtomicFileStore.writeText(File(directory, READY), AppJson.encodeToString(RecoveryManifest.serializer(), RecoveryManifest(entries)))
            return recovery
        }

        fun recoverPending(context: Context) {
            val databaseNames = listOf("muse.db", "memory.db", "facts.db")
            val allowed = (databaseNames.flatMap { databaseFiles(context.getDatabasePath(it)) } +
                File(context.filesDir, "datastore/muse_settings.preferences_pb")).associateBy { it.name }
            val directories = recoveryDirectories(context.filesDir)
            cleanupRetired(context.filesDir)
            directories.forEach { directory ->
                val ready = File(directory, READY)
                if (!ready.isFile) {
                    discard(directory)
                    return@forEach
                }
                val committed = File(directory, COMMITTED)
                if (committed.isFile) {
                    check(committed.readText() == "committed") { "恢复提交标记损坏" }
                    discard(directory)
                    return@forEach
                }
                val manifest = AppJson.decodeFromString(RecoveryManifest.serializer(), ready.readText())
                check(manifest.entries.isNotEmpty() && manifest.entries.map { it.name }.distinct().size == manifest.entries.size)
                val entryNames = manifest.entries.map { it.name }.toSet()
                check("muse.db" in entryNames && "muse_settings.preferences_pb" in entryNames) { "恢复副本不完整" }
                databaseNames.filter { it in entryNames }.forEach { name ->
                    check(databaseFiles(allowed.getValue(name)).all { it.name in entryNames }) { "数据库恢复副本不完整" }
                }
                manifest.entries.forEach { entry ->
                    check(entry.name in allowed) { "恢复副本包含未知文件" }
                    if (entry.sha256 != null) {
                        val saved = File(directory, entry.name)
                        check(saved.isFile && sha256(saved) == entry.sha256) { "恢复副本损坏" }
                    }
                }
                manifest.entries.forEach { entry ->
                    val target = allowed.getValue(entry.name)
                    if (entry.sha256 == null) {
                        Files.deleteIfExists(target.toPath())
                    } else {
                        target.parentFile?.mkdirs()
                        File(directory, entry.name).copyTo(target, overwrite = true)
                        FileOutputStream(target, true).use { it.fd.sync() }
                    }
                }
                discard(directory)
            }
        }

        internal fun retire(directory: File): File {
            require(directory.name.startsWith(PREFIX)) { "不是恢复副本目录" }
            val retired = File(requireNotNull(directory.parentFile), "$CLEANUP_PREFIX${UUID.randomUUID()}")
            Files.move(directory.toPath(), retired.toPath(), StandardCopyOption.ATOMIC_MOVE)
            return retired
        }

        fun discard(directory: File) {
            if (!directory.exists()) return
            val retired = retire(directory)
            if (!retired.deleteRecursively()) Logger.w("AutoBackupRecovery", "恢复副本清理未完成，稍后重试")
        }

        private fun cleanupRetired(filesDir: File) {
            checkNotNull(filesDir.listFiles()) { "无法读取恢复点目录" }
                .filter { it.isDirectory && it.name.startsWith(CLEANUP_PREFIX) && !Files.isSymbolicLink(it.toPath()) }
                .forEach { if (!it.deleteRecursively()) Logger.w("AutoBackupRecovery", "恢复副本清理未完成，稍后重试") }
        }

        fun hasUncommittedRecovery(filesDir: File): Boolean =
            recoveryDirectories(filesDir).any { directory ->
                val committed = File(directory, COMMITTED)
                File(directory, READY).isFile && (!committed.isFile || committed.readText() != "committed")
            }

        private fun recoveryDirectories(filesDir: File): List<File> =
            checkNotNull(filesDir.listFiles()) { "无法读取恢复点目录" }
                .filter { it.isDirectory && it.name.startsWith(PREFIX) }

        private fun sha256(file: File): String {
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    digest.update(buffer, 0, count)
                }
            }
            return digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
        }

        private const val PREFIX = "auto_restore_recovery_"
        private const val CLEANUP_PREFIX = "auto_restore_cleanup_"
        private const val READY = "recovery.json"
        private const val COMMITTED = "committed"

        fun replace(snapshot: File, target: File) {
            snapshot.copyTo(target, overwrite = true)
            databaseFiles(target).drop(1).forEach { Files.deleteIfExists(it.toPath()) }
        }

        private fun databaseFiles(database: File): List<File> =
            listOf(database, File(database.path + "-wal"), File(database.path + "-shm"), File(database.path + "-journal"))
    }
}

@Serializable
private data class RecoveryEntry(val name: String, val sha256: String?)

@Serializable
private data class RecoveryManifest(val entries: List<RecoveryEntry>)
