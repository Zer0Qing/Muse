package io.zer0.muse.mcp

import io.zer0.muse.data.SecureKeyCipher
import io.zer0.muse.data.SecureKeyStore
import io.zer0.muse.data.SettingsSnapshotPolicy
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R-TEST-20: MCP 配置 DTO 纯逻辑测试。
 */
class McpConfigTest {

    @Test
    fun `token expires at deadline with thirty second margin`() {
        val token = McpTokenInfo(accessToken = "a", expiresAt = 1_000_000L)
        assertFalse(token.isExpired(now = 969_000L))
        assertTrue(token.isExpired(now = 970_000L))
        assertTrue(token.isExpired(now = 1_000_000L))
    }

    @Test
    fun `token with zero expiry never expires`() {
        val token = McpTokenInfo(accessToken = "a", expiresAt = 0L)
        assertFalse(token.isExpired(now = System.currentTimeMillis() + 1_000_000L))
    }

    @Test
    fun `token is valid only when access token present and not expired`() {
        assertFalse(McpTokenInfo(accessToken = "", expiresAt = 0L).isValid(now = 0L))
        assertTrue(McpTokenInfo(accessToken = "a", expiresAt = 1_000_000L).isValid(now = 969_000L))
        assertFalse(McpTokenInfo(accessToken = "a", expiresAt = 1_000_000L).isValid(now = 970_000L))
    }

    @Test
    fun `token can refresh only with refresh token`() {
        assertTrue(McpTokenInfo(refreshToken = "r").canRefresh())
        assertFalse(McpTokenInfo(refreshToken = "").canRefresh())
    }

    @Test
    fun `resolved headers adds bearer auth when token present`() {
        val config = McpServerConfig(id = "m1", name = "M1", authToken = "secret")
        val headers = config.resolvedHeaders()
        assertEquals("Bearer secret", headers["Authorization"])
    }

    @Test
    fun `resolved headers keeps explicit authorization header`() {
        val config = McpServerConfig(
            id = "m1",
            name = "M1",
            authToken = "fallback",
            headers = mapOf("Authorization" to "Custom abc"),
        )
        assertEquals("Custom abc", config.resolvedHeaders()["Authorization"])
    }

    @Test
    fun `lowercase authorization takes precedence over the fallback token`() {
        val headers = mapOf("authorization" to "Custom abc")
        val config = McpServerConfig(id = "m1", name = "M1", authToken = "fallback", headers = headers)
        assertEquals(headers, config.resolvedHeaders())
    }

    @Test
    fun `request header values encrypt regardless of their name and old values remain readable`() = runBlocking {
        val previous = SecureKeyStore.delegate
        try {
            SecureKeyStore.delegate = object : SecureKeyCipher {
                override suspend fun encrypt(plain: String) = if (plain.isBlank()) "" else "fixture:${plain.reversed()}"
                override suspend fun decrypt(stored: String) =
                    if (stored.startsWith("fixture:")) stored.removePrefix("fixture:").reversed() else stored
            }
            val values = mapOf("X-Key" to "typed-credential", "X-Region" to "east")
            val config = McpServerConfig(id = "m1", name = "M1", headers = values)
            val encrypted = config.encrypted()
            assertTrue(encrypted.headers.values.all { it.startsWith("fixture:") })
            assertEquals(values, encrypted.decrypted().headers)
            assertEquals(values, config.decrypted().headers)
            assertTrue(SettingsSnapshotPolicy.portableMcpConfig(config).headers.isEmpty())
        } finally {
            SecureKeyStore.delegate = previous
        }
    }

    @Test
    fun `resolved headers omits auth when token blank`() {
        val config = McpServerConfig(id = "m1", name = "M1")
        assertFalse(config.resolvedHeaders().containsKey("Authorization"))
    }

