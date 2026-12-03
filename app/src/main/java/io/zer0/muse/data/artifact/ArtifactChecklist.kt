package io.zer0.muse.data.artifact

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

internal const val CHECKLIST_ARTIFACT_TYPE = "checklist"

@Serializable
internal data class ArtifactChecklistItem(val text: String, val checked: Boolean = false) {
    fun markdown(): String {
        val checkbox = if (checked) "[x]" else "[ ]"
        return "- $checkbox $text"
    }
}

@Serializable
internal data class ArtifactChecklistVersion(
    val savedAt: Long,
    val items: List<ArtifactChecklistItem>,
) {
    fun markdown(): String = items.joinToString("\n", transform = ArtifactChecklistItem::markdown)

    fun changesFrom(previous: ArtifactChecklistVersion): ArtifactChecklistChanges {
        fun difference(source: List<ArtifactChecklistItem>, comparison: List<ArtifactChecklistItem>): List<ArtifactChecklistItem> {
            val counts = comparison.groupingBy { it }.eachCount().toMutableMap()
            return source.filter { item ->
                val count = counts[item] ?: 0
                if (count == 0) {
                    true
                } else {
                    counts[item] = count - 1
                    false
                }
            }
        }
        return ArtifactChecklistChanges(
            added = difference(items, previous.items),
            removed = difference(previous.items, items),
        )
    }
}

internal data class ArtifactChecklistChanges(
    val added: List<ArtifactChecklistItem>,
    val removed: List<ArtifactChecklistItem>,
)

@Serializable
internal data class ArtifactChecklist(val versions: List<ArtifactChecklistVersion>) {
    fun encode(): String = Json.encodeToString(serializer(), this)

    companion object {
        private val listItem = Regex("""^\s*(?:[-*+]|[0-9]{1,9}[.)])\s+(.+)$""")
        private val taskItem = Regex("""^\[([ xX])\]\s+(.+)$""")
        private val fence = Regex("""^\s*(\x60{3,}|~{3,})(.*)$""")

        fun decode(content: String): ArtifactChecklist? = try {
            Json.decodeFromString(serializer(), content).takeIf { checklist ->
                checklist.versions.isNotEmpty() && checklist.versions.all { version ->
                    version.items.isNotEmpty() && version.items.all { it.text.isNotBlank() }
                }
            }
        } catch (_: IllegalArgumentException) {
            // The viewer displays a recovery message for malformed or unsupported content.
            null
        }

        fun initialItems(reply: String): List<ArtifactChecklistItem> {
            var openFence: String? = null
            val prose = mutableListOf<String>()
            val listed = mutableListOf<ArtifactChecklistItem>()
            for (line in reply.lineSequence()) {
                val currentFence = openFence
                val fenceMatch = fence.matchEntire(line)
                if (currentFence != null) {
                    if (fenceMatch != null) {
                        val marker = fenceMatch.groupValues[1]
                        if (marker.first() == currentFence.first() && marker.length >= currentFence.length &&
                            fenceMatch.groupValues[2].isBlank()
                        ) {
                            openFence = null
                        }
                    }
                    continue
                }
                if (fenceMatch != null) {
                    openFence = fenceMatch.groupValues[1]
                    continue
                }
                val text = line.trim()
                if (text.isBlank() || text.startsWith("#")) continue
                val item = listItem.matchEntire(line)?.groupValues?.get(1)
                if (item == null) prose += text else listed += parseItem(item)
            }
            return listed.ifEmpty { prose.map { ArtifactChecklistItem(it) } }
        }

        fun editedItems(input: String): List<ArtifactChecklistItem> = input.lineSequence()
            .map(String::trim)
            .filter(String::isNotEmpty)
            .map { line -> parseItem(listItem.matchEntire(line)?.groupValues?.get(1) ?: line) }
            .toList()

        private fun parseItem(text: String): ArtifactChecklistItem {
            val task = taskItem.matchEntire(text.trim())
            return if (task == null) {
                ArtifactChecklistItem(text.trim())
            } else {
                ArtifactChecklistItem(task.groupValues[2].trim(), checked = task.groupValues[1] != " ")
            }
        }
    }
}
