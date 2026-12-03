package io.zer0.muse.data.agentbot

import io.zer0.common.Hashing
import io.zer0.muse.data.artifact.WorkspaceDocumentFormat
import io.zer0.muse.data.media.ReviewedMediaFormat
import io.zer0.muse.tools.ToolDataPrivacy

internal fun workflowArtifactMime(fileName: String): String? =
    WorkspaceDocumentFormat.fromPath(fileName)?.mimeType ?: ReviewedMediaFormat.fromFileName(fileName)?.mimeType

internal fun verifiedWorkflowArtifactMime(source: RoutineWorkflowShareSource.File, bytes: ByteArray): String? {
    if (!source.generatedFile || bytes.isEmpty() || ToolDataPrivacy.redactText(source.fileName) != source.fileName ||
        Hashing.sha256Hex(bytes) != source.contentHash
    ) return null
    WorkspaceDocumentFormat.fromPath(source.fileName)?.let { return it.mimeType }
    return ReviewedMediaFormat.fromFileName(source.fileName)?.takeIf { it.matches(bytes) }?.mimeType
}
