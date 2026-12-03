package io.zer0.muse.web.a2a

import io.zer0.common.ProcessWriteGate
import io.zer0.muse.data.agentbot.AgentBotRepository
import io.zer0.muse.data.agentbot.RoutineWorkflowShareSource
import io.zer0.muse.data.agentbot.verifiedWorkflowArtifactMime
import io.zer0.muse.tools.ToolDataPrivacy
import io.zer0.muse.workspace.WorkspaceManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import java.util.Base64

@Serializable
internal data class WorkflowResultRequest(val runId: String, val fileName: String? = null, val acceptedOutputModes: Set<String> = emptySet()) {
    fun accepts(mediaType: String): Boolean = acceptedOutputModes.isEmpty() || mediaType.lowercase() in acceptedOutputModes
}

@Serializable
internal data class SharedWorkflowResult(val name: String, val text: String = "", val file: SharedWorkflowFile? = null) {
    val mediaType: String get() = file?.mimeType ?: "text/plain"
    fun isAvailable(): Boolean = file?.let { text.isEmpty() && it.isAvailable() }
        ?: (text.isNotBlank() && text.length <= MAX_SHARED_RESULT_CHARS)

    fun toArtifact(): A2aArtifact {
        val part = file?.let { A2aPart(kind = "file", file = A2aFilePart(name, it.mimeType, it.base64)) } ?: A2aPart(text = text)
        return A2aArtifact(name = name, parts = listOf(part))
    }
}

@Serializable
internal data class SharedWorkflowFile(val mimeType: String, val sizeBytes: Int, val base64: String) {
    fun isAvailable(): Boolean = sizeBytes in 1..MAX_SHARED_RESULT_FILE_BYTES && base64.length == (sizeBytes + 2) / 3 * 4
}

internal data class WorkflowResultPreview(val result: SharedWorkflowResult, val source: RoutineWorkflowShareSource)

internal enum class WorkflowShareDecision { SHARED, CHANGED, UNAVAILABLE }

internal class A2aWorkflowResultResolver(
    private val repository: AgentBotRepository,
    private val workspace: WorkspaceManager,
) {
    suspend fun preview(request: WorkflowResultRequest): WorkflowResultPreview? {
        val generation = ProcessWriteGate.generation
        if (ProcessWriteGate.restoring) return null
        val source = repository.readRoutineWorkflowShareSource(request.runId, request.fileName) ?: return null
        val result = when (source) {
            is RoutineWorkflowShareSource.Summary -> SharedWorkflowResult("workflow result", ToolDataPrivacy.redactText(source.text))
            is RoutineWorkflowShareSource.File -> {
                val scope = workspace.sessionMountIds(source.sessionId)
                val snapshot = if (source.generatedFile) {
                    val bytes = workspace.readGeneratedFile(source.targetRef, scope)
                        ?.takeIf { it.size in 1..MAX_SHARED_RESULT_FILE_BYTES } ?: return null
                    withContext(Dispatchers.Default) {
                        val mime = verifiedWorkflowArtifactMime(source, bytes)?.takeIf(request::accepts)
                            ?: return@withContext null
                        SharedWorkflowResult(
                            source.fileName,
                            file = SharedWorkflowFile(mime, bytes.size, Base64.getEncoder().encodeToString(bytes)),
                        )
                    } ?: return null
                } else {
                    val text = workspace.readTextSnapshot(source.targetRef, MAX_SHARED_RESULT_CHARS, scope) ?: return null
                    SharedWorkflowResult(source.fileName, ToolDataPrivacy.redactText(text))
                }
                if (workspace.sessionMountIds(source.sessionId) != scope) return null
                snapshot
            }
        }
        if (!result.isAvailable() || !request.accepts(result.mediaType)) return null
        if (repository.readRoutineWorkflowShareSource(request.runId, request.fileName) != source) return null
        if (ProcessWriteGate.restoring || ProcessWriteGate.generation != generation) return null
        return WorkflowResultPreview(result, source)
    }
}

internal const val MAX_SHARED_RESULT_CHARS = 8_000
internal const val MAX_SHARED_RESULT_FILE_BYTES = 10 * 1024 * 1024
