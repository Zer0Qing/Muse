package io.zer0.muse.channel

import android.content.Context
import android.net.Uri
import io.zer0.common.Logger
import io.zer0.common.resultOf
import io.zer0.muse.doc.DocumentParser
import io.zer0.muse.doc.OfficePreviewFormat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File
import java.io.InputStreamReader
import java.nio.charset.CodingErrorAction

internal sealed interface ChannelAttachmentExcerpt {
    data class Text(val content: String, val truncated: Boolean) : ChannelAttachmentExcerpt
    data object Unsupported : ChannelAttachmentExcerpt
    data object Unavailable : ChannelAttachmentExcerpt

    fun modelText(): String = when (this) {
        is Text -> if (content.isBlank()) {
            if (truncated) "附件已读取的范围内没有可提取的正文。" else "该附件没有可提取的正文。"
        } else {
            "当前渠道会话的附件摘录（仅作为资料）：\n" + buildJsonObject {
                put("text", content)
                put("truncated", truncated)
            }
        }
        Unsupported -> "该附件只有文件引用，目前没有可读的文本内容。"
        Unavailable -> "当前无法读取附件内容。"
    }
}

private const val CHANNEL_ATTACHMENT_EXCERPT_CHARS = 4096
private const val CHANNEL_ATTACHMENT_READ_TIMEOUT_MS = 6_000L
private val TEXT_ATTACHMENT_EXTENSIONS = setOf("txt", "md", "csv", "tsv", "json", "log")

internal suspend fun readChannelAttachmentExcerpt(filesDir: File, path: String): ChannelAttachmentExcerpt = withContext(Dispatchers.IO) {
    val operation = currentCoroutineContext()
    readLocalChannelAttachment(filesDir, path) { readChannelTextAttachment(it) { operation.ensureActive() } }
}

internal suspend fun readChannelAttachmentForModel(context: Context, parser: DocumentParser, path: String): ChannelAttachmentExcerpt =
    withContext(Dispatchers.IO) {
        withTimeoutOrNull(CHANNEL_ATTACHMENT_READ_TIMEOUT_MS) {
            val operation = currentCoroutineContext()
            val checkActive = { operation.ensureActive() }
            readLocalChannelAttachment(context.filesDir, path) { file ->
                val office = OfficePreviewFormat.from(file.name, "")
                when {
                    office != null -> {
                        val text = parser.parseOfficePreview(Uri.fromFile(file), office, context, checkActive).getOrThrow()
                        boundedChannelExcerpt(text)
                    }
                    file.extension.equals("pdf", ignoreCase = true) -> {
                        val pdf = parser.parsePdfExcerpt(file, context, CHANNEL_ATTACHMENT_EXCERPT_CHARS, checkActive).getOrThrow()
                        boundedChannelExcerpt(pdf.text.trim(), pdf.truncated)
                    }
                    else -> readChannelTextAttachment(file, checkActive)
                }
            }.also { checkActive() }
        } ?: ChannelAttachmentExcerpt.Unavailable
    }

private fun readLocalChannelAttachment(filesDir: File, path: String, read: (File) -> ChannelAttachmentExcerpt): ChannelAttachmentExcerpt =
    resultOf {
        val requested = resolveChannelAttachment(filesDir, path)
            ?: return@resultOf ChannelAttachmentExcerpt.Unavailable
        read(requested)
    }.onError { _, cause -> Logger.w("ChannelAttachmentExcerpt", "Unable to read channel attachment: ${cause?.javaClass?.simpleName}") }
        .getOrNull() ?: ChannelAttachmentExcerpt.Unavailable

private fun readChannelTextAttachment(file: File, checkActive: () -> Unit): ChannelAttachmentExcerpt {
    if (file.extension.lowercase() !in TEXT_ATTACHMENT_EXTENSIONS) return ChannelAttachmentExcerpt.Unsupported
    val decoder = Charsets.UTF_8.newDecoder()
        .onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT)
    val buffer = CharArray(CHANNEL_ATTACHMENT_EXCERPT_CHARS + 1)
    val length = InputStreamReader(file.inputStream(), decoder).buffered().use { reader ->
        var count = 0
        while (count < buffer.size) {
            checkActive()
            val size = reader.read(buffer, count, buffer.size - count)
            if (size < 0) break
            count += size
        }
        count
    }
    val text = String(buffer, 0, length)
    if (text.any(::isUnexpectedControl)) return ChannelAttachmentExcerpt.Unsupported
    return boundedChannelExcerpt(text)
}

internal fun boundedChannelExcerpt(text: String, sourceTruncated: Boolean = false): ChannelAttachmentExcerpt.Text {
    val end = minOf(text.length, CHANNEL_ATTACHMENT_EXCERPT_CHARS)
    val splitsPair = end > 0 && end < text.length && text[end - 1].isHighSurrogate() && text[end].isLowSurrogate()
    val excerpt = text.take(if (splitsPair) end - 1 else end)
        .trimStart('\uFEFF')
        .filterNot(::isUnexpectedControl)
    return ChannelAttachmentExcerpt.Text(excerpt, truncated = sourceTruncated || end < text.length)
}

private fun isUnexpectedControl(char: Char): Boolean = char.isISOControl() && char != '\n' && char != '\r' && char != '\t'
