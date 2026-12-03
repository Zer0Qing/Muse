package io.zer0.muse.data.provider

import io.zer0.ai.ProviderRegistry
import io.zer0.ai.core.Model
import io.zer0.ai.core.Provider
import io.zer0.ai.core.ProviderConfig
import io.zer0.ai.core.ProviderError
import io.zer0.ai.core.ProviderException
import io.zer0.ai.core.ProviderSpecificConfig
import io.zer0.ai.core.ProviderType
import io.zer0.ai.openai.OpenAiEndpointCandidates
import io.zer0.ai.openai.OpenAiEndpointCandidates.ProtocolKind
import io.zer0.common.Result
import io.zer0.common.resultOf
import java.net.SocketTimeoutException
import kotlinx.coroutines.withTimeoutOrNull

internal enum class ProviderProbeFailure {
    AUTH, PERMISSION, QUOTA, RATE_LIMIT, MODEL, ENDPOINT, TIMEOUT, NETWORK, SERVER, EMPTY_MODELS, OTHER,
}

internal sealed interface ProviderProbeResult {
    sealed interface ReplyCheck : ProviderProbeResult
    data class Replied(val modelId: String) : ReplyCheck
    data class Listed(val count: Int) : ProviderProbeResult
    data class Failed(val reason: ProviderProbeFailure) : ReplyCheck
    data class Alternative(val config: ProviderConfig, val protocol: ProtocolKind) : ProviderProbeResult
}

internal class ProviderConnectionProbe(private val providerFor: (ProviderConfig) -> Provider = ProviderRegistry::createForDiagnostics) {
    suspend fun check(config: ProviderConfig): ProviderProbeResult {
        val model = config.models.firstOrNull(Model::canCheckTextReply)
        if (model == null) {
            val result = withTimeoutOrNull(Provider.HEALTH_CHECK_TIMEOUT_MS) {
                resultOf { providerFor(config).listModels(config) }
            } ?: return ProviderProbeResult.Failed(ProviderProbeFailure.TIMEOUT)
            return when (result) {
                is Result.Success -> if (result.data.isEmpty()) {
                    ProviderProbeResult.Failed(ProviderProbeFailure.EMPTY_MODELS)
                } else {
                    ProviderProbeResult.Listed(result.data.size)
                }
                is Result.Error -> ProviderProbeResult.Failed(result.probeFailure())
            }
        }

        val original = checkModel(config, model)
        if (original != ProviderProbeResult.Failed(ProviderProbeFailure.ENDPOINT)) return original
        return withTimeoutOrNull(ALTERNATIVE_TIMEOUT_MS) {
            findAlternative(config, model)
        } ?: original
    }

    suspend fun checkModel(config: ProviderConfig, model: Model): ProviderProbeResult.ReplyCheck {
        if (!model.canCheckTextReply()) return ProviderProbeResult.Failed(ProviderProbeFailure.MODEL)
        return when (val result = resultOf { providerFor(config).healthCheck(model.copy(providerId = config.id)) }) {
            is Result.Success -> if (result.data.success) {
                ProviderProbeResult.Replied(model.id)
            } else {
                ProviderProbeResult.Failed(classifyProbeFailure(result.data.error, result.data.message))
            }
            is Result.Error -> ProviderProbeResult.Failed(result.probeFailure())
        }
    }

    private suspend fun findAlternative(config: ProviderConfig, model: Model): ProviderProbeResult.Alternative? {
        val originalProtocol = config.probeProtocol()
        val specific = config.resolvedSpecific()
        // A different protocol has a different request body and authentication contract.
        val canChangeProtocol = !config.builtIn && !config.allowMissingApiKey && config.oauthConfig == null &&
            specific == originalProtocol.defaultSpecific()
        if (config.oauthConfig != null || (specific as? ProviderSpecificConfig.Gemini)?.useVertexAI == true) return null
        val base = config.baseUrl.trimEnd('/')
        val candidates = OpenAiEndpointCandidates.protocolProbes(base.removeSuffix("/v1"))
            .sortedBy { if (it.protocol == originalProtocol) 0 else 1 }
        for (candidate in candidates) {
            if (candidate.protocol == originalProtocol && candidate.baseUrl == base) continue
            if (candidate.protocol != originalProtocol && !canChangeProtocol) continue
            val probe = if (candidate.protocol == originalProtocol) {
                config.copy(baseUrl = candidate.baseUrl)
            } else {
                config.copy(
                    baseUrl = candidate.baseUrl,
                    type = candidate.protocol.providerType(),
                    specific = candidate.protocol.defaultSpecific(),
                )
            }
            val result = checkModel(probe, model)
            if (result is ProviderProbeResult.Replied) return ProviderProbeResult.Alternative(probe, candidate.protocol)
            if (result == ProviderProbeResult.Failed(ProviderProbeFailure.RATE_LIMIT) ||
                result == ProviderProbeResult.Failed(ProviderProbeFailure.QUOTA)
            ) return null
        }
        return null
    }

