package io.zer0.muse.data.agentbot

import android.content.Context
import android.content.SharedPreferences
import io.zer0.ai.ProviderConfigStore
import io.zer0.ai.core.Model
import io.zer0.ai.core.ProviderConfig
import io.zer0.ai.core.ProviderSpecificConfig
import io.zer0.ai.registry.ModelRegistry
import io.zer0.common.Logger
import io.zer0.common.resultOf
import io.zer0.muse.data.provider.canCheckTextReply
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Agent 分角色模型路由。
 *
 * 为前台对话、后台执行与设备视觉分别选择模型。留空时由各调用方解析默认设置。
 */
class AgentModelRouter(context: Context) {

    enum class Role(val prefKey: String) {
        FOREGROUND("agent_route_foreground"),
        BACKGROUND("agent_route_background"),
        VISION("agent_route_vision"),
    }

    data class Binding(
        val providerId: String = "",
        val modelId: String = "",
    ) {
        val isConfigured: Boolean get() = modelId.isNotBlank()
    }

    data class Snapshot(
        val foreground: Binding = Binding(),
        val background: Binding = Binding(),
        val vision: Binding = Binding(),
    )

    internal enum class RouteIssue { PROVIDER_MISSING, PROVIDER_DISABLED, CREDENTIALS_MISSING, MODEL_MISSING, AMBIGUOUS_MODEL, CAPABILITY }

    internal sealed interface Route {
        data object Inherited : Route
        data class Selected(val provider: ProviderConfig, val model: Model) : Route
        data class Unavailable(val issue: RouteIssue) : Route
    }

    private val prefs: SharedPreferences = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
    private val _snapshot = MutableStateFlow(readSnapshot())
    val snapshot: StateFlow<Snapshot> = _snapshot.asStateFlow()

    fun setBinding(role: Role, providerId: String, modelId: String) {
        val editor = prefs.edit()
        if (modelId.isBlank()) {
            editor.remove(role.prefKey)
        } else {
            editor.putString(role.prefKey, "${providerId.trim()}|${modelId.trim()}")
        }
        editor.apply()
        _snapshot.value = readSnapshot()
    }

    fun clearBinding(role: Role) {
        setBinding(role, "", "")
    }

    /**
     * 解析指定角色实际使用的 (ProviderConfig?, Model?)。
     * 无可用绑定时由调用方决定是否可以回退。
     */
    suspend fun resolve(role: Role, configStore: ProviderConfigStore): Pair<ProviderConfig?, Model?> {
        val binding = when (role) {
            Role.FOREGROUND -> _snapshot.value.foreground
            Role.BACKGROUND -> _snapshot.value.background
            Role.VISION -> _snapshot.value.vision
        }
        if (!binding.isConfigured) return null to null
        val providers = resultOf { configStore.getAllProviders() }
            .onError { _, error -> Logger.w("AgentModelRouter", "读取供应商列表失败", error) }
            .getOrNull().orEmpty()
        val route = inspect(role, binding, providers) as? Route.Selected ?: return null to null
        return route.provider to route.model
    }

    private fun readSnapshot(): Snapshot = Snapshot(
        foreground = parseBinding(prefs.getString(Role.FOREGROUND.prefKey, null)),
        background = parseBinding(prefs.getString(Role.BACKGROUND.prefKey, null)),
        vision = parseBinding(prefs.getString(Role.VISION.prefKey, null)),
    )

    private fun parseBinding(raw: String?): Binding {
        if (raw.isNullOrBlank()) return Binding()
        val sep = raw.indexOf('|')
        return if (sep < 0) {
            Binding(providerId = "", modelId = raw.trim())
        } else {
            Binding(
                providerId = raw.substring(0, sep).trim(),
                modelId = raw.substring(sep + 1).trim(),
            )
        }
    }

    companion object {
        private const val PREF_NAME = "muse_agent_model_router"

        internal fun visionBinding(deviceOverride: Binding, providerId: String?, modelId: String?): Binding = when {
            deviceOverride.isConfigured -> deviceOverride
            providerId.isNullOrBlank() || modelId.isNullOrBlank() -> Binding()
            else -> Binding(providerId, modelId)
        }

        internal fun deviceVisionBinding(
            routes: Snapshot,
            providers: List<ProviderConfig>,
            activeProviderId: String?,
            selectedModelId: String?,
        ): Binding {
            if (routes.vision.isConfigured) return routes.vision
            val foreground = inspect(Role.FOREGROUND, routes.foreground, providers) as? Route.Selected
            if (foreground != null) return Binding(foreground.provider.id, foreground.model.id)
            val provider = providers.firstOrNull { it.enabled && it.id == activeProviderId }
                ?: providers.firstOrNull { it.enabled }
                ?: return Binding()
            val model = provider.models.firstOrNull { it.id == selectedModelId }
                ?: provider.models.firstOrNull()
                ?: return Binding()
            return Binding(provider.id, model.id)
        }

        internal fun inspect(role: Role, binding: Binding, providers: List<ProviderConfig>): Route {
            if (!binding.isConfigured) return Route.Inherited
            val provider = if (binding.providerId.isNotBlank()) {
                providers.firstOrNull { it.id == binding.providerId }
                    ?: return Route.Unavailable(RouteIssue.PROVIDER_MISSING)
            } else {
                // Older preferences only stored the model id. An ambiguous id cannot identify a supplier.
                val matches = providers.filter { provider -> provider.enabled && provider.models.any { it.id == binding.modelId } }
                if (matches.size > 1) return Route.Unavailable(RouteIssue.AMBIGUOUS_MODEL)
                matches.firstOrNull() ?: return Route.Unavailable(RouteIssue.MODEL_MISSING)
            }
            if (!provider.enabled) return Route.Unavailable(RouteIssue.PROVIDER_DISABLED)
            val model = provider.models.firstOrNull { it.id == binding.modelId }
                ?: return Route.Unavailable(RouteIssue.MODEL_MISSING)
            if (!hasCredentials(provider)) return Route.Unavailable(RouteIssue.CREDENTIALS_MISSING)
            val enhanced = ModelRegistry.enhanceModel(model)
            if (!matchesRole(role, enhanced)) return Route.Unavailable(RouteIssue.CAPABILITY)
            return Route.Selected(provider, enhanced)
        }

        internal fun choices(role: Role, providers: List<ProviderConfig>): List<Route.Selected> = providers
            .filter { it.enabled && hasCredentials(it) }
            .flatMap { provider ->
                provider.models.mapNotNull { raw ->
                    val model = ModelRegistry.enhanceModel(raw)
                    Route.Selected(provider, model).takeIf { matchesRole(role, model) }
                }
            }

        private fun matchesRole(role: Role, model: Model): Boolean = when (role) {
            Role.FOREGROUND, Role.BACKGROUND -> model.canCheckTextReply()
            Role.VISION -> model.id.isNotBlank() && model.supportsVisionInput() &&
                model.outputModalities.any { it.equals("text", ignoreCase = true) }
        }

        private fun hasCredentials(provider: ProviderConfig): Boolean {
            if (provider.apiKey.isNotBlank() || provider.allowMissingApiKey) return true
            val vertex = provider.resolvedSpecific() as? ProviderSpecificConfig.Gemini ?: return false
            return vertex.useVertexAI && vertex.useServiceAccount && vertex.projectId.isNotBlank() &&
                vertex.serviceAccountEmail.isNotBlank() && vertex.privateKey.isNotBlank()
        }
    }
}
