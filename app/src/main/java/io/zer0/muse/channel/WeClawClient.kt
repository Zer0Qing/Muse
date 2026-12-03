package io.zer0.muse.channel

import io.zer0.common.AppJson
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.UUID
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec
import kotlin.coroutines.coroutineContext

/**
 * v2.0: 微信 ClawBot(iLink)协议客户端 — 纯 HTTP/JSON,4 个端点。
 *
 * 流程:扫码注册(get_bot_qrcode + 轮询 get_qrcode_status)→ 长轮询收消息(getupdates)
 * → 回发(sendmessage)。协议与具体框架无耦合,任何能发 HTTP 请求的程序都可对接。
 *
 * 凭据映射到 [ChannelConfig]:appId=ilink_bot_id,appSecret=bot_token,targetId=ilink_user_id。
 * 回复必须携带来源消息的 context_token(见 [WeClawContextCache])。
 */
internal object WeClawClient {

    /** 默认接入域名(扫码确认响应可能带回 baseurl 覆盖值)。 */
    const val DEFAULT_BASE_URL = "https://ilinkai.weixin.qq.com"

    /** v2.x 遗留收尾:流式下载写盘的块大小(64KB)。 */
    private const val COPY_BUFFER_BYTES = 64 * 1024

    private val HTTP: OkHttpClient by lazy {
        io.zer0.ai.core.ProxyProvider.applyTo(OkHttpClient.Builder())
            .connectTimeout(15, TimeUnit.SECONDS)
            // 长轮询服务端 hold 约 30s,读超时需大于该值
            .readTimeout(45, TimeUnit.SECONDS)
            .build()
    }

    private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
    private val FILE_HTTP by lazy { HTTP.newBuilder().followRedirects(false).followSslRedirects(false).build() }

    /** 绑定二维码信息。 */
    data class QrCodeInfo(val qrcode: String, val imgContent: String)

    /** 扫码状态。status: wait / scaned / confirmed / expired。 */
    data class QrStatus(
        val status: String,
        val botToken: String = "",
        val botId: String = "",
        val userId: String = "",
        val baseUrl: String = "",
    )

    /** 一条入站用户消息。 */
    data class InboundMsg(
        val fromUserId: String,
        val text: String,
        val contextToken: String,
        /** v2.0.1: 媒体载荷(图片/语音/视频/文件);文本消息为 null。 */
        val media: MediaRef? = null,
    )

    /**
     * v2.0.1: 媒体载荷 — 入站 CDN 下载参数。
     *
     * 下载:full_url 优先,否则 `{baseUrl}/download?encrypted_query_param=...`;
     * 解密:AES-128-ECB + PKCS7(aes_key 为 base64(16 raw bytes) 或 base64(hex 32 chars))。
     */
    data class MediaRef(
        /** "image" / "voice" / "video" / "file" */
        val kind: String,
        val aesKeyBase64: String = "",
        val encryptedQueryParam: String = "",
        val fullUrl: String = "",
        val fileName: String = "",
        val durationMs: Long = 0L,
    )

    /** getupdates 结果。buffer 为下次请求携带的同步游标。 */
    data class Updates(val messages: List<InboundMsg>, val buffer: String)

    /** 1. 获取绑定二维码(bot_type=3 为当前公开类型)。 */
    suspend fun getQrCode(baseUrl: String = DEFAULT_BASE_URL): Result<QrCodeInfo> = withContext(Dispatchers.IO) {
        runCatching {
            val url = "${baseUrl.trimEnd('/')}/ilink/bot/get_bot_qrcode?bot_type=3"
            val resp = request("GET", url).getOrThrow()
            val obj = AppJson.parseToJsonElement(resp).jsonObject
            QrCodeInfo(
                qrcode = obj["qrcode"]?.jsonPrimitive?.contentOrNull
                    ?: error("二维码响应缺少 qrcode 字段"),
                imgContent = obj["qrcode_img_content"]?.jsonPrimitive?.contentOrNull.orEmpty(),
            )
        }
    }

