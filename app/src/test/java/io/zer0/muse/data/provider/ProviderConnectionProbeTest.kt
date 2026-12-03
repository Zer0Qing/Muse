package io.zer0.muse.data.provider

import io.zer0.ai.core.ChatRequest
import io.zer0.ai.core.ChatStreamEvent
import io.zer0.ai.core.HealthCheckResult
import io.zer0.ai.core.Model
import io.zer0.ai.core.OAuthConfig
import io.zer0.ai.core.Provider
import io.zer0.ai.core.ProviderConfig
import io.zer0.ai.core.ProviderError
import io.zer0.ai.core.ProviderSpecificConfig
import io.zer0.ai.openai.OpenAiEndpointCandidates.ProtocolKind
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ProviderConnectionProbeTest {
    @Test
    fun listingModelsWithoutAConfiguredTextModelDoesNotVerifyChat() = runTest {
        val fixture = ProbeFixture(list = listOf(textModel))
        val imageOnly = config.copy(models = listOf(textModel.copy(outputModalities = setOf("image"))))

        assertEquals(ProviderProbeResult.Listed(1), fixture.probe.check(imageOnly))
        assertEquals(listOf(imageOnly), fixture.listRequests)
        assertEquals(emptyList<Pair<ProviderConfig, Model>>(), fixture.replyRequests)
    }

    @Test
    fun savedTextModelCanRespondWithoutAListEndpointOrApiKey() = runTest {
        val fixture = ProbeFixture { _, _ -> HealthCheckResult(success = true, message = "OK") }
        val keyless = config.copy(allowMissingApiKey = true)

        assertEquals(ProviderProbeResult.Replied(textModel.id), fixture.probe.check(keyless))
        assertEquals(listOf(keyless to textModel), fixture.replyRequests)
        assertEquals(emptyList<ProviderConfig>(), fixture.listRequests)
    }

    @Test
    fun anEndpointFallbackPreservesHeadersAndModelsInTheSuggestedDraft() = runTest {
        val specific = ProviderSpecificConfig.OpenAI(customHeaders = mapOf("X-Route" to "test-route"))
        val before = config.copy(specific = specific)
        val fixture = ProbeFixture { candidate, _ ->
            if (candidate.baseUrl.endsWith("/v1")) HealthCheckResult(true, "OK") else failure(404, "endpoint missing")
        }

        val after = before.copy(baseUrl = "${before.baseUrl}/v1")
        assertEquals(ProviderProbeResult.Alternative(after, ProtocolKind.OPENAI_CHAT), fixture.probe.check(before))
        assertEquals(listOf(before, after), fixture.replyRequests.map { it.first })
        assertEquals(specific, before.specific)
    }

    @Test
    fun authQuotaAndMissingModelNeverTriggerAnAlternativeRequest() = runTest {
        val failures = listOf(
            Triple(401, "invalid api key", ProviderProbeFailure.AUTH),
            Triple(403, "forbidden", ProviderProbeFailure.PERMISSION),
            Triple(402, "insufficient quota", ProviderProbeFailure.QUOTA),
            Triple(429, "rate limited", ProviderProbeFailure.RATE_LIMIT),
            Triple(404, "model not found", ProviderProbeFailure.MODEL),
        )
        for ((code, detail, expected) in failures) {
            val fixture = ProbeFixture { _, _ -> failure(code, detail) }
            assertEquals(ProviderProbeResult.Failed(expected), fixture.probe.check(config))
            assertEquals(listOf(config to textModel), fixture.replyRequests)
        }
    }

    @Test
    fun oauthConfigurationUsesItsExistingEndpointWithoutTryingOtherProtocols() = runTest {
        val login = config.copy(
            oauthConfig = OAuthConfig(
                authorizeUrl = "https://example.test/oauth/authorize",
                tokenUrl = "https://example.test/oauth/token",
                clientId = "test-app",
            ),
        )
        val fixture = ProbeFixture { _, _ -> failure(404, "endpoint missing") }

        assertEquals(ProviderProbeResult.Failed(ProviderProbeFailure.ENDPOINT), fixture.probe.check(login))
        assertEquals(listOf(login to textModel), fixture.replyRequests)
        assertNull(login.specific)
    }

    private class ProbeFixture(
        list: List<Model> = emptyList(),
        response: (ProviderConfig, Model) -> HealthCheckResult = { _, _ -> error("Unexpected text request") },
    ) {
        val listRequests = mutableListOf<ProviderConfig>()
        val replyRequests = mutableListOf<Pair<ProviderConfig, Model>>()
        val probe = ProviderConnectionProbe { config ->
            object : Provider {
                override val id = config.id
                override val displayName = config.displayName
                override fun streamChat(request: ChatRequest): Flow<ChatStreamEvent> = emptyFlow()

                override suspend fun listModels(config: ProviderConfig): List<Model> {
                    listRequests += config
                    return list
                }

                override suspend fun healthCheck(model: Model): HealthCheckResult {
                    replyRequests += config to model
                    return response(config, model)
                }
            }
        }
    }

    private companion object {
        val textModel = Model(id = "chat", providerId = "test")
        val config = ProviderConfig(id = "test", displayName = "Test", baseUrl = "https://example.test", models = listOf(textModel))

        fun failure(code: Int, detail: String): HealthCheckResult =
            HealthCheckResult(success = false, message = detail, error = ProviderError.from(code, detail))
    }
}
