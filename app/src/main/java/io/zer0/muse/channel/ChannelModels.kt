package io.zer0.muse.channel

import kotlinx.serialization.Serializable

/**
 * v1.0.92: 渠道平台 — 外部 IM 接入的消息渠道类型。
 *
 * v1 支持发送侧(把 Muse 的消息推到平台);接收侧与深度对接分步推进:
 *  - FEISHU  飞书(开放平台自建应用,tenant_access_token + im/v1 发送)
 *  - QQ      QQ 开放平台机器人(AppID/AppSecret 换 access_token + v2 发送)
 *  - WECLAW  微信 ClawBot(iLink 协议,2026-03 官方开放;扫码绑定 + 长轮询收发)
 *  - TELEGRAM Telegram 机器人(@BotFather 创建,Bot Token + 长轮询收发)
 *  - DINGTALK 钉钉机器人(开放平台应用,Stream 长连接接收 + sessionWebhook/OpenAPI 发送)
 */
@Serializable
enum class ChannelPlatform { FEISHU, QQ, WECLAW, TELEGRAM, DINGTALK }

/**
 * v1.0.92: 单条渠道配置。
 *
 * 凭据字段(APP Secret)在持久化前经 SecureKeyStore 加密,内存中为明文。
 */
@Serializable
data class ChannelConfig(
    val id: String,
    val platform: ChannelPlatform,
    val name: String = "",
    val enabled: Boolean = true,
    /** 平台应用凭据(飞书 App ID / QQ 机器人 AppID)。 */
    val appId: String = "",
    /** 平台应用密钥(飞书 App Secret / QQ AppSecret),存储时加密。 */
    val appSecret: String = "",
    /** 外部平台回调开关,默认关闭;不影响现有长连接接收。 */
    val webhookEnabled: Boolean = false,
    /** Webhook 专用共享密钥(Feishu body token / QQ 回调 URL token),独立于 App Secret 并加密落盘。 */
    val webhookVerificationToken: String = "",
    /** 发送目标:飞书 chat_id / open_id;QQ group_openid / user_openid。 */
    val targetId: String = "",
    /** QQ 目标类型:"group" 群聊(默认) 或 "c2c" 单聊;飞书按 targetId 类型自动判定。 */
    val targetType: String = "group",
    /**
     * v2.0.1: 钉钉 Robot Code — 发送回复用;企业内部机器人通常与 Client ID(AppKey) 相同,留空回退 [appId]。
     */
    val robotCode: String = "",
    /**
     * v2.0.1: 钉钉企业标识 Corp ID(企业信息中获取;部分企业级接口需要,先随配置存储)。
     */
    val corpId: String = "",
    /**
     * v2.0.1: 钉钉 API Base URL — 留空用官方默认(https://api.dingtalk.com/v1.0),可指向兼容网关。
     */
    val apiBaseUrl: String = "",
    /**
     * v2.0.1: 飞书区域 — "cn" 中国版(open.feishu.cn) / "intl" 国际版 Lark(open.larksuite.com)。
     */
    val region: String = "cn",
    /**
     * v2.0: 自动回复 — 收到该平台入站消息时自动跑一轮并回发到消息来源。
     * 默认关闭,避免未预期时消耗模型额度。
     */
    val autoReply: Boolean = false,
    /**
     * v2.0.1: 自动回复绑定的助手 id — 空串表示默认助手;继承其人设/模型/参数。
     */
    val assistantId: String = "",
    /**
     * v2.6.23(C1): 对话目标策略 — "open"(默认,全部可对话)/
     * "allowlist"(只有 [policyTargets] 内的群/用户可对话)/"denylist"(名单内禁言)。
     *
     * 入站自动回复与出站发送在同一处判定(见 [ChannelPolicy]);
     * 名单外是"策略拦截"而不是"发送失败"——把策略当故障会让人去改凭据,方向就错了。
     */
    val policyMode: String = "open",
    /** v2.6.23(C1): 策略名单:群 chat_id / 用户 openid;录入以逗号或换行分隔。 */
    val policyTargets: List<String> = emptyList(),
    /** 群聊触发模式:all(全部)/mention(仅@机器人)/keyword(关键词)。 */
    val groupTriggerMode: String = GROUP_TRIGGER_ALL,
    /** keyword 模式下的触发词列表。 */
    val triggerKeywords: List<String> = emptyList(),
    /** 校验后识别到的机器人展示名（例如 @my_bot），用于 mention 识别与界面展示。 */
    val botDisplayName: String = "",
    val createdAt: Long = System.currentTimeMillis(),
    val replyRouteId: String = "",
) {
    /** v2.0.1: 钉钉 API Base — 留空回退官方默认;去除尾斜杠避免拼接问题。 */
    val dingtalkApiBase: String
        get() = apiBaseUrl.trim().trimEnd('/').ifBlank { DINGTALK_DEFAULT_API_BASE }

    /**
     * 凭证的类型化视图。
     *
     * 上面的平铺字段（appId / appSecret / robotCode / corpId / apiBaseUrl / region）
     * 是落盘格式，保持不变；这里按平台把它们装成密封类，供新代码分支使用。
     *
     * 好处是「哪个平台需要哪些凭证」写在类型上，新增平台由编译器提醒补全分支，
     * 而不是靠字符串字段约定。
     */
    val credentials: ChannelCredentials
        get() = ChannelCredentialsSerializer.fromFlat(

            flat = ChannelCredentialsSerializer.Flat(

                appId = appId,

                appSecret = appSecret,

                robotCode = robotCode,

                corpId = corpId,

                apiBaseUrl = apiBaseUrl,

                region = region,

                dingtalkApiBase = apiBaseUrl,

            ),

            platform = platform.name,

        )

    /**
     * 用新的凭证覆盖平铺字段。
     *
     * 写入路径统一走这里，避免调用方既改 credentials 又忘了同步平铺字段。
     */
    fun withCredentials(value: ChannelCredentials): ChannelConfig {
        val flat = ChannelCredentialsSerializer.toFlat(value)
        return copy(
            appId = flat.appId,
            appSecret = flat.appSecret,
            robotCode = flat.robotCode,
            corpId = flat.corpId,
            apiBaseUrl = flat.apiBaseUrl,
            region = flat.region,
        )
    }

    companion object {
        const val GROUP_TRIGGER_ALL = "all"
        const val GROUP_TRIGGER_MENTION = "mention"
        const val GROUP_TRIGGER_KEYWORD = "keyword"
    }
}

/** v2.0.1: 钉钉 API 默认 Base URL。 */
internal const val DINGTALK_DEFAULT_API_BASE = "https://api.dingtalk.com/v1.0"

internal fun channelReplyScope(channelId: String, routeId: String): String =
    if (routeId.isEmpty()) channelId else "$channelId:$routeId"

internal val ChannelConfig.replyScope: String
    get() = channelReplyScope(id, replyRouteId)

/** v1.0.92: 渠道发送结果。 */
data class ChannelSendResult(
    val ok: Boolean,
    val detail: String,
    val replyRouteChanged: Boolean = false,
    val deliveryUncertain: Boolean = false,
)

/** 结构化凭据校验结果，供配置页与三步向导展示真实机器人信息。 */
data class ChannelValidationResult(
    val ok: Boolean,
    val botName: String = "",
    val summary: String = "",
    val errorDetail: String = "",
)