    @Test
    fun `server config serialization round trips`() {
        val config = McpServerConfig(
            id = "m1",
            name = "M1",
            transportType = McpTransportType.SSE,
            url = "https://example.com/sse",
            headers = mapOf("X-Test" to "1"),
            authToken = "token",
            enabled = false,
            maxReconnectAttempts = 9,
            requestTimeoutMs = 7_000L,
            oauthConfig = McpOAuthConfig(enabled = true, clientId = "cid", scopes = "tools:read"),
        )
        val json = io.zer0.common.AppJson.encodeToString(McpServerConfig.serializer(), config)
        val decoded = io.zer0.common.AppJson.decodeFromString(McpServerConfig.serializer(), json)
        assertEquals(config, decoded)
    }

    @Test
    fun `feishu auth requires both app id and app secret`() {
        assertFalse(McpFeishuAuthConfig(enabled = true, appId = "id").isConfigured())
        assertFalse(McpFeishuAuthConfig(enabled = true, appSecret = "secret").isConfigured())
        assertTrue(
            McpFeishuAuthConfig(
                enabled = true,
                appId = "id",
                appSecret = "secret",
            ).isConfigured(),
        )
    }

    @Test
    fun `feishu tenant token response uses expire seconds`() {
        val token = McpFeishuTenantTokenClient().parseTokenResponse(
            body = """{"tenant_access_token":"t-test","expire":7200}""",
            now = 1_000L,
        )

        assertEquals("t-test", token?.accessToken)
        assertEquals(7_201_000L, token?.expiresAt)
    }

    @Test
    fun `feishu tenant token response without token is rejected`() {
        assertEquals(
            null,
            McpFeishuTenantTokenClient().parseTokenResponse(
                body = """{"code":999,"msg":"invalid app"}""",
                now = 1_000L,
            ),
        )
    }

    @Test
    fun `tool call result preserves structured content`() {
        val result = io.zer0.common.AppJson.decodeFromString(
            McpToolCallResult.serializer(),
            """{"content":[],"structuredContent":{"issue":{"number":7}},"isError":false}""",
        )

        assertEquals("{\"issue\":{\"number\":7}}", result.structuredContent.toString())
    }

    // ── G2: MCP server URL SSRF 防护(McpServerConfig.isSsrfBlocked)──────────

    @Test
    fun `ssrf blocks RFC1918 and link-local private addresses`() {
        // 192.168.x / 10.x / 169.254.x(云 metadata)均为 RFC1918/link-local,拒绝
        assertTrue(McpServerConfig(id = "s1", name = "t", url = "http://192.168.1.10:8080/mcp").isSsrfBlocked())
        assertTrue(McpServerConfig(id = "s1", name = "t", url = "http://10.0.0.5").isSsrfBlocked())
        assertTrue(McpServerConfig(id = "s1", name = "t", url = "http://169.254.169.254/latest/meta-data/").isSsrfBlocked())
        assertTrue(McpServerConfig(id = "s1", name = "t", url = "http://172.16.0.1").isSsrfBlocked())
    }

    @Test
    fun `ssrf blocks non-http-https schemes`() {
        // 非 http/https scheme 一律 fail-closed 拒绝
        assertTrue(McpServerConfig(id = "s1", name = "t", url = "ftp://example.com/mcp").isSsrfBlocked())
        assertTrue(McpServerConfig(id = "s1", name = "t", url = "file:///etc/passwd").isSsrfBlocked())
        assertTrue(McpServerConfig(id = "s1", name = "t", url = "ws://example.com").isSsrfBlocked())
    }

    @Test
    fun `ssrf blocks empty and unparseable urls`() {
        // 无法解析/空白 URL → 保守拒绝
        assertTrue(McpServerConfig(id = "s1", name = "t", url = "").isSsrfBlocked())
        assertTrue(McpServerConfig(id = "s1", name = "t", url = "not-a-url").isSsrfBlocked())
    }

    @Test
    fun `ssrf allows public literal address`() {
        // 使用稳定的公网 IP,避免测试 DNS 环境把示例域名解析失败后按 fail-closed 拒绝。
        assertFalse(McpServerConfig(id = "s1", name = "t", url = "https://8.8.8.8/sse").isSsrfBlocked())
    }
}
