package io.zer0.muse.mcp

import android.net.Uri
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.zer0.muse.data.SettingsRepository
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class McpOAuthRevocationTest {
    @Test
    fun lateExchangeCannotRestoreRevokedCredentials() = verifyLateResponse(false)

    @Test
    fun lateRefreshCannotRestoreRevokedCredentials() = verifyLateResponse(true)

    @Test
    fun lateFailedExchangeCannotOverwriteRevokedStatus() = verifyLateResponse(false, false)

    private fun verifyLateResponse(refresh: Boolean, succeeds: Boolean = true) = runBlocking { kotlinx.coroutines.withTimeout(10_000) {
        val settings = mockk<SettingsRepository>(relaxed = true)
        val config = McpServerConfig(
            id = "revocation", name = "Fixture", url = "http://127.0.0.1/mcp",
            oauthConfig = McpOAuthConfig(enabled = true, clientId = "fixture", authorizationEndpoint = "http://127.0.0.1/authorize"),
        )
        val arrived = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val old = McpTokenInfo(accessToken = "expired", refreshToken = "refresh", expiresAt = 1L)
        coEvery { settings.getMcpToken(config.id) } returns if (refresh) old else null
        mockkObject(McpOAuthFlow)
        val client = McpClient(config, settings = settings)
        try {
            coEvery { McpOAuthFlow.exchangeCodeForToken(any(), any(), any()) } coAnswers {
                arrived.complete(Unit)
                release.await()
                if (succeeds) McpTokenInfo(accessToken = "late") else null
            }
            coEvery { McpOAuthFlow.refreshAccessToken(any(), any()) } coAnswers {
                arrived.complete(Unit)
                release.await()
                if (succeeds) McpTokenInfo(accessToken = "late") else null
            }
            val state = Uri.parse(client.startOAuthFlow()).getQueryParameter("state")
            val request = async {
                if (refresh) client.ensureValidToken(true)
                else client.completeOAuthFlow("io.zer0.muse://oauth/callback?code=fixture&state=$state")
            }
            arrived.await()
            client.revokeOAuth()
            coEvery { settings.getMcpToken(config.id) } returns null
            release.complete(Unit)
            assertFalse(request.await())
            coVerify(exactly = 0) { settings.saveMcpToken(any(), any()) }
            assertEquals(McpConnectionState.NEEDS_AUTH, client.state.value)
            assertEquals(McpOAuthStatus.REQUIRED, client.oauthStatus.value)
            assertFalse(client.ensureValidToken())
        } finally {
            release.complete(Unit)
            client.close()
            unmockkObject(McpOAuthFlow)
        }
    } }
}
