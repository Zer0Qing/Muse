package io.zer0.muse.data.artifact

import io.zer0.common.AppJson
import io.zer0.common.Logger
import io.zer0.muse.workspace.WorkspaceMount
import io.zer0.muse.workspace.WorkspacePathParser
import kotlinx.serialization.Serializable

internal const val WORKSPACE_FILE_ARTIFACT_TYPE = "workspace_file"

@Serializable
internal data class WorkspaceFileArtifact(
    val path: String,
    val fileName: String,
    val mimeType: String,
    val sizeBytes: Long,
    val pendingMove: WorkspaceArtifactMove? = null,
    val contentSha256: String? = null,
) {
    fun encode(): String = AppJson.encodeToString(serializer(), this)

    val recoverySha256: String? get() = contentSha256 ?: pendingMove?.sha256

    fun afterMove(mountId: String, from: String, to: String, includesChildren: Boolean): WorkspaceFileArtifact? {
        val explicitMount = path.substringBefore(WorkspacePathParser.PREFIX_SEPARATOR, "").takeIf { WorkspaceMount.isValidId(it) }
        val parsed = WorkspacePathParser.parse(path, setOfNotNull(mountId, WorkspacePathParser.DEFAULT_MOUNT_ID, explicitMount))
        if ((parsed.mountId ?: WorkspacePathParser.DEFAULT_MOUNT_ID) != mountId) return null
        if (WorkspacePathParser.hasParentSegment(parsed.relative)) return null
        val next = when {
            parsed.relative == from -> to
            includesChildren && parsed.relative.startsWith("$from/") -> to + parsed.relative.removePrefix(from)
            else -> return null
        }
        val display = if (mountId == WorkspacePathParser.DEFAULT_MOUNT_ID) next else WorkspacePathParser.format(mountId, next)
        return copy(path = display, fileName = next.substringAfterLast('/'))
    }

    companion object {
        fun decode(encoded: String): WorkspaceFileArtifact? =
            runCatching { AppJson.decodeFromString(serializer(), encoded) }
                .onFailure { Logger.w("WorkspaceFileArtifact", "无法读取产物文件引用: ${it.javaClass.simpleName}") }
                .getOrNull()
    }
}

@Serializable
internal data class WorkspaceArtifactMove(
    val sourceRoot: String,
    val destinationRoot: String,
    val destinationPath: String,
    val mountIdentity: String,
    val sha256: String?,
)
