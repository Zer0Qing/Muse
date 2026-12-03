package io.zer0.muse.web.a2a

import io.zer0.common.AppJson
import io.zer0.common.Logger
import io.zer0.muse.data.SecureKeyCipher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import java.io.File
import java.util.UUID

internal class A2aResultFiles(private val directory: File, private val cipher: SecureKeyCipher) {
    @Serializable
    private data class Snapshot(val owner: String, val taskId: String, val result: SharedWorkflowResult)

    suspend fun write(task: A2aPhoneTask, result: SharedWorkflowResult): String? = withContext(Dispatchers.IO) {
        val plaintext = AppJson.encodeToString(Snapshot.serializer(), Snapshot(task.owner, task.id, result))
        val encrypted = cipher.encrypt(plaintext)
        if (encrypted.isBlank() || encrypted == plaintext) return@withContext null
        val bytes = encrypted.encodeToByteArray()
        if (bytes.size > MAX_FILE_BYTES || storedBytes() > MAX_TOTAL_BYTES - bytes.size) return@withContext null
        if (!directory.isDirectory && !directory.mkdirs()) return@withContext null
        val id = UUID.randomUUID().toString()
        val file = File(directory, "$id.enc")
        var written = false
        try {
            file.outputStream().use { output ->
                output.write(bytes)
                output.fd.sync()
            }
            written = true
            id
        } finally {
            if (!written) remove(file)
        }
    }

    suspend fun read(task: A2aPhoneTask): SharedWorkflowResult? = withContext(Dispatchers.IO) {
        val file = file(task.resultFileId) ?: return@withContext null
        try {
            val size = file.length()
            if (!file.isFile || size !in 1L..MAX_FILE_BYTES.toLong()) return@withContext null
            val encrypted = file.readText()
            val plaintext = cipher.decryptOrNull(encrypted)?.takeUnless { it == encrypted } ?: return@withContext null
            val snapshot = AppJson.decodeFromString(Snapshot.serializer(), plaintext)
            snapshot.result.takeIf { snapshot.owner == task.owner && snapshot.taskId == task.id && it.file != null && it.isAvailable() }
        } catch (error: java.io.IOException) {
            Logger.w(TAG, "Unable to read approved file snapshot: ${error.javaClass.simpleName}")
            null
        } catch (error: kotlinx.serialization.SerializationException) {
            Logger.w(TAG, "Invalid approved file snapshot: ${error.javaClass.simpleName}")
            null
        }
    }

    suspend fun delete(id: String) = withContext(Dispatchers.IO) { file(id)?.let(::remove) }

    suspend fun sweep(referenced: Set<String>) = withContext(Dispatchers.IO) {
        files().forEach { file -> if (file.nameWithoutExtension !in referenced) remove(file) }
    }

    private fun storedBytes(): Long = files().sumOf(File::length)

    private fun files(): List<File> = directory.listFiles()?.filter { it.extension == "enc" && idPattern.matches(it.nameWithoutExtension) }.orEmpty()

    private fun file(id: String): File? = id.takeIf(idPattern::matches)?.let { File(directory, "$it.enc") }

    private fun remove(file: File) {
        if (!file.delete() && file.exists()) Logger.w(TAG, "Unable to remove an unreferenced file snapshot")
    }

    private companion object {
        const val TAG = "A2aResultFiles"
        const val MAX_FILE_BYTES = 20 * 1024 * 1024
        const val MAX_TOTAL_BYTES = 128L * 1024 * 1024
        val idPattern = Regex("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")
    }
}