    /** 2. 轮询扫码状态;confirmed 时携带凭据。 */
    suspend fun getQrStatus(qrcode: String, baseUrl: String = DEFAULT_BASE_URL): Result<QrStatus> = withContext(Dispatchers.IO) {
        runCatching {
            val url = "${baseUrl.trimEnd('/')}/ilink/bot/get_qrcode_status" +
                "?qrcode=${java.net.URLEncoder.encode(qrcode, "UTF-8")}"
            val resp = request(
                "GET",
                url,
                headers = mapOf("iLink-App-ClientVersion" to "1"),
            ).getOrThrow()
            val obj = AppJson.parseToJsonElement(resp).jsonObject
            QrStatus(
                status = obj["status"]?.jsonPrimitive?.contentOrNull ?: "wait",
                botToken = obj["bot_token"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                botId = obj["ilink_bot_id"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                userId = obj["ilink_user_id"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                baseUrl = obj["baseurl"]?.jsonPrimitive?.contentOrNull.orEmpty(),
            )
        }
    }

    /** 3. 长轮询收消息(服务端 hold 约 30s,无消息返回空列表)。 */
    suspend fun getUpdates(botToken: String, buffer: String, baseUrl: String = DEFAULT_BASE_URL): Result<Updates> =
        withContext(Dispatchers.IO) {
            runCatching {
                val url = "${baseUrl.trimEnd('/')}/ilink/bot/getupdates"
                val body = buildJsonObject {
                    put("get_updates_buf", buffer)
                    putJsonObject("base_info") { put("channel_version", "0.1.0") }
                }.toString()
                val resp = request(
                    "POST",
                    url,
                    body,
                    headers = mapOf(
                        "Authorization" to "Bearer $botToken",
                        "AuthorizationType" to "ilink_bot_token",
                        "X-WECHAT-UIN" to randomUin(),
                    ),
                ).getOrThrow()
                val obj = AppJson.parseToJsonElement(resp).jsonObject
                val ret = obj["ret"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: 0
                if (ret != 0) error("iLink ret=$ret: ${resp.take(200)}")
                val messages = parseMessages(obj["msgs"] as? JsonArray ?: JsonArray(emptyList()))
                Updates(
                    messages = messages,
                    buffer = obj["get_updates_buf"]?.jsonPrimitive?.contentOrNull ?: buffer,
                )
            }
        }

    /** 4. 发送消息(message_type=2 / message_state=2 表示完成的 Bot 消息)。 */
    suspend fun sendMessage(
        botToken: String,
        toUserId: String,
        text: String,
        contextToken: String?,
        baseUrl: String = DEFAULT_BASE_URL,
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val url = "${baseUrl.trimEnd('/')}/ilink/bot/sendmessage"
            val msg = buildJsonObject {
                put("to_user_id", toUserId)
                put("client_id", UUID.randomUUID().toString())
                put("message_type", 2)
                put("message_state", 2)
                putJsonArray("item_list") {
                    addJsonObject {
                        put("type", 1)
                        putJsonObject("text_item") { put("text", text) }
                    }
                }
                if (!contextToken.isNullOrBlank()) put("context_token", contextToken)
            }
            val body = buildJsonObject { put("msg", msg) }.toString()
            val resp = request(
                "POST",
                url,
                body,
                headers = mapOf(
                    "Authorization" to "Bearer $botToken",
                    "AuthorizationType" to "ilink_bot_token",
                ),
                delivery = true,
            ).getOrThrow()
            val obj = channelDeliveryObject(resp)
            val ret = obj["ret"]?.jsonPrimitive?.contentOrNull?.toIntOrNull()
            if (ret != null && ret != 0) error("iLink send ret=$ret: ${resp.take(200)}")
        }
    }

    suspend fun sendWorkflowFile(config: ChannelConfig, file: ChannelOutgoingFile, canSend: suspend () -> Boolean): Result<Unit> =
        withContext(Dispatchers.IO) {
            runCatching {
                val token = requireNotNull(file.replyContextToken?.takeIf(String::isNotBlank))
                val headers = mapOf(
                    "Authorization" to "Bearer ${config.appSecret.trim()}",
                    "AuthorizationType" to "ilink_bot_token",
                    "X-WECHAT-UIN" to randomUin(),
                )
                val rawKey = ByteArray(16).also(SecureRandom()::nextBytes)
                val key = rawKey.joinToString("") { "%02x".format(it) }
                val fileKey = UUID.randomUUID().toString().replace("-", "")
                val cipher = Cipher.getInstance("AES/ECB/PKCS5Padding").apply {
                    init(Cipher.ENCRYPT_MODE, SecretKeySpec(rawKey, "AES"))
                }
                val encrypted = cipher.doFinal(file.bytes)
                if (!canSend()) throw ChannelWorkflowFileRouteChanged()
                val upload = workflowFilePreparation { requestWorkflowFileUpload(file, fileKey, key, encrypted.size, headers) }
                if (!canSend()) throw ChannelWorkflowFileRouteChanged()
                val download = workflowFilePreparation { uploadWorkflowFile(upload, encrypted) }
                if (!canSend()) throw ChannelWorkflowFileRouteChanged()
                val body = buildJsonObject {
                    putJsonObject("msg") {
                        put("from_user_id", "")
                        put("to_user_id", file.target)
                        put("client_id", file.dispatchId)
                        put("message_type", 2)
                        put("message_state", 2)
                        put("context_token", token)
                        putJsonArray("item_list") {
                            addJsonObject {
                                put("type", 4)
                                putJsonObject("file_item") {
                                    put("file_name", file.name)
                                    put("len", file.bytes.size.toString())
                                    putJsonObject("media") {
                                        put("encrypt_query_param", download)
                                        put("aes_key", Base64.getEncoder().encodeToString(key.encodeToByteArray()))
                                        put("encrypt_type", 1)
                                    }
                                }
                            }
                        }
                    }
                    put("base_info", workflowFileBaseInfo())
                }
                val raw = request(
                    "POST", "$DEFAULT_BASE_URL/ilink/bot/sendmessage", body.toString(), headers,
                    delivery = true, fileTransfer = true,
                ).getOrThrow()
                val receipt = channelDeliveryObject(raw)
                val ret = (receipt["ret"] as? JsonPrimitive)?.contentOrNull?.toIntOrNull()
                val errorCode = (receipt["errcode"] as? JsonPrimitive)?.contentOrNull?.toIntOrNull()
                check((ret == null || ret == 0) && (errorCode == null || errorCode == 0)) { "WeChat file message rejected" }
                if (ret == null) throw ChannelDeliveryUnconfirmed()
            }
        }

    private fun requestWorkflowFileUpload(
        file: ChannelOutgoingFile, fileKey: String, key: String, encryptedBytes: Int, headers: Map<String, String>,
    ): HttpUrl {
        val md5 = MessageDigest.getInstance("MD5").digest(file.bytes).joinToString("") { "%02x".format(it) }
        val body = buildJsonObject {
            put("filekey", fileKey)
            put("media_type", 3)
            put("to_user_id", file.target)
            put("rawsize", file.bytes.size)
            put("rawfilemd5", md5)
            put("filesize", encryptedBytes)
            put("no_need_thumb", true)
            put("aeskey", key)
            put("base_info", workflowFileBaseInfo())
        }
        val raw = request(
            "POST", "$DEFAULT_BASE_URL/ilink/bot/getuploadurl", body.toString(), headers, fileTransfer = true,
        ).getOrThrow()
        val receipt = channelDeliveryObject(raw)
        val ret = (receipt["ret"] as? JsonPrimitive)?.contentOrNull?.toIntOrNull()
        check(ret == null || ret == 0) { "WeChat rejected file upload setup" }
        val fullUrl = (receipt["upload_full_url"] as? JsonPrimitive)?.contentOrNull.orEmpty()
        val param = (receipt["upload_param"] as? JsonPrimitive)?.contentOrNull.orEmpty()
        return requireNotNull(weClawWorkflowUploadUrl(fullUrl, param, fileKey)) { "WeChat file upload URL unavailable" }
    }

    private fun uploadWorkflowFile(upload: HttpUrl, encrypted: ByteArray): String {
        val request = Request.Builder().url(upload)
            .post(encrypted.toRequestBody("application/octet-stream".toMediaType())).build()
        return FILE_HTTP.newCall(request).execute().use { response ->
            check(response.code == 200) { "WeChat file upload rejected" }
            response.header("x-encrypted-param")?.takeIf(String::isNotBlank) ?: error("WeChat file upload receipt has no key")
        }
    }

    private fun workflowFileBaseInfo(): JsonObject = buildJsonObject {
        put("channel_version", io.zer0.muse.BuildConfig.VERSION_NAME)
        put("bot_agent", "Muse")
    }

    /**
     * 解析 msgs 数组(仅 message_type=1 的用户消息)。
     *
     * v2.0.1: 按 item 拆分 — 文本/语音转写为文本条目,图片/视频/文件附带 [MediaRef] 供下载;
     * 语音转写来自 iLink 服务端(voice_item.text),无需本地 ASR。
     */
    private fun parseMessages(array: JsonArray): List<InboundMsg> {
        val result = mutableListOf<InboundMsg>()
        for (element in array) {
            val obj = element as? JsonObject ?: continue
            val type = obj["message_type"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: 1
            if (type != 1) continue
            val from = obj["from_user_id"]?.jsonPrimitive?.contentOrNull.orEmpty()
            if (from.isBlank()) continue
            val contextToken = obj["context_token"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val items = obj["item_list"] as? JsonArray ?: continue
            for (itemElement in items) {
                val itemObj = itemElement as? JsonObject ?: continue
                val itemType = itemObj["type"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: continue
                when (itemType) {
                    1 -> { // TEXT
                        val text = itemObj["text_item"]?.jsonObject
                            ?.get("text")?.jsonPrimitive?.contentOrNull.orEmpty()
                        if (text.isNotBlank()) {
                            result += InboundMsg(
                                fromUserId = from,
                                text = text,
                                contextToken = contextToken,
                            )
                        }
                    }
                    3 -> { // VOICE — 服务端自带 ASR 转写
                        val asr = itemObj["voice_item"]?.jsonObject
                            ?.get("text")?.jsonPrimitive?.contentOrNull.orEmpty()
                        result += InboundMsg(
                            fromUserId = from,
                            text = asr.ifBlank { "[语音]" },
                            contextToken = contextToken,
                        )
                    }
                    2, 4, 5 -> { // IMAGE / FILE / VIDEO
                        val kind = when (itemType) {
                            2 -> "image"
                            5 -> "video"
                            else -> "file"
                        }
                        val sub = itemObj["${kind}_item"]?.jsonObject
                        val media = sub?.get("media")?.jsonObject
                        // IMAGE 的 aes_key 可能以原始 hex 放在 image_item.aeskey。
                        val aesKey = media?.get("aes_key")?.jsonPrimitive?.contentOrNull.orEmpty()
                            .ifBlank {
                                sub?.get("aeskey")?.jsonPrimitive?.contentOrNull
                                    ?.let { hex -> runCatching { hexToBase64Key(hex) }.getOrDefault("") }
                                    .orEmpty()
                            }
                        result += InboundMsg(
                            fromUserId = from,
                            text = "",
                            contextToken = contextToken,
                            media = MediaRef(
                                kind = kind,
                                aesKeyBase64 = aesKey,
                                encryptedQueryParam = media?.get("encrypt_query_param")
                                    ?.jsonPrimitive?.contentOrNull.orEmpty(),
                                fullUrl = media?.get("full_url")
                                    ?.jsonPrimitive?.contentOrNull.orEmpty(),
                                fileName = sub?.get("file_name")
                                    ?.jsonPrimitive?.contentOrNull.orEmpty(),
                                durationMs = sub?.get("duration_ms")
                                    ?.jsonPrimitive?.contentOrNull?.toLongOrNull() ?: 0L,
                            ),
                        )
                    }
                    else -> continue
                }
            }
        }
        return result
    }

    /**
     * v2.0.1: 下载并解密媒体载荷(IMAGE/VOICE/VIDEO/FILE)。
     *
     * full_url 优先,否则走 `{baseUrl}/download?encrypted_query_param=...`(CDN 链接自带鉴权参数)。
     * 一次性读入内存,仅适用于小体积媒体(图片/语音);大文件请用 [downloadMediaToFile]。
     */
    suspend fun downloadMedia(media: MediaRef, baseUrl: String = DEFAULT_BASE_URL): Result<ByteArray> = withContext(Dispatchers.IO) {
        runCatching {
            require(media.aesKeyBase64.isNotBlank()) { "媒体缺少 aes_key" }
            val url = mediaUrl(media, baseUrl)
            val ciphertext = requestBytes(url).getOrThrow()
            decryptAesEcb(ciphertext, media.aesKeyBase64)
        }
    }

    /**
     * v2.x 遗留收尾:流式下载并解密媒体到文件(边下边写,不在内存中堆积整个文件)。
     *
     * 与 [downloadMedia](一次性 readBytes)不同:以 CipherInputStream 包装响应字节流,
     * 按块边解密边写盘;写入明文字节数超过 [maxBytes] 立即中止并删除半成品文件。
     * 适用于微信入站的视频/文件等大体积媒体。
     *
     * 协程取消(如 withTimeoutOrNull 超时)会在块循环中被检出,并向上抛 CancellationException。
     *
     * @return 成功:写入的明文字节数;失败:Result.failure(超限为 [MediaTooLargeException])
     */
    suspend fun downloadMediaToFile(media: MediaRef, targetFile: File, maxBytes: Long, baseUrl: String = DEFAULT_BASE_URL): Result<Long> =
        withContext(Dispatchers.IO) {
            val ctx = coroutineContext
            try {
                require(media.aesKeyBase64.isNotBlank()) { "媒体缺少 aes_key" }
                val url = mediaUrl(media, baseUrl)
                val key = parseAesKey(media.aesKeyBase64)
                val cipher = javax.crypto.Cipher.getInstance("AES/ECB/PKCS5Padding").apply {
                    init(
                        javax.crypto.Cipher.DECRYPT_MODE,
                        javax.crypto.spec.SecretKeySpec(key, "AES"),
                    )
                }
                targetFile.parentFile?.let { if (!it.exists()) it.mkdirs() }
                val request = Request.Builder().url(url).get().build()
                val total = HTTP.newCall(request).execute().use { resp ->
                    if (!resp.isSuccessful) error("HTTP ${resp.code}")
                    val body = resp.body ?: error("响应体为空")
                    body.byteStream().use { raw ->
                        javax.crypto.CipherInputStream(raw, cipher).use { decrypted ->
                            targetFile.outputStream().buffered().use { out ->
                                val buffer = ByteArray(COPY_BUFFER_BYTES)
                                var written = 0L
                                while (true) {
                                    ctx.ensureActive()
                                    val read = decrypted.read(buffer)
                                    if (read < 0) break
                                    written += read
                                    if (written > maxBytes) {
                                        throw MediaTooLargeException(
                                            "媒体超出大小上限(${maxBytes / 1024 / 1024}MB)",
                                        )
                                    }
                                    out.write(buffer, 0, read)
                                }
                                out.flush()
                                written
                            }
                        }
                    }
                }
                Result.success(total)
            } catch (e: kotlinx.coroutines.CancellationException) {
                runCatching { if (targetFile.exists()) targetFile.delete() }
                throw e
            } catch (e: Exception) {
                runCatching { if (targetFile.exists()) targetFile.delete() }
                Result.failure(e)
            }
        }

    /** 构造媒体下载 URL:full_url 优先,否则走 CDN download 端点。 */
    private fun mediaUrl(media: MediaRef, baseUrl: String): String {
        val full = media.fullUrl.trim()
        if (full.isNotBlank()) return full
        require(media.encryptedQueryParam.isNotBlank()) { "媒体缺少下载参数" }
        return "${baseUrl.trimEnd('/')}/download?encrypted_query_param=" +
            java.net.URLEncoder.encode(media.encryptedQueryParam, "UTF-8")
    }

    /** 二进制下载(GET,无额外鉴权头 — CDN 参数自带鉴权)。 */
    private fun requestBytes(url: String): Result<ByteArray> = runCatching {
        val request = Request.Builder().url(url).get().build()
        HTTP.newCall(request).execute().use { resp ->
            if (!resp.isSuccessful) error("HTTP ${resp.code}")
            resp.body.bytes()
        }
    }

    /** AES-128-ECB + PKCS7 解密(aes_key 支持 base64(16 raw bytes) 与 base64(hex 32 chars) 两种编码)。 */
    private fun decryptAesEcb(ciphertext: ByteArray, aesKeyBase64: String): ByteArray {
        val key = parseAesKey(aesKeyBase64)
        val cipher = javax.crypto.Cipher.getInstance("AES/ECB/PKCS5Padding")
        cipher.init(
            javax.crypto.Cipher.DECRYPT_MODE,
            javax.crypto.spec.SecretKeySpec(key, "AES"),
        )
        return cipher.doFinal(ciphertext)
    }

    private fun parseAesKey(aesKeyBase64: String): ByteArray {
        val decoded = android.util.Base64.decode(aesKeyBase64, android.util.Base64.DEFAULT)
        if (decoded.size == 16) return decoded
        if (decoded.size == 32) return hexToBytes(String(decoded, Charsets.US_ASCII))
        error("aes_key 长度异常: ${decoded.size} bytes")
    }

    /** 原始 hex(32 字符) → base64(16 raw bytes);用于 image_item.aeskey 的兼容转换。 */
    private fun hexToBase64Key(hex: String): String {
        val bytes = hexToBytes(hex)
        return android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP)
    }

    private fun hexToBytes(hex: String): ByteArray {
        require(hex.length % 2 == 0) { "hex 长度非法: ${hex.length}" }
        return ByteArray(hex.length / 2) { i ->
            hex.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
    }

    /** 发起 HTTP 请求;非 2xx 抛带响应片段的异常。 */
    private fun request(
        method: String,
        url: String,
        body: String? = null,
        headers: Map<String, String> = emptyMap(),
        delivery: Boolean = false,
        fileTransfer: Boolean = false,
    ): Result<String> =
        runCatching {
            val builder = Request.Builder().url(url)
            headers.forEach { (k, v) -> builder.header(k, v) }
            when (method) {
                "GET" -> builder.get()
                else -> builder.post((body ?: "{}").toRequestBody(JSON_MEDIA).forChannelDelivery(delivery))
            }
            val client = if (fileTransfer) FILE_HTTP else HTTP
            client.newCall(builder.build()).execute().use { resp ->
                val text = resp.body.string()
                if (!resp.isSuccessful) error("HTTP ${resp.code}: ${text.take(300)}")
                text
            }
        }

    /** 每次请求随机生成的设备标识(协议要求,base64)。 */
    private fun randomUin(): String {
        val bytes = ByteArray(12).also { java.util.Random().nextBytes(it) }
        return android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP)
    }
}

internal fun weClawWorkflowUploadUrl(fullUrl: String, param: String, fileKey: String): HttpUrl? {
    if (fullUrl.isBlank()) {
        if (param.isBlank()) return null
        return "https://novac2c.cdn.weixin.qq.com/c2c/upload".toHttpUrl().newBuilder()
            .addQueryParameter("encrypted_query_param", param).addQueryParameter("filekey", fileKey).build()
    }
    val url = fullUrl.toHttpUrlOrNull() ?: return null
    return url.takeIf {
        it.isHttps && it.port == 443 && it.username.isEmpty() && it.password.isEmpty() && it.fragment == null &&
            it.host.endsWith(".weixin.qq.com")
    }
}

/**
 * v2.x 遗留收尾:媒体流式下载超出大小上限时抛出。
 *
 * 供 [WeClawClient.downloadMediaToFile] 调用方区分"超限"与"网络/解析失败",
 * 前者只记录占位文本,不保留半成品文件。
 */
internal class MediaTooLargeException(message: String) : Exception(message)

/**
 * v2.0: 最近一条入站消息的 context_token 缓存。
 *
 * iLink 协议要求回发消息必须携带来源消息的 context_token;
 * 接收器在收到消息时写入,发送器在回发时读取。
 */
internal object WeClawContextCache {
    private val tokens = java.util.concurrent.ConcurrentHashMap<Pair<String, String>, String>()

    fun put(scope: String, userId: String, token: String) {
        if (userId.isNotBlank() && token.isNotBlank()) tokens[scope to userId] = token
    }

    fun get(scope: String, userId: String): String? = tokens[scope to userId]
}
