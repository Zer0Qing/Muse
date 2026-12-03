package io.zer0.muse.channel

import android.content.Context
import io.zer0.common.Logger
import io.zer0.muse.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID

/**
 * v1.0.92: 渠道管理器 — 配置 CRUD + 发送分发。
 *
 * v1 范围(发送侧):把 Muse 的文本推送到飞书 / QQ 等平台;
 * 接收侧(事件长连接 / webhook)与配置 UI、LLM 工具分步推进。
 */
class ChannelManager(context: Context) {

    private val appContext = context.applicationContext
    private val store = ChannelStore(File(context.filesDir, "channel_configs.json"))
    private val mutex = Mutex()

    private val _channels = MutableStateFlow<List<ChannelConfig>>(emptyList())
    val channels: StateFlow<List<ChannelConfig>> = _channels.asStateFlow()

    init {
        // 启动自检：媒体能力声明缺字段在这里就炸，不留到用户发图时。
        validateChannelCapabilities()
    }

    private val senders: Map<ChannelPlatform, ChannelSender> = mapOf(
        ChannelPlatform.FEISHU to FeishuChannelSender(),
        ChannelPlatform.QQ to QqChannelSender(),
        ChannelPlatform.WECLAW to WeClawChannelSender(),
        ChannelPlatform.TELEGRAM to TelegramChannelSender(),
        ChannelPlatform.DINGTALK to DingtalkChannelSender(),
    )

    /** 该平台的媒体能力表。 */
    fun mediaCapabilitiesOf(platform: ChannelPlatform): io.zer0.muse.channel.MediaCapabilities = platform.capabilities.mediaCapabilities

    /** 加载持久化配置(应用启动或页面进入时调用)。 */
    suspend fun refresh() {
        mutex.withLock {
            _channels.value = store.load()
        }
    }

    /** 新增/更新配置并持久化。 */
    suspend fun upsert(config: ChannelConfig) {
        writeConfig(config, expectedRouteId = null)
    }

    internal suspend fun upsertIfRouteCurrent(config: ChannelConfig): Boolean =
        writeConfig(config, expectedRouteId = config.replyRouteId)

    private suspend fun writeConfig(config: ChannelConfig, expectedRouteId: String?): Boolean = mutex.withLock {
        val previous = _channels.value.firstOrNull { it.id == config.id }
        if (expectedRouteId != null && previous?.replyRouteId != expectedRouteId) return@withLock false
        val recorded = config.withReplyRouteFrom(previous)
        val updated = _channels.value.filterNot { it.id == config.id } + recorded
        store.save(updated)
        _channels.value = updated
        true
    }

    /** 删除配置并清理运行时状态与联系人元数据。 */
    suspend fun remove(id: String) {
        val removedScope = mutex.withLock {
            val scope = _channels.value.firstOrNull { it.id == id }?.replyScope
            val updated = _channels.value.filterNot { it.id == id }
            store.save(updated)
            _channels.value = updated
            scope
        }
        ChannelRuntimeRegistry.remove(id)
        ChannelContactMetaStore.removeForChannel(removedScope ?: id)
    }

    /**
     * 向指定渠道发送文本;所有失败都收敛为结果对象,不抛异常。
     *
     * [targetOverride] 供自动回复"回发到消息来源"使用(见 [ChannelSender.sendText])。
     */
    suspend fun sendText(channelId: String, text: String, targetOverride: String? = null): ChannelSendResult =
        sendTextWithOptions(channelId, text, ChannelSendOptions(targetOverride = targetOverride))

    /** v2.6.23(C1): 本层能确定的发送目标:显式 override 优先,否则渠道默认目标。 */
    private fun sendTarget(config: ChannelConfig, targetOverride: String?): String =
        targetOverride?.trim()?.takeIf { it.isNotEmpty() } ?: config.targetId.trim()

    /** 目标不可见(WeClaw 信用 reply token)时不在这里拦 — 入站闸已覆盖,空串误判成 allowlist 不命中是错的。 */
    private fun policyAllowsAtSend(config: ChannelConfig, targetOverride: String?): Boolean {
        val target = sendTarget(config, targetOverride)
        return target.isEmpty() || ChannelPolicy.allows(config, target)
    }

