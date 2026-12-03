package io.zer0.muse.data.artifact

import kotlinx.coroutines.flow.Flow

internal fun artifactLibrarySearchPattern(query: String): String {
    if (query.isBlank()) return ""
    return buildString {
        append('*')
        query.trim().forEach { char ->
            when (char) {
                '*', '?', '[' -> append('[').append(char).append(']')
                else -> {
                    // SQLite LIKE folds ASCII only; include both cases for ordinary Unicode letters.
                    val variants = setOf(char, char.lowercaseChar(), char.uppercaseChar())
                    if (variants.size == 1) append(char) else {
                        append('[')
                        variants.forEach { append(it) }
                        append(']')
                    }
                }
            }
        }
        append('*')
    }
}

/**
 * Artifact 仓库:封装 [ArtifactDao],暴露同名的增删查方法。
 */
class ArtifactRepository(
    private val dao: ArtifactDao,
) {
    suspend fun upsert(entity: ArtifactEntity) = dao.upsert(entity)

    suspend fun delete(id: String) = dao.deleteById(id)

    suspend fun rename(id: String, title: String) = dao.updateTitle(id = id, title = title, updatedAt = System.currentTimeMillis())

    fun observeBySession(sessionId: String): Flow<List<ArtifactEntity>> = dao.observeBySession(sessionId)

    suspend fun getByMessage(messageId: String): List<ArtifactEntity> = dao.getByMessage(messageId)

    fun observeByMessage(messageId: String): Flow<List<ArtifactEntity>> = dao.observeByMessage(messageId)

    fun observeByMessages(messageIds: List<String>): Flow<List<ArtifactEntity>> = dao.observeByMessages(messageIds)

    suspend fun getById(id: String): ArtifactEntity? = dao.getById(id)

    internal fun observeById(id: String): Flow<ArtifactEntity?> = dao.observeById(id)

    internal suspend fun workspaceFileReferenceChanges(
        mountId: String,
        from: String,
        to: String,
        includesChildren: Boolean,
    ): List<WorkspaceArtifactReferenceUpdate> =
        dao.listWorkspaceArtifactReferences().mapNotNull { row ->
            val file = WorkspaceFileArtifact.decode(row.content) ?: return@mapNotNull null
            if (file.pendingMove != null) return@mapNotNull null
            val moved = file.afterMove(mountId, from, to, includesChildren) ?: return@mapNotNull null
            WorkspaceArtifactReferenceUpdate(row.id, row.content, moved.encode())
        }

    internal suspend fun updateWorkspaceFileReferences(updates: List<WorkspaceArtifactReferenceUpdate>) =
        dao.updateWorkspaceArtifactReferences(updates, System.currentTimeMillis())

    internal suspend fun updateWorkspaceFileReference(id: String, expected: String, file: WorkspaceFileArtifact): Boolean =
        dao.updateWorkspaceArtifactReference(id, expected, file.encode(), System.currentTimeMillis()) == 1

    internal suspend fun pendingWorkspaceFileReferences(): List<Pair<WorkspaceArtifactReferenceRow, WorkspaceFileArtifact>> =
        dao.listPendingWorkspaceArtifactReferences().mapNotNull { row ->
            WorkspaceFileArtifact.decode(row.content)?.takeIf { it.pendingMove != null }?.let { row to it }
        }

    internal suspend fun createChecklist(sessionId: String, messageId: String, title: String, reply: String): ArtifactEntity? {
        val id = "checklist:$messageId"
        dao.getById(id)?.let { existing ->
            return existing.takeIf { it.sessionId == sessionId && it.type == CHECKLIST_ARTIFACT_TYPE }
        }
        val items = ArtifactChecklist.initialItems(reply)
        if (items.isEmpty()) return null
        val now = System.currentTimeMillis()
        val artifact = ArtifactEntity(
            id = id,
            sessionId = sessionId,
            messageId = messageId,
            type = CHECKLIST_ARTIFACT_TYPE,
            title = title,
            content = ArtifactChecklist(listOf(ArtifactChecklistVersion(now, items))).encode(),
            createdAt = now,
            updatedAt = now,
        )
        return if (dao.insertIfMissing(artifact) != -1L) artifact else dao.getById(id)
            ?.takeIf { it.sessionId == sessionId && it.type == CHECKLIST_ARTIFACT_TYPE }
    }

    internal suspend fun saveChecklistVersion(artifact: ArtifactEntity, items: List<ArtifactChecklistItem>): Boolean {
        if (items.isEmpty()) return false
        val checklist = ArtifactChecklist.decode(artifact.content) ?: return false
        if (checklist.versions.last().items == items) return dao.getById(artifact.id)?.content == artifact.content
        val now = System.currentTimeMillis()
        val updated = checklist.copy(versions = checklist.versions + ArtifactChecklistVersion(now, items))
        return dao.updateChecklistVersion(artifact.id, artifact.content, updated.encode(), now) == 1
    }

    // v2.0.1: 产物中心 — 全量产物流
    fun observeAll(): Flow<List<ArtifactEntity>> = dao.observeAll()

    fun observeLibraryHasItems(): Flow<Boolean> = dao.observeLibraryHasItems()

    fun observeLibraryPage(query: String, category: String, limit: Int): Flow<List<ArtifactLibraryRow>> =
        dao.observeLibraryPage(query, category, limit)
}
