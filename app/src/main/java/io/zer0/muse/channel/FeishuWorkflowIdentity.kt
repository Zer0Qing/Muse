package io.zer0.muse.channel

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

private val feishuOpenId = Regex("ou_[A-Za-z0-9_-]{1,160}")
private val feishuChatId = Regex("oc_[A-Za-z0-9_-]{1,160}")

internal fun isFeishuWorkflowOpenId(id: String): Boolean = feishuOpenId.matches(id)

internal fun isFeishuWorkflowGroupId(id: String): Boolean = feishuChatId.matches(id)

internal fun verifiedFeishuWorkflowSender(sender: JsonObject?, chatType: String): String {
    if (chatType != "p2p" && chatType != "group") return ""
    val senderType = (sender?.get("sender_type") as? JsonPrimitive)?.contentOrNull
    if (senderType != "user") return ""
    val identifiers = sender?.get("sender_id") as? JsonObject
    val openId = (identifiers?.get("open_id") as? JsonPrimitive)?.contentOrNull.orEmpty()
    return openId.takeIf(::isFeishuWorkflowOpenId).orEmpty()
}
