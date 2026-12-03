package io.zer0.ai

import io.zer0.ai.core.Model
import io.zer0.ai.core.ModelListCache
import io.zer0.ai.core.ProviderConfig
import io.zer0.ai.core.ProviderSpecificConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class ProviderRegistryTest {
    @Test
    fun credentialAndHeaderChangesReplaceTheRuntimeClient() {
        val config = ProviderConfig(
            id = "test-registry-credentials",
            displayName = "Test",
            baseUrl = "https://example.test",
            apiKey = "old-test-suffix",
            specific = ProviderSpecificConfig.OpenAI(customHeaders = mapOf("X-Route" to "old")),
        )
        val original = ProviderRegistry.create(config)
        assertSame(original, ProviderRegistry.create(config.copy()))

        val keyChanged = config.copy(apiKey = "new-test-suffix")
        val newKeyClient = ProviderRegistry.create(keyChanged)
        assertNotSame(original, newKeyClient)

        val headersChanged = keyChanged.copy(
            specific = ProviderSpecificConfig.OpenAI(customHeaders = mapOf("X-Route" to "new")),
        )
        assertNotSame(newKeyClient, ProviderRegistry.create(headersChanged))
    }

    @Test
    fun checkingADraftKeepsTheExistingRuntimeClient() {
        val configured = ProviderConfig(
            id = "test-registry-draft",
            displayName = "Test",
            baseUrl = "https://example.test",
            requestLimitPerMinute = 10,
        )
        val original = ProviderRegistry.create(configured)
        val draft = configured.copy(baseUrl = "${configured.baseUrl}/v1")

        assertNotSame(original, ProviderRegistry.createForDiagnostics(draft))
        assertSame(original, ProviderRegistry.create(configured))
    }

    @Test
    fun modelListCacheKeepsCredentialAndHeaderChangesIsolated() {
        val config = ProviderConfig(
            id = "test-model-list-credentials",
            displayName = "Test",
            baseUrl = "https://example.test",
            apiKey = "old-test-suffix",
            specific = ProviderSpecificConfig.OpenAI(customHeaders = mapOf("X-Route" to "old")),
        )
        val models = listOf(Model(id = "chat", providerId = config.id))
        ModelListCache.put(config, models)
        try {
            assertEquals(models, ModelListCache.get(config.copy()))
            assertNull(ModelListCache.get(config.copy(apiKey = "new-test-suffix")))
            assertNull(ModelListCache.get(config.copy(
                specific = ProviderSpecificConfig.OpenAI(customHeaders = mapOf("X-Route" to "new")),
            )))
        } finally {
            ModelListCache.invalidate(config.id)
        }
    }
}
