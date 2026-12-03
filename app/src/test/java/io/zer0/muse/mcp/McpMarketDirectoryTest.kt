package io.zer0.muse.mcp

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import okhttp3.OkHttp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class McpMarketDirectoryTest {
    @Before
    fun initializeSuffixList() {
        OkHttp.initialize(ApplicationProvider.getApplicationContext())
    }

    @Test
    fun compatibleRemoteEntriesAreIndividuallySelectableAndDisabledUntilEnabled() {
        val remotes = """
            {"type":"streamable-http","url":"https://example.org/mcp"},
            {"type":"streamable-http","url":"https://example.org/mcp"},
            {"type":"sse","url":"https://example.org/sse"},
            {"type":"stdio","url":"https://example.org/ignored"},
            {"type":"streamable-http","url":"http://example.org/clear"},
            {"type":"streamable-http","url":"https://example.org/{workspace}/mcp"},
            {"type":"streamable-http","url":"https://user:pass@example.org/mcp"},
            {"type":"streamable-http","url":"https://example.org/auth","headers":[{"name":"Host","isRequired":true}]}
        """.trimIndent()
        val page = McpMarketDirectory.parse(
            """
            {"servers":[false, ${row("active", remotes)}, ${row("deprecated", remotes)}],
             "metadata":{"nextCursor":"page-2","count":3}}
            """.trimIndent(),
        )
        assertEquals("page-2", page.nextCursor)
        assertEquals(listOf(McpTransportType.STREAMABLE_HTTP, McpTransportType.SSE), page.entries.map { it.transport })
        val configs = page.entries.map { it.toConfig() }
        assertEquals(2, configs.map { it.id }.distinct().size)
        assertEquals("Example", configs.first().name)
        assertFalse(configs.first().enabled)
        assertFalse(configs.first().isConnectable())
    }

    @Test
    fun requiredHeadersAllowUserValuesAndKeepSecretsOutOfDirectoryDefaults() {
        val remotes = """
            {"type":"streamable-http","url":"https://example.org/headers","headers":[
              {"name":"X-Key","isSecret":true,"isRequired":true,"default":"publisher-value","choices":["publisher-choice"]},
              {"name":"X-Region","default":"east","choices":["east","west"]},
              {"name":"X-Optional"},
              {"name":"Host","default":"other.example.org"}
            ]}
        """.trimIndent()
        val entry = McpMarketDirectory.parse("""{"servers":[${row("active", remotes)}]}""").entries.single()
        assertEquals(McpMarketDirectory.Auth.HEADERS, entry.auth)
        assertTrue(entry.matches(McpMarketDirectory.Auth.HEADERS, McpTransportType.STREAMABLE_HTTP))
        assertFalse(entry.matches(McpMarketDirectory.Auth.HEADERS, McpTransportType.SSE))
        assertFalse(entry.matches(McpMarketDirectory.Auth.NONE, null))
        val key = entry.headers.first()
        assertTrue(key.secret)
        assertEquals("", key.suggestedValue)
        assertTrue(key.choices.isEmpty())
        assertThrows(IllegalArgumentException::class.java) { entry.toConfig() }
        assertThrows(IllegalArgumentException::class.java) {
            entry.toConfig(values = mapOf("X-Key" to "line\r\nbreak"))
        }
        assertThrows(IllegalArgumentException::class.java) {
            entry.toConfig(values = mapOf("X-Key" to "fixture", "X-Region" to "something-else"))
        }
        val configured = entry.toConfig(values = mapOf("X-Key" to "fixture", "X-Region" to "west"))
        assertEquals(mapOf("X-Key" to "fixture", "X-Region" to "west"), configured.headers)
        assertFalse(configured.isConnectable())
    }

    @Test
    fun registryEntriesWithTheSameEndpointKeepTheirOwnIdentityAndHeaders() {
        val serviceA = row("active", """{"type":"streamable-http","url":"https://example.org/mcp"}""")
        val serviceB = row("active", """
            {"type":"streamable-http","url":"https://example.org/mcp","headers":[{"name":"X-Workspace","isRequired":true}]}
        """.trimIndent()).replace("org.example/server", "org.other/server")
        val entries = McpMarketDirectory.parse("""{"servers":[$serviceA,$serviceB]}""").entries
        assertEquals(2, entries.map { it.id }.distinct().size)
        assertEquals(listOf(McpMarketDirectory.Auth.REGISTRY, McpMarketDirectory.Auth.HEADERS), entries.map { it.auth })
    }

    @Test
    fun templateResolvesTheAddressAndKeepsSeparateTenantConnections() {
        val remotes = """
            {"type":"streamable-http","url":"https://{tenant}.example.org/{region}/mcp?workspace={workspace}&mode=read",
             "variables":{
               "tenant":{"description":"Workspace tenant","isRequired":true},
               "region":{"default":"east","choices":["east","west"]},
               "workspace":{"isRequired":true}
             }, "headers":[{"name":"X-Access","isRequired":true,"isSecret":true}]}
        """.trimIndent()
        val entry = McpMarketDirectory.parse("""{"servers":[${row("active", remotes)}]}""").entries.single()
        assertNull(entry.resolvedUrl(emptyMap()))
        val variables = mapOf("tenant" to "alpha-1", "workspace" to "North & East=#2")
        val headers = mapOf("X-Access" to "fixture")
        val address = "https://alpha-1.example.org/east/mcp?workspace=North%20%26%20East%3D%232&mode=read"
        assertEquals(address, entry.resolvedUrl(variables))
        val first = entry.toConfig(values = headers, variables = variables)
        assertEquals(address, first.url)
        assertEquals(headers, first.headers)
        assertFalse(first.isConnectable())
        assertTrue(first.id.length <= 64)
        assertTrue(entry.ownsConnection(first))
        val second = entry.toConfig(values = headers, variables = variables + ("tenant" to "beta"))
        assertTrue(first.id != second.id)
        assertTrue(entry.ownsConnection(second))
        assertEquals(first.id, entry.toConfig(values = headers, variables = variables + ("tenant" to "ALPHA-1")).id)
        assertNull(entry.resolvedUrl(variables + ("tenant" to "example.net/other")))
        assertNull(entry.resolvedUrl(variables + ("region" to "another-region")))
    }

    @Test
    fun pathValuesCannotRestructureTheAddressOrBecomeOtherVariables() {
        val remotes = """
            {"type":"streamable-http","url":"https://service.example.org/{project}/mcp/{task}",
              "variables":{"project":{"isRequired":true},"task":{"isRequired":true}}}
        """.trimIndent()
        val entry = McpMarketDirectory.parse("""{"servers":[${row("active", remotes)}]}""").entries.single()
        assertNull(entry.resolvedUrl(mapOf("project" to "..", "task" to "check")))
        val address = entry.resolvedUrl(mapOf("project" to "museurlvariable1end", "task" to "qa/report?1"))
        assertEquals("https://service.example.org/museurlvariable1end/mcp/qa%2Freport%3F1", address)
    }

    @Test
    fun templatesCannotSupplyCredentialsOrReplaceTheRegisteredDomain() {
        val remotes = """
            {"type":"streamable-http","url":"https://service.example.org/{token}/mcp","variables":{"token":{"isSecret":true}}},
            {"type":"streamable-http","url":"https://{domain}.org/mcp","variables":{"domain":{}}},
            {"type":"streamable-http","url":"https://{domain}.co.uk/mcp","variables":{"domain":{}}},
            {"type":"streamable-http","url":"https://{user}@service.example.org/mcp","variables":{"user":{}}},
            {"type":"streamable-http","url":"https://service.example.org:{port}/mcp","variables":{"port":{}}},
            {"type":"streamable-http","url":"https://%6duseurlvariable7end.example.org/{id}","variables":{"id":{}}}
        """.trimIndent()
        assertTrue(McpMarketDirectory.parse("""{"servers":[${row("active", remotes)}]}""").entries.isEmpty())
    }

    @Test
    fun pinnedNpmPackageKeepsValuesInTheirDeclaredArgumentsOrEnvironment() {
        val npm = npm(
            """
            "packageArguments":[
              {"type":"positional","value":"mcp"},
              {"type":"named","name":"-t","default":"stdio"},
              {"type":"named","name":"--offset","format":"number","isRequired":true},
              {"type":"named","name":"--mode","default":"read","choices":["read","write"]},
              {"type":"positional","valueHint":"directory","isRequired":true,"isRepeated":true}
            ],
            "environmentVariables":[
              {"name":"service_token","value":"publisher-value","default":"publisher-default","choices":["publisher-choice"]},
              {"name":"LOG_LEVEL","default":"info"},
              {"name":"BANNER","value":""}
            ]
            """.trimIndent(),
        )
        val entries = packages("$npm,${npm.replace("1.0.0", "1.1.0")}")
        assertEquals(2, entries.map { it.id }.distinct().size)
        val entry = entries.first()
        assertTrue(entry.matches(McpMarketDirectory.Auth.ENVIRONMENT, McpTransportType.STDIO))
        val pkg = requireNotNull(entry.npmPackage)
        val secret = pkg.fields.single { it.id == "env:service_token" }
        assertTrue(secret.secret)
        assertTrue(secret.required)
        assertEquals("", secret.suggestedValue)
        assertTrue(secret.choices.isEmpty())
        val values = mapOf(
            "arg:2" to "-12", "arg:4" to "/fixture/with space\n/fixture/with \"quote\"",
            "env:service_token" to "user-token",
        )
        assertThrows(IllegalArgumentException::class.java) { entry.toConfig(packageValues = values - secret.id) }
        assertThrows(IllegalArgumentException::class.java) {
            entry.toConfig(packageValues = values + ("arg:2" to "NaN"))
        }
        assertThrows(IllegalArgumentException::class.java) {
            entry.toConfig(packageValues = values + ("arg:3" to "unexpected"))
        }
        val config = entry.toConfig(packageValues = values)
        assertEquals(
            listOf(
                "npx", "--yes", "--registry=https://registry.npmjs.org", "--", "@example/server@1.0.0",
                "mcp", "-t", "stdio", "--offset=-12", "--mode=read", "/fixture/with space", "/fixture/with \"quote\"",
            ),
            McpStdioCommand.tokenize(config.command),
        )
        assertEquals(mapOf("service_token" to "user-token", "LOG_LEVEL" to "info", "BANNER" to ""), config.environment)
        assertFalse(config.command.contains("user-token"))
        assertEquals("", config.url)
        assertFalse(config.enabled)
        assertFalse(config.isConnectable())
        assertTrue(entry.ownsConnection(config))
    }

    @Test
    fun combinesTemplateVariablesIntoOneArgumentOrEnvironmentValue() {
        val entry = packages(npm(
            """
            "packageArguments":[
              {"type":"named","name":"--mount","value":"{root}/{workspace}/{workspace}/{literal}",
               "variables":{"root":{"value":"/fixture"},"workspace":{"default":"first"}}},
              {"type":"named","name":"--optional","value":"tag={tag}","variables":{"tag":{}}}
            ],
            "environmentVariables":[
              {"name":"AUTH","value":"Bearer {token}",
               "variables":{"token":{"isSecret":true,"isRequired":true,"default":"fixture-placeholder"}}}
            ]
            """.trimIndent(),
        )).single()
        val pack = requireNotNull(entry.npmPackage)
        val token = pack.fields.single { it.secret }
        assertEquals("", token.suggestedValue)
        assertThrows(IllegalArgumentException::class.java) { entry.toConfig() }
        val config = entry.toConfig(packageValues = mapOf(token.id to "user-token", "arg:0:workspace" to "A {root}"))
        assertEquals(mapOf("AUTH" to "Bearer user-token"), config.environment)
        assertEquals(
            listOf("--mount=/fixture/A {root}/A {root}/{literal}"),
            McpStdioCommand.tokenize(config.command).drop(5),
        )
    }

    @Test
    fun repeatsTemplateRowsInOrderAndChecksMultiValueCounts() {
        val entry = packages(npm(
            """
            "packageArguments":[
              {"type":"named","name":"--alias","value":"{source}={target}","isRepeated":true,
               "variables":{"source":{"isRequired":true},"target":{"default":"common"}}}
            ]
            """.trimIndent(),
        )).single()
        val values = mapOf("arg:0:source" to "first\nsecond")
        val shared = entry.toConfig(packageValues = values)
        assertEquals(listOf("--alias=first=common", "--alias=second=common"), McpStdioCommand.tokenize(shared.command).drop(5))
        val paired = entry.toConfig(packageValues = values + ("arg:0:target" to "alpha\nbeta"))
        assertEquals(listOf("--alias=first=alpha", "--alias=second=beta"), McpStdioCommand.tokenize(paired.command).drop(5))
        assertThrows(IllegalArgumentException::class.java) {
            entry.toConfig(packageValues = values + ("arg:0:target" to "alpha\nbeta\ngamma"))
        }
    }

    @Test
    fun unusedTemplateDefinitionsDoNotHidePackagesOrPromptForUnusedValues() {
        val entry = packages(npm(
            """
            "packageArguments":[
              {"type":"named","name":"--path","value":"{region}/{path}","variables":{
                "path":{"default":"docs"},"unused":{"isRequired":true,"isSecret":true}}},
              {"type":"named","name":"--format","value":"{format}","variables":{"unused":{}}},
              {"type":"named","name":"--mode","default":"local","variables":{"unused":{}}}
            ]
            """.trimIndent(),
        )).single()
        assertEquals(listOf("arg:0:path", "arg:2"), requireNotNull(entry.npmPackage).fields.map { it.id })
        assertEquals(
            listOf("--path={region}/docs", "--format={format}", "--mode=local"),
            McpStdioCommand.tokenize(entry.toConfig().command).drop(5),
        )
    }

    @Test
    fun requiredTemplateNeedsASubstitutionAndChecksLengthAfterExpansion() {
        val entry = packages(npm(
            """
            "environmentVariables":[{"name":"LOCATION","value":"{path}/{path}","isRequired":true,
              "variables":{"path":{}}}]
            """.trimIndent(),
        )).single()
        assertThrows(IllegalArgumentException::class.java) { entry.toConfig() }
        val key = "env:LOCATION:path"
        val path = "x".repeat(2047)
        assertEquals(mapOf("LOCATION" to "$path/$path"), entry.toConfig(packageValues = mapOf(key to path)).environment)
        assertThrows(IllegalArgumentException::class.java) {
            entry.toConfig(packageValues = mapOf(key to "${path}x"))
        }
    }

    @Test
    fun directorySkipsPackagesThatNeedANonstandardLaunchOrIntegrityVerification() {
        val valid = npm()
        val incompatible = listOf(
            valid.replace("1.0.0", "latest"),
            valid.replace("1.0.0", "^1.0.0"),
            valid.replace("\"npm\"", "\"pypi\""),
            valid.replace("\"stdio\"", "\"streamable-http\""),
            npm(""""registryBaseUrl":"https://example.org/registry""""),
            npm(""""runtimeArguments":[{"type":"named","name":"--cache","value":"other"}]"""),
            npm(""""fileSha256":"${"a".repeat(64)}""""),
            npm(""""packageArguments":[{"type":"named","name":"--key","isSecret":true}]"""),
            npm(""""packageArguments":[{"type":"named","name":"--key","value":"{credential}","variables":{"credential":{"isSecret":true}}}]"""),
            npm(""""environmentVariables":[{"name":"NODE_OPTIONS"}]"""),
            npm(""""environmentVariables":[{"name":"https_proxy"}]"""),
            npm(""""environmentVariables":[{"name":"npm_config_userconfig"}]"""),
        )
        incompatible.forEach { assertTrue(packages(it).isEmpty()) }
        val npm = requireNotNull(packages(valid).single().npmPackage)
        assertEquals("@example/server@1.0.0", npm.spec)
    }

    private fun packages(packages: String): List<McpMarketDirectory.Entry> =
        McpMarketDirectory.parse(
            """
            {"servers":[{"server":{"name":"org.example/package","title":"Example","packages":[$packages]},
            "_meta":{"io.modelcontextprotocol.registry/official":{"status":"active"}}}]}
            """.trimIndent(),
        ).entries

    private fun npm(extra: String = ""): String =
        """{"registryType":"npm","identifier":"@example/server","version":"1.0.0","transport":{"type":"stdio"}""" +
            extra.takeIf(String::isNotBlank)?.let { ",$it" }.orEmpty() + "}"

    private fun row(status: String, remotes: String): String = """
        {"server":{"name":"org.example/server","title":"Example","description":"Description",
         "version":"1.0.0","remotes":[$remotes]},
         "_meta":{"io.modelcontextprotocol.registry/official":{"status":"$status"}}}
    """.trimIndent()
}
