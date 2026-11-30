package io.zer0.muse.data.card

import io.zer0.common.AppJson
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

internal enum class CardTemplate(val toolName: String) {
    COMPARISON("comparison"),
    CHECKLIST("checklist");

    // The marker travels through the same chat and Spaces storage as an HTML card.
    val marker: String get() = """<div data-muse-template="$toolName-v1"></div>"""

    companion object {
        fun fromName(name: String?): CardTemplate? = entries.firstOrNull { it.toolName == name }

        fun fromMarker(code: String): CardTemplate? = entries.firstOrNull { it.marker == code }
    }
}

@ConsistentCopyVisibility
internal data class StructuredCard private constructor(
    val title: String,
    val data: JsonObject,
    val itemIds: Set<String>,
) {
    fun boundData(template: CardTemplate): String =
        JsonObject(data + (TEMPLATE_FIELD to JsonPrimitive(template.toolName))).toString()

    companion object {
        private const val MAX_JSON_CHARS = 64_000
        private const val TEMPLATE_FIELD = "_museCardTemplate"
        private val itemId = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,63}")

        fun isItemId(id: String): Boolean = itemId.matches(id)

        fun fromBinding(raw: String?): Pair<CardTemplate, String>? {
            if (raw == null || !raw.contains(TEMPLATE_FIELD)) return null
            val obj = parseObject(raw) ?: return null
            val template = CardTemplate.fromName(obj.text(TEMPLATE_FIELD)) ?: return null
            val title = obj.text("title", 120) ?: return null
            return template to title
        }

        fun supportedData(template: CardTemplate, raw: String?, fallbackTitle: String? = null): StructuredCard? {
            val obj = parseObject(raw) ?: return null
            val title = (fallbackTitle ?: obj.text("title"))?.trim()?.takeIf { it.isNotEmpty() && it.length <= 120 }
                ?: return null
            val fields = linkedMapOf<String, JsonElement>("title" to JsonPrimitive(title))
            val summary = obj.optionalText("summary", 500) ?: return null
            if (summary.isNotEmpty()) fields["summary"] = JsonPrimitive(summary)
            val ids = linkedSetOf<String>()
            when (template) {
                CardTemplate.COMPARISON -> {
                    val options = obj.array("options", 2..4)?.map { it.text(80) ?: return null } ?: return null
                    fields["options"] = JsonArray(options.map(::JsonPrimitive))
                    val rows = obj.array("rows", 1..12)?.map { entry ->
                        val row = entry as? JsonObject ?: return null
                        val label = row.text("label", 80) ?: return null
                        val values = row.array("values", options.size..options.size)
                            ?.map { it.text(250) ?: return null } ?: return null
                        JsonObject(mapOf("label" to JsonPrimitive(label), "values" to JsonArray(values.map(::JsonPrimitive))))
                    } ?: return null
                    fields["rows"] = JsonArray(rows)
                }
                CardTemplate.CHECKLIST -> {
                    val items = obj.array("items", 1..50)?.map { entry ->
                        val item = entry as? JsonObject ?: return null
                        val id = item.text("id") ?: return null
                        if (!isItemId(id) || !ids.add(id)) return null
                        val label = item.text("label", 160) ?: return null
                        val detail = item.optionalText("detail", 300) ?: return null
                        val values = linkedMapOf("id" to JsonPrimitive(id), "label" to JsonPrimitive(label))
                        if (detail.isNotEmpty()) values["detail"] = JsonPrimitive(detail)
                        JsonObject(values)
                    } ?: return null
                    fields["items"] = JsonArray(items)
                }
            }
            return StructuredCard(title, JsonObject(fields), ids)
        }

        private fun parseObject(raw: String?): JsonObject? {
            if (raw.isNullOrBlank() || raw.length > MAX_JSON_CHARS) return null
            return runCatching { AppJson.parseToJsonElement(raw) as? JsonObject }.getOrNull()
        }

        private fun JsonObject.array(key: String, size: IntRange): JsonArray? =
            (get(key) as? JsonArray)?.takeIf { it.size in size }

        private fun JsonObject.text(key: String, limit: Int = Int.MAX_VALUE): String? = get(key).text(limit)

        private fun JsonObject.optionalText(key: String, limit: Int): String? =
            if (key !in this) "" else (get(key) as? JsonPrimitive)?.takeIf { it.isString }
                ?.content?.trim()?.takeIf { it.length <= limit }

        private fun JsonElement?.text(limit: Int): String? =
            (this as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()
                ?.takeIf { it.isNotEmpty() && it.length <= limit }
    }
}
