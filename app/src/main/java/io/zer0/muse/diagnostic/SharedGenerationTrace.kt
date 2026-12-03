package io.zer0.muse.diagnostic

import io.zer0.ai.core.ProviderType
import io.zer0.common.AppJson
import io.zer0.common.Logger
import kotlinx.serialization.Serializable

@Serializable
internal data class SharedGenerationTrace(
    val providerType: ProviderType?,
    val outcome: String,
    val elapsedMs: Long,
    val ttftMs: Long?,
    val contentChars: Int,
    val reasoningChars: Int,
    val toolCallCount: Int,
    val round: Int,
    val uiFlushCount: Int,
    val streamEndKind: String,
    val finishReason: String,
    val compressionTriggered: Boolean,
) {
    companion object {
        private val outcomes = setOf("completed", "failed", "cancelled", "context_overflow", "prompt_unavailable")
        private val streamEnds = setOf("", "done", "closed_no_finish", "failure", "fallback")
        private val finishReasons = setOf("", "stop", "length", "tool_calls", "content_filter", "end_turn", "max_tokens", "tool_use")
        private const val MAX_RECORD_CHARS = 8_192

        internal fun from(record: GenerationTrace.TraceRecord): SharedGenerationTrace = SharedGenerationTrace(
            providerType = ProviderType.entries.firstOrNull { it.name == record.providerType },
            outcome = if (record.outcome in outcomes) record.outcome else "other",
            elapsedMs = record.elapsedMs.coerceAtLeast(0),
            ttftMs = record.ttftMs.takeIf { it >= 0 },
            contentChars = record.contentChars,
            reasoningChars = record.reasoningChars,
            toolCallCount = record.toolCallCount,
            round = record.round,
            uiFlushCount = record.uiFlushCount,
            streamEndKind = if (record.streamEndKind in streamEnds) record.streamEndKind else "other",
            finishReason = if (record.finishReason in finishReasons) record.finishReason else "other",
            compressionTriggered = record.compressionTriggered,
        )

        internal fun recent(): List<SharedGenerationTrace> {
            val disk = GenerationTrace.traceFileOrNull()?.let { file ->
                runCatching {
                    val recent = ArrayDeque<SharedGenerationTrace>(GenerationTrace.RING_CAPACITY)
                    file.useLines { lines ->
                        lines.filter { it.length <= MAX_RECORD_CHARS }.forEach { line ->
                            // 文件滚动可能从一行中间截断，跳过解析失败的记录。
                            val record = runCatching {
                                AppJson.decodeFromString(GenerationTrace.TraceRecord.serializer(), line)
                            }.getOrNull() ?: return@forEach
                            if (recent.size == GenerationTrace.RING_CAPACITY) recent.removeFirst()
                            recent.addLast(from(record))
                        }
                    }
                    recent.toList()
                }.onFailure {
                    Logger.w("DiagnosticExporter", "Could not read generation metrics")
                }.getOrNull()
            }.orEmpty()
            return disk.ifEmpty { GenerationTrace.snapshot().map(::from) }
        }
    }
}
