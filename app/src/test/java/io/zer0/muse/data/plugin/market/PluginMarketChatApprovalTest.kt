package io.zer0.muse.data.plugin.market

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import io.mockk.mockk
import io.zer0.muse.data.plugin.PluginSecurityGate
import io.zer0.muse.tools.PluginMarketToolsRegistrar
import io.zer0.muse.tools.ToolExecutionContext
import io.zer0.muse.tools.ToolRegistry
import java.io.File
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class PluginMarketChatApprovalTest {
    @Test
    fun managementFailureIsAToolErrorAndInvalidEnabledDoesNotRun() = runTest {
        val toggles = mutableListOf<Boolean>()
        val gateway = object : PluginMarketToolGateway by mockk<PluginMarketToolGateway>() {
            override suspend fun uninstall(pluginId: String): Result<String> =
                Result.failure(IllegalStateException("registry failed"))

            override suspend fun setEnabled(pluginId: String, enabled: Boolean): Result<String> {
                toggles += enabled
                return Result.failure(IllegalStateException("skill sync failed"))
            }
        }
        val registry = ToolRegistry(ApplicationProvider.getApplicationContext())
        PluginMarketToolsRegistrar(registry, gateway)

        val uninstall = registry.execute(PluginMarketToolsRegistrar.TOOL_MARKET_UNINSTALL, mapOf("plugin_id" to "sample"))
        assertTrue(uninstall.isError)
        assertEquals("registry failed", uninstall.content)
        val toggle = PluginMarketToolsRegistrar.TOOL_MARKET_SET_ENABLED
        val disabled = registry.execute(toggle, mapOf("plugin_id" to "sample", "enabled" to "false"))
        assertTrue(disabled.isError)
        assertEquals("skill sync failed", disabled.content)
        val invalid = registry.execute(toggle, mapOf("plugin_id" to "sample", "enabled" to "invalid"))
        assertTrue(invalid.isError)
        assertEquals(listOf(false), toggles)
    }

    @Test
    fun toolArgumentsCannotGrantTrustAndOnlyTheReviewedSessionCanConsumeAnApproval() = runTest {
        val plan = plan()
        val installs = mutableListOf<PluginInstallPlan>()
        val registry = ToolRegistry(ApplicationProvider.getApplicationContext())
        PluginMarketToolsRegistrar(registry, object : PluginMarketToolGateway {
            override suspend fun search(query: String): String = ""
            override suspend fun prepareInstall(entryId: String): Result<PluginInstallPlan> = Result.success(plan)
            override suspend fun installApproved(plan: PluginInstallPlan): Result<String> {
                installs += plan
                return Result.success("installed")
            }
            override fun discardInstall(plan: PluginInstallPlan) = Unit
            override suspend fun uninstall(pluginId: String): Result<String> = Result.success("")
            override suspend fun setEnabled(pluginId: String, enabled: Boolean): Result<String> = Result.success("")
        })
        val tool = PluginMarketToolsRegistrar.TOOL_MARKET_INSTALL
        val arguments = """{"plugin_id":"sample","trust_publisher":true}"""
        val approval = ApprovedPluginInstall("origin", plan)
        val context = ToolExecutionContext(scope = "chat", spaceId = "", sessionId = "origin", approvedPluginInstall = approval)

        assertTrue(registry.executeFromJson(tool, arguments).contains("未获本次确认"))
        assertTrue(registry.executeFromJson(tool, arguments, context.copy(sessionId = "other")).contains("未获本次确认"))
        assertTrue(registry.executeFromJson(tool, """{"plugin_id":"different"}""", context).contains("未获本次确认"))
        assertTrue(installs.isEmpty())

        assertTrue(registry.executeFromJson(tool, arguments, context).contains("installed"))
        assertTrue(registry.executeFromJson(tool, arguments, context).contains("未获本次确认"))
        assertEquals(listOf(plan), installs)
    }

    private fun plan(): PluginInstallPlan {
        val entry = PluginCatalogEntry(
            id = "sample",
            version = "1.0.0",
            name = "Sample",
            publisherId = "publisher.test",
            publisherKeyFingerprint = "a".repeat(64),
            artifactUrl = "https://example.com/sample.muse-plugin",
            artifactBytes = 100,
            artifactSha256 = "b".repeat(64),
            manifestSha256 = "c".repeat(64),
        )
        val preview = PluginSecurityGate.InstallPreview(
            id = entry.id,
            name = entry.name,
            version = entry.version,
            author = "",
            description = "",
            entry = "main.js",
            trust = "sandboxed",
            capabilities = emptyList(),
            permissions = emptyList(),
            tools = emptyList(),
            entrySha256 = "d".repeat(64),
            contentSha256 = entry.manifestSha256,
            entryBytes = 40,
            extraFileCount = 0,
            totalCodeBytes = 40,
            signatureStatus = PluginSecurityGate.SignatureStatus.VALID_UNTRUSTED,
            publisherId = entry.publisherId,
            publisherKeyFingerprint = entry.publisherKeyFingerprint,
            requiresPublisherTrust = true,
        )
        return PluginInstallPlan(entry, File("staged-fixture.muse-plugin"), entry.artifactSha256, preview, 0L, Long.MAX_VALUE)
    }
}
