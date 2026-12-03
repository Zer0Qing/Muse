package io.zer0.muse.data.plugin

import io.zer0.common.AppJson
import io.zer0.muse.tools.script.ToolDeclaration
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import java.security.MessageDigest

internal object OperitToolPackage {
    @Serializable
    private data class Manifest(
        @SerialName("toolpkg_id") val id: String,
        @SerialName("schema_version") val schemaVersion: Int = 1,
        @SerialName("api_version") val apiVersion: String = "1.0.0",
        @SerialName("display_name") val name: JsonElement? = null,
        val version: String,
        val description: JsonElement? = null,
        val main: String? = null,
        val requires: List<JsonElement> = emptyList(),
        val subpackages: List<Subpackage>,
    )

    @Serializable
    private data class Subpackage(val id: String, val entry: String)

    @Serializable
    private data class Metadata(val tools: List<Tool>)

    @Serializable
    private data class Tool(val name: String, val description: JsonElement? = null, val parameters: List<Parameter>)

    @Serializable
    private data class Parameter(
        val name: String,
        val type: String = "string",
        val description: JsonElement? = null,
        val required: Boolean = false,
    )

    private val idPattern = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,119}")
    private val toolName = Regex("[a-zA-Z_][a-zA-Z0-9_]{0,28}")
    private val metadata = Regex("""/\*\s*METADATA\s*([\s\S]*?)\*/""")
    private val hostDependencies = Regex("""\b(?:require|import|ToolPkg|Tools|toolCall|Java|Packages|getEnv|setEnv|getChatId)\b""")
    private val parameterTypes = setOf("string", "number", "integer", "boolean", "array", "object")

    fun convert(manifestJson: String, files: Map<String, String>): PluginPackageLoader.LoadedPluginPackage {
        val source = AppJson.decodeFromString<Manifest>(manifestJson)
        require(idPattern.matches(source.id)) { "ToolPkg 的包 ID 无效" }
        require(source.schemaVersion == 1 && source.apiVersion == "1.0.0") {
            "当前仅支持 ToolPkg 格式 1 和 API 1.0.0"
        }
        require(source.main.isNullOrBlank() && source.requires.isEmpty()) {
            "此 ToolPkg 需要 Operit 宿主入口或依赖包"
        }
        require(source.subpackages.size in 1..16 && source.subpackages.map { it.id }.toSet().size == source.subpackages.size) {
            "ToolPkg 需要 1 至 16 个 ID 各异的工具子包"
        }

        val tools = mutableListOf<ToolDeclaration>()
        val code = buildString {
            source.subpackages.forEachIndexed { index, subpackage ->
                val script = files[subpackage.entry]
                require(subpackage.entry.endsWith(".js") && script != null) { "缺少 JS 子包：${subpackage.id}" }
                val header = metadata.find(script) ?: error("子包缺少工具声明：${subpackage.id}")
                val implementation = script.removeRange(header.range)
                require(!hostDependencies.containsMatchIn(implementation)) {
                    "子包需要宿主 API 或模块依赖：${subpackage.id}"
                }
                val definitions = AppJson.decodeFromString<Metadata>(header.groupValues[1]).tools
                require(definitions.size in 1..32) { "子包需要 1 至 32 个工具：${subpackage.id}" }
                // Each invocation loads only its own module. Completion is scoped to that invocation.
                appendLine("async function toolpkg_module_$index(name, args) {")
                appendLine("  let value, completed = false;")
                appendLine("  const complete = result => { value = result; completed = true; };")
                appendLine("  const module = {exports: Object.create(null)};")
                appendLine("  (function(module, exports, complete) {")
                appendLine(implementation)
                appendLine("  })(module, module.exports, complete);")
                appendLine("  const fn = Object.hasOwn(module.exports, name) && module.exports[name];")
                appendLine("  if (typeof fn !== 'function') throw new Error('Missing tool export: ' + name);")
                appendLine("  const returned = await fn(args);")
                appendLine("  return completed ? value : returned;")
                appendLine("}")
                for (tool in definitions) {
                    val entry = "toolpkg_call_${tools.size}"
                    tools += declaration(tool, entry)
                    appendLine("function $entry(args) { return toolpkg_module_$index(${JsonPrimitive(tool.name)}, args); }")
                }
            }
        }
        require(tools.map { it.name }.toSet().size == tools.size) { "ToolPkg 包内工具名重复" }
        val hash = MessageDigest.getInstance("SHA-256").digest(source.id.toByteArray())
            .take(8).joinToString("") { "%02x".format(it) }
        return PluginPackageLoader.LoadedPluginPackage(
            manifest = PluginManifest(
                id = "toolpkg-$hash",
                name = text(source.name).ifBlank { source.id },
                version = source.version,
                description = text(source.description),
                runtime = PluginFunctionInvoker.RUNTIME_NODE,
                tools = tools,
            ),
            entryCode = code,
        )
    }

    private fun declaration(tool: Tool, functionName: String): ToolDeclaration {
        require(toolName.matches(tool.name)) { "无效的工具名称：${tool.name}" }
        require(tool.parameters.map { it.name }.toSet().size == tool.parameters.size) { "工具参数名重复：${tool.name}" }
        val required = JsonArray(tool.parameters.filter { it.required }.map { JsonPrimitive(it.name) })
        val properties = buildJsonObject {
            for (parameter in tool.parameters) {
                require(parameter.name.isNotBlank() && parameter.type in parameterTypes) {
                    "工具参数格式不支持：${tool.name}/${parameter.name}"
                }
                put(parameter.name, buildJsonObject {
                    put("type", parameter.type)
                    put("description", text(parameter.description))
                })
            }
        }
        val schema = buildJsonObject {
            put("type", "object")
            put("properties", properties)
            put("required", required)
        }
        return ToolDeclaration(tool.name, text(tool.description), schema.toString(), required.toString(), functionName)
    }

    private fun text(value: JsonElement?): String = when (value) {
        is JsonPrimitive -> value.contentOrNull.orEmpty()
        is JsonObject -> ((value["en"] ?: value["zh"] ?: value.values.firstOrNull()) as? JsonPrimitive)
            ?.contentOrNull.orEmpty()
        is JsonArray, null -> ""
    }
}
