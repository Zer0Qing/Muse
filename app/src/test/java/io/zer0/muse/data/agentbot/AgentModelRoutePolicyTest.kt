package io.zer0.muse.data.agentbot

import io.zer0.ai.core.Model
import io.zer0.ai.core.ProviderConfig
import io.zer0.ai.core.ProviderSpecificConfig
import io.zer0.ai.core.ProviderType
import io.zer0.muse.data.agentbot.AgentModelRouter.Binding
import io.zer0.muse.data.agentbot.AgentModelRouter.Role
import io.zer0.muse.data.agentbot.AgentModelRouter.Route
import io.zer0.muse.data.agentbot.AgentModelRouter.RouteIssue
import io.zer0.muse.ui.settings.matchesVisionProbeColor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentModelRoutePolicyTest {
    @Test
    fun explicitProviderIsNeverReplacedByAnotherProviderWithTheSameModelId() {
        val requested = provider("requested")
        val other = provider("other")
        val binding = Binding(requested.id, "text-model")

        assertEquals(
            Route.Unavailable(RouteIssue.PROVIDER_MISSING),
            AgentModelRouter.inspect(Role.FOREGROUND, binding, listOf(other)),
        )
        assertEquals(
            Route.Unavailable(RouteIssue.PROVIDER_DISABLED),
            AgentModelRouter.inspect(Role.BACKGROUND, binding, listOf(other, requested.copy(enabled = false))),
        )
        assertEquals(
            Route.Unavailable(RouteIssue.MODEL_MISSING),
            AgentModelRouter.inspect(Role.BACKGROUND, binding, listOf(other, requested.copy(models = emptyList()))),
        )
    }

    @Test
    fun legacyBindingResolvesUniqueActiveOwnerAndReportsAmbiguity() {
        val first = provider("first")
        val second = provider("second")
        val binding = Binding(modelId = "text-model")

        assertEquals(
            Route.Unavailable(RouteIssue.AMBIGUOUS_MODEL),
            AgentModelRouter.inspect(Role.FOREGROUND, binding, listOf(first, second)),
        )
        assertEquals(
            Route.Selected(second, second.models.single()),
            AgentModelRouter.inspect(Role.FOREGROUND, binding, listOf(first.copy(enabled = false), second)),
        )
    }

    @Test
    fun visionOverrideKeepsItsOwnScopeAndReportsMissingCapability() {
        val main = provider("global", supportsVision = true)
        val device = provider("device")
        val overrideBinding = Binding(device.id, "text-model")
        val effective = AgentModelRouter.visionBinding(overrideBinding, main.id, "text-model")

        assertEquals(overrideBinding, effective)
        assertEquals(
            Route.Unavailable(RouteIssue.CAPABILITY),
            AgentModelRouter.inspect(Role.VISION, effective, listOf(main, device)),
        )
        val inherited = AgentModelRouter.visionBinding(Binding(), main.id, "text-model")
        assertEquals(Route.Selected(main, main.models.single()), AgentModelRouter.inspect(Role.VISION, inherited, listOf(main)))
    }

    @Test
    fun deviceVisionInheritsForegroundThenApplicationModel() {
        val main = provider("main", supportsVision = true)
        val agent = provider("agent", supportsVision = true)
        val providers = listOf(main, agent)
        val agentBinding = Binding(agent.id, "text-model")
        val mainBinding = Binding(main.id, "text-model")
        val routes = AgentModelRouter.Snapshot(foreground = agentBinding)

        assertEquals(agentBinding, AgentModelRouter.deviceVisionBinding(routes, providers, main.id, "text-model"))
        assertEquals(
            mainBinding,
            AgentModelRouter.deviceVisionBinding(routes.copy(vision = mainBinding), providers, main.id, "text-model"),
        )
        assertEquals(
            mainBinding,
            AgentModelRouter.deviceVisionBinding(AgentModelRouter.Snapshot(), providers, main.id, "text-model"),
        )
    }

    @Test
    fun pickerAndRuntimeUseTheSameCapabilitiesAndCredentials() {
        val plain = provider("plain")
        val vision = provider("vision", supportsVision = true)
        val unconfigured = provider("unconfigured", supportsVision = true).copy(apiKey = "")
        val imageOnly = provider("image", supportsVision = true).let { provider ->
            provider.copy(models = provider.models.map { it.copy(outputModalities = setOf("image")) })
        }
        val providers = listOf(plain, vision, unconfigured, imageOnly)

        assertEquals(listOf("vision"), AgentModelRouter.choices(Role.VISION, providers).map { it.provider.id })
        assertEquals(listOf("plain", "vision"), AgentModelRouter.choices(Role.FOREGROUND, providers).map { it.provider.id })
        assertEquals(
            Route.Unavailable(RouteIssue.CREDENTIALS_MISSING),
            AgentModelRouter.inspect(Role.VISION, Binding(unconfigured.id, "text-model"), providers),
        )
    }

    @Test
    fun vertexServiceAccountCanSupplyCredentialsWithoutAnApiKey() {
        val vertex = provider("vertex", supportsVision = true).copy(
            apiKey = "",
            type = ProviderType.GEMINI,
            specific = ProviderSpecificConfig.Gemini(
                useVertexAI = true,
                useServiceAccount = true,
                projectId = "test-project",
                serviceAccountEmail = "bot@example.test",
                privateKey = "test-key",
            ),
        )

        assertEquals(listOf(Route.Selected(vertex, vertex.models.single())), AgentModelRouter.choices(Role.VISION, listOf(vertex)))
    }

    @Test
    fun visualProbeRequiresTheColorOfTheSentSample() {
        assertTrue(matchesVisionProbeColor("**Green.**", "green"))
        assertFalse(matchesVisionProbeColor("The image is red", "blue"))
        assertFalse(matchesVisionProbeColor("Not red", "red"))
        assertFalse(matchesVisionProbeColor("It may be red or green", "red"))
        assertFalse(matchesVisionProbeColor("OK", "green"))
    }

    private fun provider(id: String, supportsVision: Boolean = false) = ProviderConfig(
        id = id,
        displayName = id,
        apiKey = "test-key",
        models = listOf(Model(id = "text-model", providerId = id, supportsVision = supportsVision, userEdited = true)),
    )
}
