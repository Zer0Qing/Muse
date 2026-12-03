package io.zer0.muse.web

import com.auth0.jwt.JWT
import com.auth0.jwt.algorithms.Algorithm
import io.ktor.server.application.install
import io.ktor.server.auth.Authentication
import io.ktor.server.auth.authenticate
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.util.Date

/**
 * 生产侧的 JWT 闸门：[installHostAuthProvider] 装出来的 provider，走真 HTTP。
 *
 * 这里不再有任何替身 —— 之前 JVM 测试绕开 ktor 的 `jwt()` provider，是因为它在取凭证时
 * 要载被排除的 `com.auth0.jwk.JwkException`；现在生产侧也不用那个模块了，
 * 测试装的就是 WebServer 里同一段代码。
 *
 * 重点断言「401 而不是 500」：缺凭证、签名不符、过期，都必须是干净的 401，
 * 调用方据此区分身份错误与服务故障。
 */
class HostAuthProviderTest {

    private val jwtSecret = "muse-auth-test-secret"
    private val algorithm: Algorithm = Algorithm.HMAC256(jwtSecret)

    @Test
    fun `a verified credential has a stable owner that differs from another login`() {
        fun login(id: String): String = JWT.create()
            .withSubject(HOST_AUTH_SUBJECT)
            .withJWTId(id)
            .withExpiresAt(Date(System.currentTimeMillis() + 60_000L))
            .sign(algorithm)
        val tokenA = login("login-a")
        val tokenB = login("login-b")
        val verifier = JWT.require(algorithm).build()
        val ownerA = requireNotNull(verifyHostToken(tokenA, verifier)).name
        assertEquals(ownerA, verifyHostToken(tokenA, verifier)?.name)
        assertNotEquals(ownerA, requireNotNull(verifyHostToken(tokenB, verifier)).name)
        assertNotEquals(tokenA, ownerA)
        assertNull(verifyHostToken(tokenA, JWT.require(Algorithm.HMAC256("new-key")).build()))
    }

    private fun token(
        secret: String = jwtSecret,
        expiresAt: Long = System.currentTimeMillis() + 60_000L,
        subject: String = HOST_AUTH_SUBJECT,
    ): String = JWT.create()
        .withSubject(subject)
        .withIssuedAt(Date())
        .withExpiresAt(Date(expiresAt))
        .sign(Algorithm.HMAC256(secret))

    /** 使用同一鉴权配置验证受保护路由。 */
    private fun withServer(block: (port: Int) -> Unit) {
        val port = ServerSocket(0).use { it.localPort }
        val server = embeddedServer(CIO, host = "127.0.0.1", port = port) {
            install(Authentication) {
                installHostAuthProvider(providerName = AUTH_NAME, realm = "muse-auth-test", algorithm = algorithm)
            }
            routing {
                authenticate(AUTH_NAME) {
                    get("/a2a") { call.respondText("[]") }
                }
            }
        }
        server.start(wait = false)
        try {
            waitUntilReady(port)
            block(port)
        } finally {
            server.stop(gracePeriodMillis = 100, timeoutMillis = 1_000)
        }
    }

    @Test
    fun `protected rest route without credentials is a clean 401`() {
        withServer { port ->
            val response = get(port, "/a2a")

            assertEquals("缺凭证必须 401，不能是 500: ${response.text()}", HttpURLConnection.HTTP_UNAUTHORIZED, response.status)
        }
    }

    @Test
    fun `valid token in the authorization header is let through`() {
        withServer { port ->
            val response = get(port, "/a2a", authorization = "Bearer ${token()}")

            assertEquals("合法 token 应放行: ${response.text()}", HttpURLConnection.HTTP_OK, response.status)
            assertEquals("[]", response.text())
        }
    }

    @Test
    fun `valid token in the cookie is let through`() {
        withServer { port ->
            val response = get(port, "/a2a", cookie = "${HOST_AUTH_COOKIE}=${token()}")

            assertEquals("Cookie 里的合法 token 同样应放行: ${response.text()}", HttpURLConnection.HTTP_OK, response.status)
        }
    }

    @Test
    fun `expired token is a 401`() {
        withServer { port ->
            val expired = token(expiresAt = System.currentTimeMillis() - 60_000L)

            assertEquals(HttpURLConnection.HTTP_UNAUTHORIZED, get(port, "/a2a", "Bearer $expired").status)
            assertEquals(
                "过期 token 放在 Cookie 里也该 401",
                HttpURLConnection.HTTP_UNAUTHORIZED,
                get(port, "/a2a", cookie = "${HOST_AUTH_COOKIE}=$expired").status,
            )
        }
    }

    @Test
    fun `token signed with another secret is a 401`() {
        withServer { port ->
            val forged = token(secret = "not-the-server-secret")

            assertEquals(HttpURLConnection.HTTP_UNAUTHORIZED, get(port, "/a2a", "Bearer $forged").status)
        }
    }

    @Test
    fun `token with a foreign subject is a 401`() {
        withServer { port ->
            val foreign = token(subject = "somebody-else")

            assertEquals(HttpURLConnection.HTTP_UNAUTHORIZED, get(port, "/a2a", "Bearer $foreign").status)
        }
    }

    private class Response(val status: Int, val body: ByteArray) {
        fun text(): String = String(body, Charsets.UTF_8)
    }

    private fun get(port: Int, path: String, authorization: String? = null, cookie: String? = null): Response {
        val connection = URL("http://127.0.0.1:$port$path").openConnection() as? HttpURLConnection
            ?: error("expected an HTTP connection")
        connection.connectTimeout = 5_000
        connection.readTimeout = 5_000
        connection.requestMethod = "GET"
        authorization?.let { connection.setRequestProperty("Authorization", it) }
        cookie?.let { connection.setRequestProperty("Cookie", it) }
        val status = connection.responseCode
        val body = (if (status in 200..299) connection.inputStream else connection.errorStream)?.use { it.readBytes() }
            ?: ByteArray(0)
        connection.disconnect()
        return Response(status, body)
    }

    private fun waitUntilReady(port: Int) {
        repeat(100) {
            val ready = runCatching { Socket().use { it.connect(InetSocketAddress("127.0.0.1", port), 100) } }.isSuccess
            if (ready) return
            Thread.sleep(10)
        }
        error("鉴权测试服务未启动")
    }

    private companion object {
        const val AUTH_NAME = "auth-jwt"

    }
}
