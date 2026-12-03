package io.zer0.muse.backup

import io.zer0.common.Logger
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.io.Closeable
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference

internal data class PortableBackupPreview(
    val exportedAt: Long?,
    val counts: BackupImportSummary,
    val isLegacy: Boolean,
    val hasSettings: Boolean,
)

internal class BackupPasswordRequired(message: String) : IllegalArgumentException(message)

internal object BackupPreviewFiles {
    private const val PREFIX = "muse_restore_preview_"
    private const val SUFFIX = ".tmp"
    private val currentProcessPrefix = "$PREFIX${UUID.randomUUID()}_"

    fun create(cacheDir: File): File = File.createTempFile(currentProcessPrefix, SUFFIX, cacheDir)

    fun removeInterrupted(cacheDir: File) {
        cacheDir.listFiles { file ->
            file.isFile && file.name.startsWith(PREFIX) && file.name.endsWith(SUFFIX) &&
                !file.name.startsWith(currentProcessPrefix)
        }?.forEach(::deletePreparedBackupFile)
    }
}

internal class PreparedBackupImport(
    file: File,
    val preview: PortableBackupPreview,
    internal val password: String?,
) : Closeable {
    private val pendingFile = AtomicReference<File?>(file)

    fun claimFile(): File = checkNotNull(pendingFile.getAndSet(null))

    override fun close() {
        pendingFile.getAndSet(null)?.let(::deletePreparedBackupFile)
    }
}

internal fun deletePreparedBackupFile(file: File) {
    if (!file.delete() && file.exists()) {
        Logger.w("BackupService", "Could not remove the prepared backup")
    }
}

internal fun backupDeclaredCounts(meta: JsonObject, countKeys: Collection<String>): Map<String, Int> =
    buildMap {
        countKeys.forEach { key ->
            val value = meta[key] ?: return@forEach
            val count = (value as? JsonPrimitive)?.contentOrNull?.toIntOrNull()
                ?: error("备份 meta 计数非法: $key")
            require(count >= 0) { "备份 meta 计数不能为负数: $key" }
            put(key, count)
        }
    }

internal fun Map<String, Int>.toBackupImportSummary(): BackupImportSummary =
    BackupImportSummary(
        sessions = get("sessions") ?: 0,
        messages = get("messages") ?: 0,
        assistants = get("assistants") ?: 0,
        knowledgeDocs = get("knowledgeDocs") ?: 0,
        scheduledTasks = get("scheduledTasks") ?: 0,
        quickNotes = get("quickNotes") ?: 0,
        groupChats = get("groupChats") ?: 0,
    )
