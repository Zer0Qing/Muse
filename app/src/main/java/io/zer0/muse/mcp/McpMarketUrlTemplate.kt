package io.zer0.muse.mcp

import io.zer0.common.Logger
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

internal class McpMarketUrlTemplate private constructor(
    private val address: HttpUrl,
    private val bindings: List<Binding>,
    private val fixedDomain: String?,
) {
    data class Variable(
        val name: String,
        val description: String,
        val required: Boolean,
        val hostLabel: Boolean,
        val suggestedValue: String,
        val choices: List<String>,
    ) {
        fun accepts(value: String): Boolean = acceptsValue(value, required, hostLabel) &&
            (value.isEmpty() || choices.isEmpty() || value in choices)
    }

    private data class Binding(val marker: String, val variable: Variable)

    val variables: List<Variable> = bindings.map(Binding::variable)

    fun resolve(values: Map<String, String>): String? {
        val substitutions = bindings.associate { (marker, variable) ->
            val value = values[variable.name] ?: variable.suggestedValue
            if (!variable.accepts(value)) return null
            marker to value
        }
        val encoded = substitutions.mapValues { (_, value) -> encodeComponent(value) }
        val host = markerPattern.replace(address.host) { substitutions.getValue(it.value) }
        if (host != address.host && host.trimEnd('.').split('.').any { !dnsLabel.matches(it) }) return null
        val path = markerPattern.replace(address.encodedPath) { encoded.getValue(it.value) }
        val query = address.encodedQuery?.let { markerPattern.replace(it) { match -> encoded.getValue(match.value) } }
        // The URL parser can normalize dot segments. Reject inputs that would change the displayed path.
        val resolved = runCatching { address.newBuilder().host(host).encodedPath(path).encodedQuery(query).build() }.getOrNull()
        return resolved?.takeIf {
            it.encodedPath == path && it.encodedQuery == query && (fixedDomain == null || privateDomain(it) == fixedDomain)
        }
            ?.toString()?.takeIf { it.length <= 4096 }
    }

    companion object {
        const val MAX_VALUE_LENGTH = 256
        private const val MARKER_PREFIX = "museurlvariable"
        private val markerPattern = Regex("${MARKER_PREFIX}[0-7]end")
        private val token = Regex("\\{([a-zA-Z0-9_-]{1,64})\\}")
        private val dnsLabel = Regex("[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?")

        fun parse(raw: String, fields: JsonObject): McpMarketUrlTemplate? {
            if (raw.length > 2048 || raw.contains(MARKER_PREFIX, ignoreCase = true) || raw.any(Char::isISOControl)) return null
            val tokens = token.findAll(raw).toList()
            val names = tokens.map { it.groupValues[1] }.distinct()
            if (names.size !in 1..8 || tokens.size > 24) return null
            val markers = names.withIndex().associate { (index, name) -> name to "$MARKER_PREFIX${index}end" }
            val placeholderAddress = token.replace(raw) { markers.getValue(it.groupValues[1]) }
            if ('{' in placeholderAddress || '}' in placeholderAddress) return null
            val address = placeholderAddress.toHttpUrlOrNull()?.takeIf(::isMarketAddress) ?: return null
            val canonical = address.toString()
            if (markerPattern.findAll(canonical).any { it.value !in markers.values }) return null
            val domain = if (markerPattern.containsMatchIn(address.host)) {
                privateDomain(address)?.takeUnless { it.contains(MARKER_PREFIX) } ?: return null
            } else {
                null
            }
            val bindings = markers.map { (name, marker) ->
                val occurrences = tokens.count { it.groupValues[1] == name }
                if (canonical.split(marker).size - 1 != occurrences) return null
                val field = fields[name] as? JsonObject ?: return null
                if (field.flag("isSecret")) return null
                val inHost = address.host.contains(marker)
                val required = inHost || field.flag("isRequired")
                val choices = (field["choices"] as? JsonArray).orEmpty().mapNotNull { item ->
                    (item as? JsonPrimitive)?.takeIf(JsonPrimitive::isString)?.content
                        ?.takeIf { it.isNotEmpty() && acceptsValue(it, required, inHost) }
                }.distinct().take(32)
                val default = field.text("default").takeIf {
                    acceptsValue(it, required, inHost) && (choices.isEmpty() || it in choices)
                }.orEmpty()
                Binding(marker, Variable(name, field.text("description").take(300), required, inHost, default, choices))
            }
            return McpMarketUrlTemplate(address, bindings, domain)
        }

        private fun privateDomain(address: HttpUrl): String? = runCatching {
            address.topPrivateDomain()
        }.onFailure { error ->
            Logger.w("McpMarket", "Could not verify address template domain: ${error.javaClass.simpleName}")
        }.getOrNull()

        private fun acceptsValue(value: String, required: Boolean, hostLabel: Boolean): Boolean = when {
            value.isEmpty() -> !required
            hostLabel -> dnsLabel.matches(value)
            else -> value.length <= MAX_VALUE_LENGTH && value.isNotBlank() && value.none(Char::isISOControl)
        }

        private fun encodeComponent(value: String): String = buildString {
            val hex = "0123456789ABCDEF"
            for (byte in value.encodeToByteArray()) {
                val code = byte.toInt() and 0xff
                val ch = code.toChar()
                if (ch in 'A'..'Z' || ch in 'a'..'z' || ch in '0'..'9' || ch in "-._~") {
                    append(ch)
                } else {
                    append('%').append(hex[code ushr 4]).append(hex[code and 0x0f])
                }
            }
        }

        private fun JsonObject.flag(key: String): Boolean =
            (get(key) as? JsonPrimitive)?.takeUnless(JsonPrimitive::isString)?.booleanOrNull == true

        private fun JsonObject.text(key: String): String =
            (get(key) as? JsonPrimitive)?.takeIf(JsonPrimitive::isString)?.content.orEmpty()
    }
}

internal fun isMarketAddress(url: HttpUrl): Boolean =
    url.isHttps && url.username.isEmpty() && url.password.isEmpty() && url.fragment == null
