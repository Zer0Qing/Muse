package io.zer0.muse.computenode

import android.content.Context
import android.util.AtomicFile
import io.zer0.muse.data.SecureKeyStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.security.MessageDigest
import java.security.SecureRandom

/** This per-pairing capability stays outside model state, Room, and Android backups. */
internal class BrowserProfileKeyStore(context: Context) {
    private val directory = File(context.noBackupFilesDir, "remote-browser-keys")

    suspend fun keyFor(nodeId: String, create: Boolean): String? = withContext(Dispatchers.IO) {
        lock.withLock {
            val name = MessageDigest.getInstance("SHA-256").digest(nodeId.toByteArray()).profileHex()
            val file = AtomicFile(File(directory, name))
            val existing = try {
                file.readFully().toString(Charsets.UTF_8)
            } catch (_: FileNotFoundException) {
                if (file.baseFile.exists()) throw IOException("Could not read browser profile key")
                null
            }
            if (existing != null) {
                // The general key store accepts legacy plaintext; this capability never does.
                val value = if (existing.startsWith("enc_v1:")) SecureKeyStore.decryptOrNull(existing) else null
                return@withLock value?.takeIf(keyPattern::matches)
                    ?: throw IOException("Could not unlock browser profile key")
            }
            if (!create) return@withLock null
            if (!directory.isDirectory && !directory.mkdirs()) throw IOException("Could not create key directory")
            val key = newBrowserSessionAccess()
            val encoded = SecureKeyStore.encrypt(key)
            if (!encoded.startsWith("enc_v1:")) throw IOException("Could not seal browser profile key")
            val output = file.startWrite()
            try {
                output.write(encoded.toByteArray(Charsets.UTF_8))
                file.finishWrite(output)
            } catch (e: IOException) {
                file.failWrite(output)
                throw e
            }
            key
        }
    }

    private companion object {
        val lock = Mutex()
        val keyPattern = Regex("[0-9a-f]{64}")
    }
}

internal fun newBrowserSessionAccess(): String = ByteArray(32).also(SecureRandom()::nextBytes).profileHex()

private fun ByteArray.profileHex(): String = buildString(size * 2) {
    val alphabet = "0123456789abcdef"
    for (byte in this@profileHex) {
        val value = byte.toInt() and 0xFF
        append(alphabet[value ushr 4])
        append(alphabet[value and 0xF])
    }
}
