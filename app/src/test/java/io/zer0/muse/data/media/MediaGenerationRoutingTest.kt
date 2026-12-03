package io.zer0.muse.data.media

import io.zer0.ai.core.Model
import io.zer0.ai.core.ProviderConfig
import io.zer0.ai.core.ProviderType
import org.junit.Assert.assertEquals
import org.junit.Test

class MediaGenerationRoutingTest {
    @Test
    fun explicitImageProviderDoesNotFallBackToAnActiveProvider() {
        val active = provider("active")
        val selected = provider("selected").copy(enabled = false)

        assertEquals(
            MediaGenerationRoute.Unavailable(MediaRouteIssue.PROVIDER_DISABLED),
            MediaGenerationRouting.resolveImage(listOf(active, selected), active.id, selected.id, "draw"),
        )
        assertEquals(
            MediaGenerationRoute.Unavailable(MediaRouteIssue.PROVIDER_REMOVED),
            MediaGenerationRouting.resolveImage(listOf(active), active.id, selected.id, "draw"),
        )
    }

    @Test
    fun imageDefaultsRespectActiveProviderAndSupportsUndeclaredModelIds() {
        val first = provider("first")
        val active = provider("active", type = ProviderType.OPENAI_RESPONSES)
        val providers = listOf(first, active)

        assertEquals(MediaGenerationRoute.Ready(active, "draw"), MediaGenerationRouting.resolveImage(providers, active.id, "", ""))
        assertEquals(
            MediaGenerationRoute.Ready(active, "relay-image"),
            MediaGenerationRouting.resolveImage(providers, first.id, active.id, "relay-image"),
        )
        assertEquals(
            MediaGenerationRoute.Unavailable(MediaRouteIssue.IMAGE_MODEL),
            MediaGenerationRouting.resolveImage(providers, first.id, active.id, "chat"),
        )
    }

    @Test
    fun savedVideoModelFallsBackOnlyWithinItsProviderAndExplicitToolModelIsStrict() {
        val first = provider("first")
        val selected = provider("selected")
        val providers = listOf(first, selected)

        assertEquals(
            MediaGenerationRoute.Ready(selected, "video"),
            MediaGenerationRouting.resolveVideo(providers, selected.id, "removed-model"),
        )
        assertEquals(
            MediaGenerationRoute.Unavailable(MediaRouteIssue.VIDEO_MODEL),
            MediaGenerationRouting.resolveVideo(providers, selected.id, "removed-model", requireRequestedModel = true),
        )
        assertEquals(MediaGenerationRoute.Ready(first, "video"), MediaGenerationRouting.resolveVideo(providers, "", ""))
    }

    @Test
    fun videoAdaptersRequireCredentialsEvenWhenTextCanUseTheProviderWithoutAKey() {
        val keyless = provider("keyless").copy(apiKey = "", allowMissingApiKey = true)
        val usable = provider("usable")

        assertEquals(MediaGenerationRoute.Ready(usable, "video"), MediaGenerationRouting.resolveVideo(listOf(keyless, usable), "", ""))
        assertEquals(
            MediaGenerationRoute.Unavailable(MediaRouteIssue.CREDENTIALS_MISSING),
            MediaGenerationRouting.resolveVideo(listOf(keyless, usable), keyless.id, "video"),
        )
    }

    private fun provider(id: String, type: ProviderType = ProviderType.OPENAI) = ProviderConfig(
        id = id,
        displayName = id,
        type = type,
        apiKey = "test-key",
        models = listOf(
            Model(id = "chat", providerId = id),
            Model(id = "draw", providerId = id, outputModalities = setOf("image")),
            Model(id = "video", providerId = id, supportsVideo = true),
        ),
    )
}
