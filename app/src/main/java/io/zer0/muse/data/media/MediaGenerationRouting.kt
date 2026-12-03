package io.zer0.muse.data.media

import io.zer0.ai.core.ProviderConfig
import io.zer0.ai.core.ProviderType
import io.zer0.muse.R
import io.zer0.muse.data.SettingsRepository
import java.net.URI
import kotlinx.coroutines.flow.first

internal enum class MediaRouteIssue(val messageRes: Int) {
    IMAGE_PROVIDER(R.string.err_image_gen_no_provider),
    VIDEO_PROVIDER(R.string.media_studio_no_video_provider),
    PROVIDER_REMOVED(R.string.agent_route_provider_missing),
    PROVIDER_DISABLED(R.string.agent_route_provider_disabled),
    CREDENTIALS_MISSING(R.string.agent_route_credentials_missing),
    IMAGE_MODEL(R.string.err_image_gen_model_no_output),
    VIDEO_MODEL(R.string.settings_video_gen_no_model),
}

internal sealed interface MediaGenerationRoute {
    data class Ready(val provider: ProviderConfig, val modelId: String) : MediaGenerationRoute
    data class Unavailable(val issue: MediaRouteIssue) : MediaGenerationRoute
}

internal object MediaGenerationRouting {
    fun imageCandidate(provider: ProviderConfig): Boolean = provider.enabled &&
        (provider.apiKey.isNotBlank() || provider.allowMissingApiKey) && hasImageAdapter(provider)

    fun videoCandidate(provider: ProviderConfig): Boolean = provider.enabled && provider.apiKey.isNotBlank() &&
        provider.models.any { it.supportsVideoOutput() }

    fun resolveImage(
        providers: List<ProviderConfig>,
        activeProviderId: String?,
        providerId: String,
        modelId: String,
    ): MediaGenerationRoute {
        val provider = if (providerId.isNotBlank()) {
            providers.firstOrNull { it.id == providerId }
                ?: return MediaGenerationRoute.Unavailable(MediaRouteIssue.PROVIDER_REMOVED)
        } else {
            providers.firstOrNull { it.enabled && it.id == activeProviderId }
                ?: providers.firstOrNull { it.enabled }
                ?: return MediaGenerationRoute.Unavailable(MediaRouteIssue.IMAGE_PROVIDER)
        }
        if (!provider.enabled) return MediaGenerationRoute.Unavailable(MediaRouteIssue.PROVIDER_DISABLED)
        if (provider.apiKey.isBlank() && !provider.allowMissingApiKey) {
            return MediaGenerationRoute.Unavailable(MediaRouteIssue.CREDENTIALS_MISSING)
        }
        if (!hasImageAdapter(provider)) return MediaGenerationRoute.Unavailable(MediaRouteIssue.IMAGE_MODEL)
        val selected = provider.models.firstOrNull { it.id == modelId }
        if (selected != null && !selected.supportsImageOutput()) return MediaGenerationRoute.Unavailable(MediaRouteIssue.IMAGE_MODEL)
        val effectiveModel = modelId.ifBlank { provider.models.firstOrNull { it.supportsImageOutput() }?.id.orEmpty() }
        return MediaGenerationRoute.Ready(provider, effectiveModel)
    }

    fun resolveVideo(
        providers: List<ProviderConfig>,
        providerId: String,
        modelId: String,
        requireRequestedModel: Boolean = false,
    ): MediaGenerationRoute {
        val provider = if (providerId.isNotBlank()) {
            providers.firstOrNull { it.id == providerId }
                ?: return MediaGenerationRoute.Unavailable(MediaRouteIssue.PROVIDER_REMOVED)
        } else if (modelId.isNotBlank()) {
            providers.firstOrNull { p -> videoCandidate(p) && p.models.any { it.id == modelId && it.supportsVideoOutput() } }
                ?: return MediaGenerationRoute.Unavailable(MediaRouteIssue.VIDEO_MODEL)
        } else {
            providers.firstOrNull(::videoCandidate) ?: return MediaGenerationRoute.Unavailable(MediaRouteIssue.VIDEO_PROVIDER)
        }
        if (!provider.enabled) return MediaGenerationRoute.Unavailable(MediaRouteIssue.PROVIDER_DISABLED)
        if (provider.apiKey.isBlank()) return MediaGenerationRoute.Unavailable(MediaRouteIssue.CREDENTIALS_MISSING)
        val models = provider.models.filter { it.supportsVideoOutput() }
        val model = models.firstOrNull { it.id == modelId }
            ?: models.firstOrNull().takeUnless { requireRequestedModel && modelId.isNotBlank() }
            ?: return MediaGenerationRoute.Unavailable(MediaRouteIssue.VIDEO_MODEL)
        return MediaGenerationRoute.Ready(provider, model.id)
    }

    private fun hasImageAdapter(provider: ProviderConfig): Boolean = when (provider.type) {
        ProviderType.OPENAI, ProviderType.OPENAI_RESPONSES, ProviderType.GEMINI -> true
        ProviderType.ANTHROPIC -> provider.models.any { it.supportsImageOutput() } ||
            provider.specId == "agnes" || provider.id.removePrefix("preset_") == "agnes" ||
            runCatching { URI(provider.baseUrl).host.orEmpty().contains("agnes", ignoreCase = true) }.getOrDefault(false)
    }
}

internal suspend fun SettingsRepository.resolveImageToolDefaults(): MediaGenerationRoute {
    val defaults = imageGenConfigFlow.first()
    return MediaGenerationRouting.resolveImage(getAllProviders(), activeProviderIdFlow.first(), defaults.providerId, defaults.modelId)
}
