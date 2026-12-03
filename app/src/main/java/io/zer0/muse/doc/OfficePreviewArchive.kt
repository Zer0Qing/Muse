package io.zer0.muse.doc

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import io.zer0.common.Logger
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.Locale
import java.util.zip.ZipFile

internal enum class OfficePreviewFormat(val extension: String, val mimeType: String) {
    WORD("docx", "application/vnd.openxmlformats-officedocument.wordprocessingml.document"),
    SHEET("xlsx", "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"),
    SLIDES("pptx", "application/vnd.openxmlformats-officedocument.presentationml.presentation"),
    ;

    companion object {
        fun from(name: String, mimeType: String): OfficePreviewFormat? {
            val extension = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
            return entries.firstOrNull { it.extension == extension }
                ?: entries.firstOrNull { it.mimeType.equals(mimeType, ignoreCase = true) }
        }
    }
}

internal interface OfficeDocumentParts {
    fun names(): List<String>
    fun read(name: String): String?
}

/** Only inflate the XML parts requested by the preview, within a shared output budget. */
internal class OfficePreviewArchive(
    private val archive: ZipFile,
    private val checkActive: () -> Unit,
    private var bytesLeft: Long = MAX_EXPANDED_BYTES,
) : OfficeDocumentParts {
    init {
        checkActive()
        if (archive.size() > MAX_PARTS) throw IOException("Office document has too many entries")
    }

    override fun names(): List<String> = archive.entries().asSequence().map { it.name }.toList()

    override fun read(name: String): String? {
        checkActive()
        val entry = archive.getEntry(name) ?: return null
        if (entry.isDirectory) return null
        val limit = minOf(bytesLeft, MAX_XML_BYTES)
        if (entry.size > limit) throw IOException("Office document exceeds the preview budget")
        val output = ByteArrayOutputStream()
        archive.getInputStream(entry).use { input ->
            bytesLeft -= copyBounded(input, output, limit, checkActive)
        }
        return output.toString(Charsets.UTF_8.name()).also {
            if ("<!DOCTYPE" in it) throw IOException("Office preview does not allow XML document type declarations")
        }
    }

    companion object {
        internal const val MAX_SOURCE_BYTES = 20L * 1024 * 1024
        private const val MAX_EXPANDED_BYTES = 16L * 1024 * 1024
        private const val MAX_XML_BYTES = 4L * 1024 * 1024
        private const val MAX_PARTS = 4096

        fun <T> open(context: Context, uri: Uri, checkActive: () -> Unit, read: (OfficePreviewArchive) -> T): T {
            checkActive()
            if (uri.scheme == ContentResolver.SCHEME_FILE) {
                val file = uri.path?.let(::File) ?: throw IOException("Missing local document path")
                if (!file.isFile || file.length() > MAX_SOURCE_BYTES) throw IOException("Office document unavailable for preview")
                return ZipFile(file).use { read(OfficePreviewArchive(it, checkActive)) }
            }
            if (uri.scheme != ContentResolver.SCHEME_CONTENT) throw IOException("Unsupported Office document source")
            // A document provider can return a pipe. Copy only the bounded archive needed for indexed ZIP reads.
            val file = File.createTempFile("office-preview-", ".zip", context.cacheDir)
            try {
                val input = context.contentResolver.openInputStream(uri) ?: throw IOException("Cannot open Office document")
                input.use { source ->
                    file.outputStream().use { copyBounded(source, it, MAX_SOURCE_BYTES, checkActive) }
                }
                checkActive()
                return ZipFile(file).use { read(OfficePreviewArchive(it, checkActive)) }
            } finally {
                if (!file.delete() && file.exists()) Logger.w("OfficePreviewArchive", "无法清理办公文档预览缓存")
            }
        }

        private fun copyBounded(
            source: InputStream,
            destination: OutputStream,
            maxBytes: Long,
            checkActive: () -> Unit,
        ): Long {
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            var total = 0L
            while (true) {
                checkActive()
                val count = source.read(buffer)
                if (count < 0) return total
                if (count.toLong() > maxBytes - total) throw IOException("Office document exceeds the preview budget")
                destination.write(buffer, 0, count)
                total += count
            }
        }
    }
}
