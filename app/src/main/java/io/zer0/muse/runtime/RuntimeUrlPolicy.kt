package io.zer0.muse.runtime

import java.net.URI
import java.net.InetAddress

/**
 * 运行环境网络地址边界。
 *
 * 清单校验和实际连接必须使用同一条规则，重定向后的目标同样要过这一关：
 * 只要求 HTTPS 而忽略连接目标，会让校验结果与真实连接不一致。
 */
internal object RuntimeUrlPolicy {

    /** 仅做离线形状判断，不解析 DNS。 */
    fun isPublicShape(raw: String): Boolean = runCatching {
        GuardedHttpConnector.checkShape(raw)
        true
    }.getOrDefault(false)

    fun isAllowed(raw: String): Boolean = runCatching {
        val uri = URI(raw)
        if (!uri.scheme.equals("https", ignoreCase = true)) return false
        val host = uri.host?.takeIf { it.isNotBlank() } ?: return false
        if (isLocalHostName(host)) return false
        val address = InetAddress.getByName(host)
        when {
            address.isAnyLocalAddress || address.isLoopbackAddress || address.isLinkLocalAddress -> false
            address.isSiteLocalAddress -> false
            address.isMulticastAddress -> false
            else -> true
        }
    }.getOrDefault(false)

    private fun isLocalHostName(host: String): Boolean {
        val value = host.lowercase().removePrefix("[").removeSuffix("]")
        return value == "localhost" || value == "::1" || value == "0.0.0.0" || value.endsWith(".local")
    }
}
