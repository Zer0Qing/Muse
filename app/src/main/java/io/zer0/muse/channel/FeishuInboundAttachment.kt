package io.zer0.muse.channel

import io.zer0.ai.core.ProxyProvider
import io.zer0.common.AppJson
import io.zer0.common.Logger
import io.zer0.common.resultOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

@Serializable
data class FeishuInboundAttachment(val messageId: String, val resourceKey: String, val kind: String, val fileName: String = "") {
    companion object {
        internal fun fromMessage(message: JsonObject?): FeishuInboundAttachment? {
            val kind = when (message?.text("message_type")) {
                "image" -> "image"
                "file" -> "file"
                "media" -> "video"
                "audio" -> "audio"
                else -> return null
            }
            val id = message.text("message_id")
            val content = resultOf { AppJson.parseToJsonElement(message.text("content")) as? JsonObject }
                .onError { _, cause -> Logger.w("FeishuInboundAttachment", "Unable to parse attachment reference", cause) }
                .getOrNull() ?: return null
            val key = content.text(if (kind == "image") "image_key" else "file_key")
            if (!resourceId.matches(id) || !resourceId.matches(key)) return null
            return FeishuInboundAttachment(id, key, kind, safeChannelFileName(content.text("file_name")))
        }

        private val resourceId = Regex("[A-Za-z0-9_:-]{1,512}")
        private fun JsonObject?.text(name: String): String = (this?.get(name) as? JsonPrimitive)?.contentOrNull.orEmpty()
    }
}

internal fun feishuMessageResourceUrl(region: String, attachment: FeishuInboundAttachment): HttpUrl {
    val base = if (region == "intl") "https://open.larksuite.com" else "https://open.feishu.cn"
    return base.toHttpUrl().newBuilder()
        .addPathSegments("open-apis/im/v1/messages")
        .addPathSegment(attachment.messageId)
        .addPathSegment("resources")
        .addPathSegment(attachment.resourceKey)
        .addQueryParameter("type", if (attachment.kind == "image") "image" else "file")
        .build()
}

internal fun safeChannelFileName(name: String): String =
    name.replace('\\', '/').substringAfterLast('/').filterNot(Char::isISOControl)
        .trim().trim('.').take(120)

internal sealed interface FeishuAttachmentFetch {
    data class Ready(val base64: String = "", val fileName: String = "") : FeishuAttachmentFetch
    data object Retry : FeishuAttachmentFetch
    data object Unavailable : FeishuAttachmentFetch
}

internal class FeishuAttachmentFetcher(
    private val http: OkHttpClient = resourceHttp,
    private val fetchToken: (ChannelConfig) -> String = { FeishuChannelSender().fetchToken(it).first },
) {
    suspend fun fetch(config: ChannelConfig, attachment: FeishuInboundAttachment, target: File): FeishuAttachmentFetch =
        withContext(Dispatchers.IO) {
            try {
                val request = Request.Builder().url(feishuMessageResourceUrl(config.region, attachment))
                    .header("Authorization", "Bearer ${fetchToken(config)}")
                    .build()
                http.newCall(request).execute().use { response ->
                    if (response.code == 429 || response.code >= 500) return@withContext FeishuAttachmentFetch.Retry
                    if (!response.isSuccessful) return@withContext FeishuAttachmentFetch.Unavailable
                    val body = response.body
                    val limit = if (attachment.kind == "image") MAX_IMAGE_BYTES else MAX_FILE_BYTES
                    if (body.contentLength() > limit) return@withContext FeishuAttachmentFetch.Unavailable
                    if (body.contentType()?.let { it.type == "application" && it.subtype == "json" } == true &&
                        response.header("Content-Disposition").isNullOrBlank()
                    ) return@withContext FeishuAttachmentFetch.Unavailable
                    val createdDir = target.parentFile?.let { it.isDirectory || it.mkdirs() || it.isDirectory } == true
                    if (!createdDir) return@withContext FeishuAttachmentFetch.Retry
                    if (!writeBounded(body.byteStream(), target, limit) { ensureActive() }) {
                        return@withContext FeishuAttachmentFetch.Unavailable
                    }
                    if (attachment.kind == "image") {
                        val base64 = ChannelMediaUtils.toCompactImageBase64(target.readBytes())
                            ?: return@withContext FeishuAttachmentFetch.Unavailable
                        FeishuAttachmentFetch.Ready(base64 = base64)
                    } else {
                        FeishuAttachmentFetch.Ready(fileName = attachment.fileName)
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: IOException) {
                Logger.w("FeishuAttachmentFetcher", "Attachment request could not finish", error)
                FeishuAttachmentFetch.Retry
            } catch (error: IllegalStateException) {
                Logger.w("FeishuAttachmentFetcher", "Attachment or channel credential was unavailable", error)
                FeishuAttachmentFetch.Unavailable
            }
        }

    private fun writeBounded(input: java.io.InputStream, target: File, limit: Long, ensureActive: () -> Unit): Boolean =
        target.outputStream().buffered().use { output ->
            val block = ByteArray(DEFAULT_BUFFER_SIZE)
            var total = 0L
            while (true) {
                ensureActive()
                val count = input.read(block)
                if (count < 0) break
                total += count
                if (total > limit) return@use false
                output.write(block, 0, count)
            }
            total > 0
        }

    private companion object {
        const val MAX_IMAGE_BYTES = 12L * 1024 * 1024
        const val MAX_FILE_BYTES = 32L * 1024 * 1024
        val resourceHttp: OkHttpClient by lazy {
            ProxyProvider.applyTo(OkHttpClient.Builder())
                .followRedirects(false)
                .followSslRedirects(false)
                .callTimeout(20, TimeUnit.SECONDS)
                .build()
        }
    }
}