    private companion object {
        const val ALTERNATIVE_TIMEOUT_MS = 25_000L
    }
}

internal fun Model.canCheckTextReply(): Boolean = id.isNotBlank() &&
    inputModalities.any { it.equals("text", ignoreCase = true) } &&
    outputModalities.any { it.equals("text", ignoreCase = true) }

private fun Result.Error.probeFailure(): ProviderProbeFailure {
    val providerError = (throwable as? ProviderException)?.providerError ?: throwable?.let(ProviderError::from)
    return classifyProbeFailure(providerError, message)
}

private val HTTP_STATUS = Regex("\\bhttp\\s+(\\d{3})\\b", RegexOption.IGNORE_CASE)

private fun classifyProbeFailure(error: ProviderError?, message: String?): ProviderProbeFailure {
    val detail = (message.orEmpty() + " " + error?.displayMessage.orEmpty()).lowercase()
    val status = error?.httpCode ?: HTTP_STATUS.find(detail)?.groupValues?.getOrNull(1)?.toIntOrNull()
    return when {
        status == 402 || error is ProviderError.InsufficientQuota || ProviderError.isInsufficientQuotaBody(detail) -> ProviderProbeFailure.QUOTA
        status == 403 -> ProviderProbeFailure.PERMISSION
        status == 401 || error is ProviderError.AuthError -> ProviderProbeFailure.AUTH
        status == 429 || error is ProviderError.RateLimit -> ProviderProbeFailure.RATE_LIMIT
        error?.cause is SocketTimeoutException || "timeout" in detail || "timed out" in detail -> ProviderProbeFailure.TIMEOUT
        "model_not_found" in detail || "model not found" in detail || "unknown model" in detail ||
            ("model" in detail && "does not exist" in detail) -> ProviderProbeFailure.MODEL
        OpenAiEndpointCandidates.looksLikeMissingEndpoint(status, null, detail) ||
            "html page instead" in detail -> ProviderProbeFailure.ENDPOINT
        error is ProviderError.Network -> ProviderProbeFailure.NETWORK
        error is ProviderError.ServerError -> ProviderProbeFailure.SERVER
        else -> ProviderProbeFailure.OTHER
    }
}

private fun ProviderConfig.probeProtocol(): ProtocolKind = when (type) {
    ProviderType.OPENAI -> if ((resolvedSpecific() as? ProviderSpecificConfig.OpenAI)?.useResponseApi == true) {
        ProtocolKind.OPENAI_RESPONSES
    } else {
        ProtocolKind.OPENAI_CHAT
    }
    ProviderType.OPENAI_RESPONSES -> ProtocolKind.OPENAI_RESPONSES
    ProviderType.ANTHROPIC -> ProtocolKind.ANTHROPIC
    ProviderType.GEMINI -> ProtocolKind.GEMINI
}

private fun ProtocolKind.providerType(): ProviderType = when (this) {
    ProtocolKind.OPENAI_CHAT -> ProviderType.OPENAI
    ProtocolKind.OPENAI_RESPONSES -> ProviderType.OPENAI_RESPONSES
    ProtocolKind.ANTHROPIC -> ProviderType.ANTHROPIC
    ProtocolKind.GEMINI -> ProviderType.GEMINI
}

private fun ProtocolKind.defaultSpecific(): ProviderSpecificConfig = ProviderSpecificConfig.defaultFor(providerType())
