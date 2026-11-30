package io.zer0.muse.web

import android.app.Application
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import io.mockk.every
import io.mockk.mockk
import io.zer0.common.AppJson
import io.zer0.muse.channel.ChannelManager
import io.zer0.muse.data.SettingsRepository
import io.zer0.muse.intent.ShareIntentHandler
import io.zer0.muse.notification.MuseNotificationTarget
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.net.HttpURLConnection
import java.net.ServerSocket
import java.net.URL

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class ConnectionServiceRoutesTest {
    @Test
    fun notificationOpensConnectionSettings() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val intent = Intent(Intent.ACTION_VIEW, MuseNotificationTarget.ConnectionService.deepLink)
        assertEquals(ShareIntentHandler.ShareResult.OpenConnectionService, ShareIntentHandler(context).handle(intent))
    }

    @Test
    fun browserRoutesAreAbsentWhileChannelAndA2aRoutesRemain() = runBlocking {
        val port = ServerSocket(0).use { it.localPort }
        val settings = mockk<SettingsRepository>(relaxed = true)
        every { settings.webServerConfigFlow } returns flowOf(
            WebServerConfig(enabled = true, port = port, password = "test-password", pin = "123456", jwtSecret = "test-signing-secret"),
        )
        val channels = mockk<ChannelManager>(relaxed = true)
        every { channels.channels } returns MutableStateFlow(emptyList())
        val server = WebServer(
            settings, mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true),
            ApplicationProvider.getApplicationContext<Application>(), mockk(relaxed = true), mockk(relaxed = true), channels,
        )
        try {
            assertTrue(server.start())
            assertEquals(404, request(port, "/").first)
            assertEquals(404, request(port, "/api/sessions").first)
            assertEquals(404, request(port, "/api/settings").first)
            assertEquals(404, request(port, "/assets/app.js").first)
            assertEquals(404, request(port, "/sw.js").first)
            assertEquals(404, request(port, "/ws").first)
            assertEquals(200, request(port, "/.well-known/agent-card.json").first)
            assertEquals(401, request(port, "/a2a", "POST", "{}").first)
            val login = request(port, "/api/auth/pin-login", "POST", """{"pin":"123456"}""")
            assertEquals(200, login.first)
            val token = AppJson.parseToJsonElement(login.second).jsonObject.getValue("token").jsonPrimitive.content
            assertEquals(200, request(port, "/a2a", "POST", "{}", token).first)
            assertTrue(request(port, "/webhook/feishu", "POST", "{}").first != 404)
        } finally {
            server.stop()
        }
    }

    private fun request(port: Int, path: String, method: String = "GET", body: String? = null, token: String? = null): Pair<Int, String> {
        val connection = URL("http://127.0.0.1:$port$path").openConnection() as? HttpURLConnection
            ?: error("expected an HTTP connection")
        return try {
            connection.requestMethod = method
            connection.connectTimeout = 5_000
            connection.readTimeout = 5_000
            token?.let { connection.setRequestProperty("Authorization", "Bearer $it") }
            if (body != null) {
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "application/json")
                connection.outputStream.use { it.write(body.toByteArray()) }
            }
            val code = connection.responseCode
            code to (if (code < 400) connection.inputStream else connection.errorStream)?.bufferedReader()?.use { it.readText() }.orEmpty()
        } finally {
            connection.disconnect()
        }
    }
}
