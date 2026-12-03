package io.zer0.muse.mcp

import androidx.annotation.StringRes
import io.zer0.common.AppJson
import io.zer0.common.Hashing
import io.zer0.muse.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

internal object McpMarketDirectory {
    private val client = OkHttpClient.Builder().callTimeout(12, TimeUnit.SECONDS).followRedirects(false).build()
    private val endpoint = "https://registry.modelcontextprotocol.io/v0.1/servers".toHttpUrl()
    private const val MAX_RESPONSE_BYTES = 1024L * 1024
    private const val OFFICIAL = "io.modelcontextprotocol.registry/official"

    data class Page(val entries: List<Entry>, val nextCursor: String?)

    enum class Auth(val connectOnAdd: Boolean = true) {
        REGISTRY(false), NONE, TOKEN, OAUTH, HEADERS(false), ENVIRONMENT(false),
    }

    enum class Access { LOCAL_CODE, REMOTE_CONNECTION }

    data class HeaderField(
        val name: String,
        val description: String,
        val required: Boolean,
        val secret: Boolean,
        val suggestedValue: String,
        val choices: List<String>,
    ) {
        fun accepts(value: String): Boolean = when {
            value.isBlank() -> value.isEmpty() && !required
            !validHeaderValue(value) -> false
            else -> choices.isEmpty() || value in choices
        }
    }

    data class Entry(
        val serverName: String,
        val title: String,
        val description: String,
        val version: String,
        val transport: McpTransportType,
        val url: String,
        val auth: Auth = Auth.REGISTRY,
        @StringRes val summaryRes: Int? = null,
        val headers: List<HeaderField> = emptyList(),
        val addressTemplate: McpMarketUrlTemplate? = null,
        val npmPackage: McpMarketNpmPackage? = null,
    ) {
        private val location = npmPackage?.let { "npm:${it.spec}" } ?: url
        val id: String = "market_${Hashing.sha256Hex("$serverName\n$transport\n$location").take(32)}"

        val access: Access get() = if (transport == McpTransportType.STDIO) Access.LOCAL_CODE else Access.REMOTE_CONNECTION

        fun matches(authFilter: Auth?, transportFilter: McpTransportType?, accessFilter: Access? = null): Boolean =
            (authFilter == null || auth == authFilter) && (transportFilter == null || transport == transportFilter) &&
                (accessFilter == null || access == accessFilter)

        fun resolvedUrl(variables: Map<String, String>): String? =
            if (addressTemplate == null) url else addressTemplate.resolve(variables)

        fun connectionId(resolvedUrl: String): String =
            if (addressTemplate == null) id else "${id}_${Hashing.sha256Hex(resolvedUrl).take(24)}"

        fun ownsConnection(config: McpServerConfig): Boolean =
            config.transportType == transport && config.id == connectionId(config.url)

        fun toConfig(
            token: String = "",
            values: Map<String, String> = emptyMap(),
            variables: Map<String, String> = emptyMap(),
            packageValues: Map<String, String> = emptyMap(),
        ): McpServerConfig {
            npmPackage?.let { pack ->
                val command = requireNotNull(pack.command(packageValues)) { "MCP package requires valid arguments" }
                val environment = requireNotNull(pack.environment(packageValues)) { "MCP package requires valid environment values" }
                return McpServerConfig(
                    id = id, name = title, transportType = McpTransportType.STDIO, command = command,
                    environment = environment, enabled = false,
                )
            }
            val bearer = token.trim()
            if (auth == Auth.TOKEN) require(bearer.length in 1..4096 && bearer.all { it in '!'..'~' })
            val endpoint = requireNotNull(resolvedUrl(variables)) { "MCP address requires valid values" }
            val resolved = headers.associate { field ->
                val value = values[field.name] ?: field.suggestedValue
                require(field.accepts(value)) { "MCP request header requires a valid value" }
                field.name to value
            }.filterValues(String::isNotEmpty)
            return McpServerConfig(
                id = connectionId(endpoint),
                name = title,
                transportType = transport,
                url = endpoint,
                headers = resolved,
                authToken = if (auth == Auth.TOKEN) bearer else "",
                enabled = auth.connectOnAdd,
            )
        }
    }

    val featured = listOf(
        featured("com.deepwiki/mcp", "DeepWiki", "https://mcp.deepwiki.com/mcp", Auth.NONE, R.string.mcp_market_deepwiki),
        featured("com.github/mcp-readonly", "GitHub", "https://api.githubcopilot.com/mcp/x/all/readonly", Auth.TOKEN, R.string.mcp_market_github),
        featured("com.notion/mcp", "Notion", "https://mcp.notion.com/mcp", Auth.OAUTH, R.string.mcp_market_notion),
    )

    private fun featured(name: String, title: String, url: String, auth: Auth, @StringRes summary: Int): Entry = Entry(
        serverName = name,
        title = title,
        description = "",
        version = "",
        transport = McpTransportType.STREAMABLE_HTTP,
        url = url,
        auth = auth,
        summaryRes = summary,
    )

