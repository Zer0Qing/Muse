package io.zer0.muse.runtime

import okhttp3.Dns
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URI
import java.net.URL

/**
 * 运行环境网络访问的统一防御点。
 *
 * 形状校验（协议、是否本地名字）可离线完成；解析后的地址校验只在连接时做。
 * 重定向由本类逐跳处理，每一跳在发请求前都经过同样的校验。
 */
internal object GuardedHttpConnector {

    class RejectedUrlException(url: String) : IllegalArgumentException("拒绝连接目标: $url")

    /** 与实际网络客户端一致的地址解析入口；生产复用 OkHttp 的系统 DNS。 */
    fun interface AddressResolver {
        fun resolve(host: String): List<InetAddress>
    }

    internal var addressResolver: AddressResolver = AddressResolver { Dns.SYSTEM.lookup(it) }

    fun checkShape(raw: String) {
        val uri = runCatching { URI(raw) }.getOrNull() ?: throw RejectedUrlException(raw)
        if (!uri.scheme.equals("https", ignoreCase = true)) throw RejectedUrlException(raw)
        val host = uri.host?.takeIf { it.isNotBlank() } ?: throw RejectedUrlException(raw)
        val normalized = host.lowercase().removePrefix("[").removeSuffix("]")
        if (normalized == "localhost" || normalized == "::1" || normalized == "0.0.0.0" || normalized.endsWith(".local")) {
            throw RejectedUrlException(raw)
        }
    }

    fun checkResolved(url: String, connection: HttpURLConnection) = checkResolvedHost(url, connection.url.host)

    internal fun checkResolvedHost(url: String, host: String) {
        checkShape(url)
        if (isPrivateAddress(host)) throw RejectedUrlException(url)
    }

    /** 手动跟随重定向：每一跳先校验 Location，再打开连接。 */
    fun openGuarded(
        initialUrl: String,
        maxRedirects: Int = 5,
        configure: (HttpURLConnection) -> Unit = {},
    ): HttpURLConnection {
        var current = initialUrl
        repeat(maxRedirects + 1) { attempt ->
            checkShape(current)
            val connection = URL(current).openConnection() as? HttpURLConnection
                ?: throw RejectedUrlException(current)
            configure(connection)
            // 连接前按域名解析结果把关；解析失败交由调用方按 IOException 处理。
            val host = URI(current).host
            if (isPrivateAddress(host)) throw RejectedUrlException(current)
            if (attempt == maxRedirects) return connection
            connection.instanceFollowRedirects = false
            val status = connection.responseCode
            if (status in 300..399) {
                val location = connection.getHeaderField("Location")
                connection.disconnect()
                if (location.isNullOrBlank()) return connection
                current = URI(current).resolve(location).toString()
                return@repeat
            }
            return connection
        }
        throw RejectedUrlException(initialUrl)
    }

    private fun isPrivateAddress(host: String): Boolean = runCatching {
        val addresses = addressResolver.resolve(host)
        if (addresses.isEmpty()) return true
        addresses.any { address ->
            address.isAnyLocalAddress || address.isLoopbackAddress || address.isLinkLocalAddress ||
                address.isSiteLocalAddress || address.isMulticastAddress
        }
    }.getOrDefault(true)
}
