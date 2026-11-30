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

    // v2.0.1: 产物中心 — 全量产物流
    fun observeAll(): Flow<List<ArtifactEntity>> = dao.observeAll()

    fun observeLibraryHasItems(): Flow<Boolean> = dao.observeLibraryHasItems()

    fun observeLibraryPage(query: String, category: String, limit: Int): Flow<List<ArtifactLibraryRow>> =
        dao.observeLibraryPage(query, category, limit)
}