    suspend fun load(query: String, cursor: String?): Page = withContext(Dispatchers.IO) {
        val url = endpoint.newBuilder().addQueryParameter("version", "latest").addQueryParameter("limit", "30")
        if (query.isNotBlank()) url.addQueryParameter("search", query)
        if (cursor != null) url.addQueryParameter("cursor", cursor)
        val request = Request.Builder().url(url.build()).header("Accept", "application/json").build()
        client.newCall(request).execute().use { response ->
            check(response.isSuccessful) { "MCP registry HTTP ${response.code}" }
            val source = checkNotNull(response.body).source()
            check(!source.request(MAX_RESPONSE_BYTES + 1)) { "MCP registry response exceeds limit" }
            parse(source.readUtf8())
        }
    }

    fun parse(json: String): Page {
        val root = AppJson.parseToJsonElement(json) as? JsonObject ?: error("Invalid MCP registry response")
        val rows = root["servers"] as? JsonArray ?: error("Missing MCP registry results")
        val entries = rows.flatMap { element ->
            val row = element as? JsonObject ?: return@flatMap emptyList()
            val official = (row["_meta"] as? JsonObject)?.get(OFFICIAL) as? JsonObject
            if (official?.text("status") != "active") return@flatMap emptyList()
            val server = row["server"] as? JsonObject ?: return@flatMap emptyList()
            val name = server.text("name").takeIf { it.isNotBlank() } ?: return@flatMap emptyList()
            val title = server.text("title").ifBlank { name }
            val remotes = (server["remotes"] as? JsonArray).orEmpty().mapNotNull { element ->
                val remote = element as? JsonObject ?: return@mapNotNull null
                val transport = when (remote.text("type")) {
                    "streamable-http" -> McpTransportType.STREAMABLE_HTTP
                    "sse" -> McpTransportType.SSE
                    else -> return@mapNotNull null // Local executables and unknown transports need manual setup.
                }
                val rawUrl = remote.text("url").trim()
                val addressTemplate = if ('{' in rawUrl || '}' in rawUrl) {
                    val variables = remote["variables"] as? JsonObject ?: return@mapNotNull null
                    McpMarketUrlTemplate.parse(rawUrl, variables) ?: return@mapNotNull null
                } else {
                    null
                }
                val url = if (addressTemplate != null) rawUrl else rawUrl.toHttpUrlOrNull()?.takeIf(::isMarketAddress)
                    ?.toString() ?: return@mapNotNull null
                val fields = parseHeaderFields(remote) ?: return@mapNotNull null
                val auth = if (fields.isEmpty()) Auth.REGISTRY else Auth.HEADERS
                Entry(
                    name, title, server.text("description"), server.text("version"), transport, url, auth,
                    headers = fields, addressTemplate = addressTemplate,
                )
            }
            val packages = (server["packages"] as? JsonArray).orEmpty().mapNotNull { element ->
                val pack = (element as? JsonObject)?.let { McpMarketNpmPackage.parse(it) } ?: return@mapNotNull null
                Entry(
                    name, title, server.text("description"), pack.version, McpTransportType.STDIO, url = "",
                    auth = if (pack.needsEnvironment) Auth.ENVIRONMENT else Auth.NONE,
                    npmPackage = pack,
                )
            }
            remotes + packages
        }.distinctBy(Entry::id)
        val cursor = (root["metadata"] as? JsonObject)?.text("nextCursor")?.takeIf { it.isNotBlank() && it.length <= 512 }
        return Page(entries, cursor)
    }

    private fun parseHeaderFields(remote: JsonObject): List<HeaderField>? {
        val raw = remote["headers"] ?: return emptyList()
        val fields = raw as? JsonArray ?: return null
        if (fields.size > 16) return null
        val names = mutableSetOf<String>()
        return fields.mapNotNull { element ->
            val field = element as? JsonObject ?: return null
            val name = field.text("name")
            val key = name.lowercase()
            val required = field.flag("isRequired")
            if (!HEADER_NAME.matches(name) || key in TRANSPORT_HEADERS) {
                if (required) return null
                return@mapNotNull null
            }
            if (!names.add(key)) return null
            val secret = field.flag("isSecret") || key == "authorization" || key == "cookie"
            val choices = if (secret) emptyList() else (field["choices"] as? JsonArray).orEmpty().mapNotNull {
                (it as? JsonPrimitive)?.takeIf(JsonPrimitive::isString)?.content?.takeIf(::validHeaderValue)
            }.distinct().take(16)
            val default = field.text("default").takeIf { value ->
                !secret && validHeaderValue(value) && (choices.isEmpty() || value in choices)
            }.orEmpty()
            HeaderField(name, field.text("description").take(300), required, secret, default, choices)
        }
    }

    private fun validHeaderValue(value: String): Boolean = value.isNotBlank() && value.length <= 4096 && value.all { it in ' '..'~' }

    private fun JsonObject.flag(key: String): Boolean =
        (get(key) as? JsonPrimitive)?.takeUnless(JsonPrimitive::isString)?.booleanOrNull == true

    private val HEADER_NAME = Regex("[!#$%&'*+.^_\\x60|~0-9A-Za-z-]{1,100}")
    private val TRANSPORT_HEADERS = setOf(
        "accept", "connection", "content-length", "content-type", "host", "keep-alive", "last-event-id",
        "mcp-protocol-version", "mcp-session-id", "origin", "proxy-authorization", "proxy-connection", "te", "trailer",
        "transfer-encoding", "upgrade",
    )

    private fun JsonObject.text(key: String): String =
        (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content.orEmpty()
}