    internal suspend fun sendTextWithOptions(channelId: String, text: String, options: ChannelSendOptions): ChannelSendResult {
        val config = _channels.value.firstOrNull { it.id == channelId }
        val sender = config?.let { senders[it.platform] }
        val result = when {
            options.expectedReplyRouteId != null && !config.acceptsReplyRoute(options.expectedReplyRouteId, options.automaticReply) ->
                ChannelSendResult(false, appContext.getString(R.string.channel_reply_route_changed), replyRouteChanged = true)
            config == null -> ChannelSendResult(false, "渠道不存在: $channelId")
            !config.enabled -> ChannelSendResult(false, "渠道已停用: ${config.name.ifBlank { channelId }}")
            text.isBlank() -> ChannelSendResult(false, "发送内容为空")
            sender == null -> ChannelSendResult(false, "平台未支持: ${config.platform}")
            // v2.6.23(C1): 出站策略。只对「这里能确定的目标」判定:
            //  - 工具/手动发送一定有 targetOverride 或 config.targetId → 判;
            //  - WeClaw 回信用的是入站 context token,目标在本层不可见 → 交给入站那道闸
            //    (ChannelAutoReply),不在这里误拦成"目标是空串"。
            !policyAllowsAtSend(config, options.targetOverride) ->
                ChannelSendResult(false, ChannelPolicy.blockReason(config, sendTarget(config, options.targetOverride)))
            else -> sender.sendText(
                config,
                text,
                options.targetOverride,
                options.contextTokenOverride,
                options.sourceEventIdOverride,
                options.sourceEventSequenceOverride,
            ).fold(
                onSuccess = { ChannelSendResult(true, "已发送到 ${config.name.ifBlank { config.platform.name }}") },
                onFailure = { error ->
                    if (error is kotlinx.coroutines.CancellationException) throw error
                    Logger.w(TAG, "渠道发送失败: ${error.message}")
                    ChannelSendResult(
                        false,
                        error.message ?: "发送失败",
                        deliveryUncertain = error.isUncertainChannelDelivery(),
                    )
                },
            )
        }
        return result
    }

    internal suspend fun sendWorkflowFile(
        channelId: String,
        routeId: String,
        file: ChannelOutgoingFile,
        canSend: suspend () -> Boolean,
    ): ChannelSendResult {
        val config = _channels.value.firstOrNull { it.id == channelId }
        suspend fun current(): Boolean {
            val live = _channels.value.firstOrNull { it.id == channelId }
            return live != null && live.platform == config?.platform && live.acceptsReplyRoute(routeId, automatic = true) &&
                ChannelPolicy.allows(live, file.target) && canSend()
        }
        val routeError = appContext.getString(R.string.channel_reply_route_changed)
        if (config == null || !current()) return ChannelSendResult(false, routeError, replyRouteChanged = true)
        val sender = senders[config.platform]
        val result = when (sender) {
            is FeishuChannelSender -> if (isFeishuWorkflowOpenId(file.target)) {
                sender.sendWorkflowFile(config, file, ::current)
            } else {
                Result.failure(IllegalArgumentException("Feishu workflow files require a personal Open ID"))
            }
            is WeClawChannelSender -> WeClawClient.sendWorkflowFile(config, file, ::current)
            else -> Result.failure(IllegalArgumentException("Channel does not support workflow files"))
        }
        return result.fold(
            onSuccess = { ChannelSendResult(true, "") },
            onFailure = { error ->
                if (error is kotlinx.coroutines.CancellationException) throw error
                Logger.w(TAG, "Workflow file send failed: ${error.javaClass.simpleName}")
                val routeChanged = error is ChannelWorkflowFileRouteChanged
                ChannelSendResult(
                    false,
                    if (routeChanged) routeError else appContext.getString(R.string.channel_workflow_file_send_failed),
                    replyRouteChanged = routeChanged,
                    deliveryUncertain = error.isUncertainChannelDelivery(),
                )
            },
        )
    }

