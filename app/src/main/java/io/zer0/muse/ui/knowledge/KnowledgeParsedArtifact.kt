package io.zer0.muse.ui.knowledge

import io.zer0.common.AppJson
import io.zer0.common.Logger
import io.zer0.muse.data.knowledge.KnowledgeDocEntity
import io.zer0.muse.knowledge.ingest.ParseCoverage
import io.zer0.muse.knowledge.ingest.ParsedBlock
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

/** 不可变解析工件 — 只由一次解析产出,后续编辑不得改写其定位与文本。 */
@Serializable
data class ParsedBlockArtifact(
    val schema: Int = 1,
    val docId: String,
    val revisionId: String,
    val contentHash: String,
    val coverage: ParseCoverage,
    val blocks: List<ParsedBlock>,
    /** 用户编辑过文档正文后置位;定位仍可解释,但不再作为当前正文的重建真源。 */
    val staleAfterEdit: Boolean = false,
)

internal object KnowledgeParsedArtifact {
    const val META_ARTIFACT = "parsedArtifact"
    private const val MAX_ARTIFACT_BYTES = 128 * 1024

    /** 源码中实际段落序号从 1 起;旧解析器给出的 0 表示未知,归一到 1 才与 chunk 定位合同一致。 */
    fun locator(block: ParsedBlock): String = buildString {
        if (block.page > 0) append('p').append(block.page)
        append('s').append(block.section.coerceAtLeast(1))
    }

    fun of(
        docId: String,
        revisionId: String,
        coverage: ParseCoverage,
        blocks: List<ParsedBlock>,
    ): ParsedBlockArtifact {
        val canonicalBlocks = blocks.map { block ->
            block.copy(
                page = block.page.coerceAtLeast(0),
                section = block.section.coerceAtLeast(1),
            )
        }
        return ParsedBlockArtifact(
            docId = docId,
            revisionId = revisionId,
            contentHash = hashOf(joinedText(canonicalBlocks)),
            coverage = coverage,
            blocks = canonicalBlocks,
        )
    }

    /**
     * 把工件写入文档 metadata_json;既有 folderPath/coverage 等键保留。
     * 工件按 JSON 对象写入,便于按字段重读与核对绑定。
     */
    fun attach(metadataJson: String, artifact: ParsedBlockArtifact): String {
        val existing = runCatching {
            AppJson.parseToJsonElement(metadataJson).jsonObject
        }.getOrDefault(JsonObject(emptyMap()))
        val encoded = runCatching {
            AppJson.encodeToJsonElement(ParsedBlockArtifact.serializer(), artifact).jsonObject
        }.getOrElse { e ->
            throw IllegalStateException("Could not serialize parsed artifact (doc=${artifact.docId})", e)
        }
        // 元数据和预览来自同一条数据库记录。大文档继续走原文件重建路径。
        val merged = AppJson.encodeToString(JsonObject(existing + (META_ARTIFACT to encoded)))
        return if (merged.toByteArray(Charsets.UTF_8).size <= MAX_ARTIFACT_BYTES) merged else metadataJson
    }

    /** 重新打开文档时读取工件;旧文档没有该键时返回 null,不改变既有路径行为。 */
    fun read(metadataJson: String): ParsedBlockArtifact? {
        val encoded = runCatching {
            AppJson.parseToJsonElement(metadataJson).jsonObject[META_ARTIFACT]?.jsonObject
        }.getOrNull()
        if (encoded == null) {
            if (metadataJson.contains(META_ARTIFACT)) {
                Logger.w("KnowledgeParsedArtifact", "解析工件字段损坏,按旧文档处理")
            }
            return null
        }
        return runCatching {
            Json.decodeFromJsonElement(ParsedBlockArtifact.serializer(), encoded)
        }.getOrElse { e ->
            Logger.w("KnowledgeParsedArtifact", "解析工件反序列化失败,按旧文档处理: ${e.message}", e)
            null
        }
    }

    /**
     * 重读校验:文档 id、解析正文 hash 与当前文档 hash 必须一致,工件自身的 hash 也必须自洽;
     * 任一项不符说明工件不属于当前文档,不能把定位当真值使用。
     */
    fun matchesDocument(artifact: ParsedBlockArtifact, document: KnowledgeDocEntity): Boolean =
        !artifact.staleAfterEdit && artifact.docId == document.id &&
            artifact.contentHash == document.contentHash &&
            artifact.contentHash == hashOf(joinedText(artifact.blocks)) &&
            artifact.blocks.isNotEmpty()

    fun joinedText(blocks: List<ParsedBlock>): String = blocks.joinToString("\n") { it.text }.trim()

    /** 编辑正文时把已有工件标记为过期;定位仍留在元数据中用于解释旧证据。 */
    fun markStale(metadataJson: String): String {
        val artifact = read(metadataJson) ?: return metadataJson
        if (artifact.staleAfterEdit) return metadataJson
        return attach(metadataJson, artifact.copy(staleAfterEdit = true))
    }

    fun hashOf(text: String): String = io.zer0.muse.knowledge.storage.KnowledgeContentStore.hashOf(text.toByteArray(Charsets.UTF_8))
}
