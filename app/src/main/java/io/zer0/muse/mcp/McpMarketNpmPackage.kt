package io.zer0.muse.mcp

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

internal class McpMarketNpmPackage private constructor(
    val identifier: String,
    val version: String,
    private val arguments: List<Binding>,
    private val environment: List<Binding>,
) {
    val spec = "$identifier@$version"
    val fields = (arguments + environment).flatMap { it.value.fields }
    val needsEnvironment: Boolean get() = environment.isNotEmpty()

    data class Field(
        val id: String,
        val label: String,
        val description: String,
        val required: Boolean,
        val secret: Boolean,
        val repeated: Boolean,
        val suggestedValue: String,
        val choices: List<String>,
        val format: String,
    ) {
        val maxInputLength: Int get() = if (repeated) MAX_COMMAND_BYTES else MAX_VALUE_LENGTH

        fun values(raw: String): List<String>? {
            if (raw.length > maxInputLength) return null
            val values = if (repeated) raw.lineSequence().filter(String::isNotBlank).take(MAX_REPEATED + 1).toList()
            else listOf(raw).filter(String::isNotBlank)
            if ((required && values.isEmpty()) || values.size > MAX_REPEATED) return null
            return values.takeIf { it.all(::acceptsSingle) }
        }

        private fun acceptsSingle(value: String): Boolean = validSingleValue(value) &&
            (choices.isEmpty() || value in choices) && when (format) {
                "boolean" -> value == "true" || value == "false"
                "number" -> value.toDoubleOrNull()?.isFinite() == true
                else -> true
            }
    }

    private sealed interface Value {
        val fields: List<Field>
        fun resolve(inputs: Map<String, String>): List<String>?

        data class Fixed(val content: String) : Value {
            override val fields: List<Field> = emptyList()
            override fun resolve(inputs: Map<String, String>): List<String> = listOf(content)
        }

        data class Editable(val field: Field) : Value {
            override val fields: List<Field> = listOf(field)
            override fun resolve(inputs: Map<String, String>): List<String>? =
                field.values(inputs[field.id] ?: field.suggestedValue)
        }

        data class Template(
            val text: String,
            val substitutions: Map<String, Value>,
            val required: Boolean,
        ) : Value {
            override val fields: List<Field> = substitutions.values.flatMap(Value::fields)

            override fun resolve(inputs: Map<String, String>): List<String>? {
                val parts = substitutions.mapValues { (_, source) -> source.resolve(inputs) ?: return null }
                val times = parts.values.maxOf { it.size }
                if (times == 0) return if (required) null else emptyList()
                if (parts.values.any { it.size > 1 && it.size != times }) return null
                return List(times) { index ->
                    val expanded = StringBuilder()
                    var start = 0
                    for (match in variableToken.findAll(text)) {
                        val values = parts[match.groupValues[1]]
                        val replacement = when (values?.size) {
                            null -> match.value
                            0 -> ""
                            1 -> values.first()
                            else -> values[index]
                        }
                        if (expanded.length + (match.range.first - start) + replacement.length > MAX_VALUE_LENGTH) return null
                        expanded.append(text, start, match.range.first).append(replacement)
                        start = match.range.last + 1
                    }
                    if (expanded.length + (text.length - start) > MAX_VALUE_LENGTH) return null
                    expanded.append(text, start, text.length).toString()
                }
            }
        }
    }

    private data class Binding(val name: String?, val value: Value)

    fun command(inputs: Map<String, String>): String? {
        val argv = mutableListOf("--yes", "--registry=$PUBLIC_REGISTRY", "--", spec)
        for (argument in arguments) {
            val values = argument.value.resolve(inputs) ?: return null
            val name = argument.name
            for (value in values) {
                when {
                    name == null -> argv += value
                    name.startsWith("--") -> argv += "$name=$value"
                    else -> {
                        argv += name
                        argv += value
                    }
                }
            }
        }
        return McpStdioCommand.join("npx", argv).takeIf { it.encodeToByteArray().size <= MAX_COMMAND_BYTES }
    }

    fun environment(inputs: Map<String, String>): Map<String, String>? = buildMap {
        for (field in environment) {
            val values = field.value.resolve(inputs) ?: return null
            val value = values.singleOrNull() ?: continue
            put(checkNotNull(field.name), value)
        }
    }

    companion object {
        private const val PUBLIC_REGISTRY = "https://registry.npmjs.org"
        private const val MAX_COMMAND_BYTES = 32 * 1024
        private const val MAX_VALUE_LENGTH = 4096
        private const val MAX_REPEATED = 16
        private val packageName = Regex("(?:@[a-z0-9][a-z0-9._-]*/)?[a-z0-9][a-z0-9._-]*")
        private val versionName = Regex("(?:0|[1-9][0-9]*)\\.(?:0|[1-9][0-9]*)\\.(?:0|[1-9][0-9]*)(?:-[0-9A-Za-z-]+(?:\\.[0-9A-Za-z-]+)*)?(?:\\+[0-9A-Za-z-]+(?:\\.[0-9A-Za-z-]+)*)?")
        private val flagName = Regex("--?[A-Za-z0-9][A-Za-z0-9_-]{0,63}")
        private val variableToken = Regex("\\{([A-Za-z0-9_.-]{1,64})\\}")

        fun parse(raw: JsonObject): McpMarketNpmPackage? {
            if (raw.text("registryType") != "npm" || (raw["transport"] as? JsonObject)?.text("type") != "stdio") return null
            if (raw.text("runtimeHint") !in setOf("", "npx") || !raw.emptyListField("runtimeArguments")) return null
            // A publisher checksum requires comparing the downloaded archive before execution.
            if (raw["fileSha256"] != null && raw["fileSha256"] != JsonNull) return null
            val registry = raw.text("registryBaseUrl")
            if (registry.isNotEmpty() && registry.toHttpUrlOrNull()?.toString() != "$PUBLIC_REGISTRY/") return null
            val name = raw.text("identifier")
            val version = raw.text("version")
            if (name.length > 214 || !packageName.matches(name) || version.length > 128 || !versionName.matches(version)) return null
            val args = raw.readFields("packageArguments") { index, row -> parseArgument(row, index) } ?: return null
            val env = raw.readFields("environmentVariables") { _, row -> parseEnvironment(row) } ?: return null
            if (env.distinctBy(Binding::name).size != env.size) return null
            return McpMarketNpmPackage(name, version, args, env)
        }

        private fun parseArgument(row: JsonObject, index: Int): Binding? {
            val flag = when (row.text("type")) {
                "named" -> row.text("name").takeIf(flagName::matches) ?: return null
                "positional" -> null
                else -> return null
            }
            val fixed = row["value"] as? JsonPrimitive
            if (flag == null && row.text("valueHint").isBlank() && fixed?.isString != true) return null
            if (row.flag("isSecret")) return null
            val value = readValue(row, "arg:$index", flag ?: row.text("valueHint").ifBlank { "#${index + 1}" }, allowSecrets = false)
                ?: return null
            return Binding(flag, value)
        }

        private fun parseEnvironment(row: JsonObject): Binding? {
            val name = row.text("name").takeIf { name ->
                isMcpEnvironmentName(name) && !name.startsWith("NPM_CONFIG_", ignoreCase = true) &&
                    name.uppercase() !in RUNTIME_ENVIRONMENT
            } ?: return null
            if (row.flag("isRepeated")) return null
            val value = readValue(row, "env:$name", name, allowSecrets = true) ?: return null
            return Binding(name, value)
        }

        private fun readValue(row: JsonObject, id: String, label: String, allowSecrets: Boolean): Value? {
            val secret = row.flag("isSecret") || allowSecrets && label.isSensitiveName()
            if (secret && !allowSecrets) return null
            val repeated = row.flag("isRepeated")
            val rawVariables = row["variables"] ?: return readInput(row, id, label, secret, repeated)
            val variables = rawVariables as? JsonObject ?: return null
            if (variables.isEmpty()) return readInput(row, id, label, secret, repeated)
            val template = row.string("value") ?: return readInput(row, id, label, secret, repeated)
            if (!validSingleValue(template)) return null
            val names = variableToken.findAll(template).map { it.groupValues[1] }.filter(variables::containsKey).distinct().toList()
            if (names.isEmpty()) return readInput(row, id, label, secret, repeated)
            if (names.size > 16) return null
            val bindings = buildMap {
                for (name in names) {
                    val variable = variables[name] as? JsonObject ?: return null
                    if (variable.containsKey("variables")) return null
                    val sensitive = secret || variable.flag("isSecret") || name.isSensitiveName()
                    if (sensitive && !allowSecrets) return null
                    val value = readInput(variable, "$id:$name", "$label · $name", sensitive, repeated) ?: return null
                    put(name, value)
                }
            }
            return Value.Template(template, bindings, row.flag("isRequired"))
        }

        private fun readInput(row: JsonObject, id: String, label: String, secret: Boolean, repeated: Boolean): Value? {
            val fixed = row.string("value")
            if (!secret && fixed != null) return fixed.takeIf(::validSingleValue)?.let { Value.Fixed(it) }
            val choices = if (secret) emptyList() else (row["choices"] as? JsonArray).orEmpty().mapNotNull {
                (it as? JsonPrimitive)?.takeIf(JsonPrimitive::isString)?.content?.takeIf(::validSingleValue)
            }.distinct().take(32)
            val field = Field(
                id, label, row.text("description").take(300), row.flag("isRequired") || (secret && fixed != null),
                secret, repeated, "", choices, row.text("format"),
            )
            val suggested = if (secret) "" else row.text("default").takeIf { field.values(it) != null }.orEmpty()
            return Value.Editable(field.copy(suggestedValue = suggested))
        }

        private inline fun JsonObject.readFields(key: String, parse: (Int, JsonObject) -> Binding?): List<Binding>? {
            val raw = get(key) ?: return emptyList()
            val rows = raw as? JsonArray ?: return null
            if (rows.size > 24) return null
            return rows.mapIndexed { index, item -> parse(index, item as? JsonObject ?: return null) ?: return null }
        }

        private fun JsonObject.emptyListField(key: String): Boolean = !containsKey(key) || (get(key) as? JsonArray)?.isEmpty() == true
        private fun validSingleValue(value: String): Boolean = value.length <= MAX_VALUE_LENGTH && value.none(Char::isISOControl)

        private val RUNTIME_ENVIRONMENT = setOf(
            "NODE_OPTIONS", "NODE_PATH", "BASH_ENV", "ENV", "SHELL", "NODE_EXTRA_CA_CERTS", "NODE_TLS_REJECT_UNAUTHORIZED",
            "HTTP_PROXY", "HTTPS_PROXY", "ALL_PROXY", "NO_PROXY", "SSL_CERT_FILE", "SSL_CERT_DIR", "GIT_PROXY_COMMAND",
        )
        private val SENSITIVE_ENV_PARTS = setOf("KEY", "TOKEN", "PASSWORD", "SECRET", "CREDENTIALS")
        private fun String.isSensitiveName(): Boolean = uppercase().split('_', '-', '.').any { it in SENSITIVE_ENV_PARTS }

        private fun JsonObject.flag(key: String): Boolean =
            (get(key) as? JsonPrimitive)?.takeUnless(JsonPrimitive::isString)?.booleanOrNull == true

        private fun JsonObject.string(key: String): String? =
            (get(key) as? JsonPrimitive)?.takeIf(JsonPrimitive::isString)?.content

        private fun JsonObject.text(key: String): String = string(key).orEmpty()
    }
}