    /**
     * 人工接管回发（文本或本地图片）：走同一出站策略与发送管线，成功后同步记入会话台账与防回声账本。
     */
    suspend fun sendManualReply(
        channelId: String,
        targetId: String,
        text: String,
        localImagePath: String = "",
        expectedReplyRouteId: String? = null,
    ): ChannelSendResult {
        val cleanedText = text.trim()
        if (cleanedText.isBlank() && localImagePath.isBlank()) {
            return ChannelSendResult(false, "发送内容为空")
        }
        val config = _channels.value.firstOrNull { it.id == channelId }
            ?: return ChannelSendResult(false, "渠道不存在: $channelId")
        if (expectedReplyRouteId != null && !config.acceptsReplyRoute(expectedReplyRouteId, automatic = false)) {
            return ChannelSendResult(false, appContext.getString(R.string.channel_reply_route_changed), replyRouteChanged = true)
        }
        val target = targetId.trim().ifBlank { config.targetId.trim() }
        if (target.isBlank() && !config.platform.capabilities.requiresRecentInbound) {
            return ChannelSendResult(false, "未指定发送目标")
        }
        if (target.isNotEmpty() && !ChannelPolicy.allows(config, target)) {
            return ChannelSendResult(false, ChannelPolicy.blockReason(config, target))
        }

        if (localImagePath.isNotBlank()) {
            val mediaResult = sendLocalImage(config, target, localImagePath)
            if (!mediaResult.ok) return mediaResult
        }
        if (cleanedText.isNotBlank()) {
            val textResult = sendTextWithOptions(
                channelId,
                cleanedText,
                ChannelSendOptions(targetOverride = target.ifBlank { null }, expectedReplyRouteId = config.replyRouteId),
            )
            if (!textResult.ok) return textResult
            ChannelRelayLedger.recordSent(config.replyScope, cleanedText, System.currentTimeMillis())
        }

        val compactBase64 = if (localImagePath.isNotBlank()) {
            withContext(Dispatchers.IO) {
                runCatching { ChannelMediaUtils.toCompactImageBase64(File(localImagePath).readBytes()) }
                    .getOrNull()
                    .orEmpty()
            }
        } else {
            ""
        }
        if (target.isNotBlank()) {
            ChannelConversationStore.appendTurn(
                channelId = config.replyScope,
                from = target,
                turn = ChannelConversationStore.Turn(
                    role = "assistant",
                    text = cleanedText,
                    mediaKind = if (localImagePath.isNotBlank()) "image" else "",
                    mediaBase64 = compactBase64,
                    mediaPath = localImagePath,
                    source = "manual",
                ),
            )
        }
        return ChannelSendResult(true, "已发送")
    }

    private suspend fun sendLocalImage(config: ChannelConfig, target: String, localImagePath: String): ChannelSendResult {
        val file = File(localImagePath)
        if (!file.exists()) return ChannelSendResult(false, "图片文件不存在")
        val inputModes = config.platform.capabilities.mediaCapabilities.inputModes
        val outbound: OutboundMedia = when {
            MediaInputMode.LOCAL_FILE in inputModes -> OutboundMedia.LocalFile(
                kind = MediaKind.IMAGE,
                path = file.absolutePath,
                fileName = file.name,
                mimeType = "image/jpeg",
            )
            MediaInputMode.BUFFER in inputModes -> OutboundMedia.Bytes(
                kind = MediaKind.IMAGE,
                bytes = withContext(Dispatchers.IO) { file.readBytes() },
                fileName = file.name,
                mimeType = "image/jpeg",
            )
            else -> return ChannelSendResult(false, "${config.platform.name} 暂不支持从本机发送图片")
        }
        return MediaSender.send(config, outbound, targetOverride = target.ifBlank { null }).fold(
            onSuccess = { ChannelSendResult(true, "图片已发送") },
            onFailure = { error -> ChannelSendResult(false, error.message ?: "图片发送失败") },
        )
    }

    /**
     * 结构化凭证校验：返回识别到的机器人展示名与可读摘要，不再泄露开发术语。
     */
    suspend fun validateStructured(config: ChannelConfig): ChannelValidationResult = withContext(Dispatchers.IO) {
        when (config.platform) {
            ChannelPlatform.FEISHU -> runCatching { FeishuChannelSender().fetchToken(config) }.fold(
                onSuccess = {
                    ChannelValidationResult(ok = true, botName = config.name, summary = "凭证有效，可建立飞书连接")
                },
                onFailure = { e ->
                    ChannelValidationResult(ok = false, errorDetail = e.message ?: "飞书凭据校验失败")
                },
            )
            ChannelPlatform.QQ -> QqClient.fetchAccessToken(config.appId.trim(), config.appSecret.trim()).fold(
                onSuccess = {
                    ChannelValidationResult(ok = true, botName = config.name, summary = "凭证有效，可连接 QQ 机器人")
                },
                onFailure = { e ->
                    ChannelValidationResult(ok = false, errorDetail = e.message ?: "QQ 凭据校验失败")
                },
            )
            ChannelPlatform.DINGTALK ->
                DingtalkClient
                    .fetchAccessToken(config.appId.trim(), config.appSecret.trim(), config.dingtalkApiBase)
                    .fold(
                        onSuccess = {
                            ChannelValidationResult(ok = true, botName = config.name, summary = "凭证有效，可接入钉钉应用")
                        },
                        onFailure = { e ->
                            ChannelValidationResult(ok = false, errorDetail = e.message ?: "钉钉凭据校验失败")
                        },
                    )
            ChannelPlatform.TELEGRAM -> TelegramClient.getMe(config.appSecret.trim()).fold(
                onSuccess = { botHandle ->
                    ChannelValidationResult(ok = true, botName = botHandle, summary = "已识别机器人 $botHandle")
                },
                onFailure = { e ->
                    ChannelValidationResult(ok = false, errorDetail = e.message ?: "Bot Token 校验失败")
                },
            )
            ChannelPlatform.WECLAW -> ChannelValidationResult(
                ok = config.appSecret.isNotBlank(),
                botName = config.name,
                summary = if (config.appSecret.isNotBlank()) "微信扫码凭据就绪" else "请先扫码绑定微信",
                errorDetail = if (config.appSecret.isBlank()) "尚未完成微信扫码绑定" else "",
            )
        }
    }

    /** 兼容旧调用方：委托给 [validateStructured]。 */
    suspend fun validate(config: ChannelConfig): Result<String> {
        val structured = validateStructured(config)
        return if (structured.ok) {
            Result.success(structured.summary.ifBlank { structured.botName })
        } else {
            Result.failure(IllegalStateException(structured.errorDetail.ifBlank { "校验失败" }))
        }
    }

    companion object {
        private const val TAG = "ChannelManager"
    }
}

internal data class ChannelSendOptions(
    val targetOverride: String? = null,
    val contextTokenOverride: String? = null,
    val sourceEventIdOverride: String? = null,
    val sourceEventSequenceOverride: Int? = null,
    val expectedReplyRouteId: String? = null,
    val automaticReply: Boolean = false,
)

internal fun ChannelConfig.withReplyRouteFrom(previous: ChannelConfig?): ChannelConfig {
    val routeId = if (previous != null && previous.platform == platform && previous.credentials == credentials) {
        previous.replyRouteId
    } else {
        UUID.randomUUID().toString()
    }
    return copy(replyRouteId = routeId)
}

internal fun ChannelConfig?.acceptsReplyRoute(routeId: String, automatic: Boolean): Boolean =
    this != null && enabled && (!automatic || autoReply) && replyRouteId == routeId

internal class ChannelTokenRequestFailed(cause: Throwable) : IllegalStateException(cause.message, cause)

internal data class ChannelOutgoingFile(
    val target: String,
    val name: String,
    val bytes: ByteArray,
    val dispatchId: String,
    val replyContextToken: String?,
)

internal class ChannelWorkflowFileRouteChanged : IllegalStateException("Workflow file route no longer authorized")

internal class ChannelWorkflowFilePreparationFailed(cause: Throwable) : IllegalStateException("Workflow file upload failed", cause)

internal inline fun <T> workflowFilePreparation(action: () -> T): T = try {
    action()
} catch (error: Exception) {
    if (error is kotlinx.coroutines.CancellationException || error is ChannelWorkflowFileRouteChanged) throw error
    throw ChannelWorkflowFilePreparationFailed(error)
}

internal class ChannelDeliveryUnconfirmed(cause: Throwable? = null) :
    IllegalStateException("Channel did not return a readable delivery receipt", cause)

internal fun channelDeliveryObject(body: String): kotlinx.serialization.json.JsonObject =
    runCatching { io.zer0.common.AppJson.parseToJsonElement(body) as? kotlinx.serialization.json.JsonObject }
        .getOrElse { throw ChannelDeliveryUnconfirmed(it) } ?: throw ChannelDeliveryUnconfirmed()

internal fun Throwable.isUncertainChannelDelivery(): Boolean {
    val chain = generateSequence(this) { it.cause }.take(8).toList()
    if (chain.any { it is ChannelTokenRequestFailed || it is ChannelWorkflowFilePreparationFailed }) return false
    if (chain.any { it is java.net.ConnectException || it is java.net.UnknownHostException ||
            it is javax.net.ssl.SSLHandshakeException
        }
    ) return false
    return chain.any {
        val status = it.message?.takeIf { message -> message.startsWith("HTTP ") }?.drop(5)?.take(3)?.toIntOrNull()
        it is java.io.IOException || it is ChannelDeliveryUnconfirmed || status == 408 || (status != null && status in 500..599)
    }
}
