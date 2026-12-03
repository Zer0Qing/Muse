package io.zer0.muse.data.artifact

import androidx.room.Dao
import androidx.room.Embedded
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import kotlinx.coroutines.flow.Flow

data class ArtifactLibraryRow(
    @Embedded val artifact: ArtifactEntity,
    val sourceSessionTitle: String?,
)

data class WorkspaceArtifactReferenceRow(val id: String, val content: String)

data class WorkspaceArtifactReferenceUpdate(val id: String, val previous: String, val next: String)

/**
 * Artifact DAO。
 */
@Dao
interface ArtifactDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: ArtifactEntity)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIfMissing(entity: ArtifactEntity): Long

    @Query("UPDATE artifacts SET content = :content, updatedAt = :updatedAt WHERE id = :id AND type = 'checklist' AND content = :expectedContent")
    suspend fun updateChecklistVersion(id: String, expectedContent: String, content: String, updatedAt: Long): Int

    // L12 修复: 批量 upsert 事务,保证多条产物原子写入,避免部分写入失败导致数据不一致
    @Transaction
    suspend fun upsertAll(list: List<ArtifactEntity>) = list.forEach { upsert(it) }

    @Query("DELETE FROM artifacts WHERE id = :id")
    suspend fun deleteById(id: String)

    @Query("UPDATE artifacts SET title = :title, updatedAt = :updatedAt WHERE id = :id")
    suspend fun updateTitle(id: String, title: String, updatedAt: Long)

    @Query("SELECT * FROM artifacts WHERE sessionId = :sessionId ORDER BY createdAt DESC")
    fun observeBySession(sessionId: String): Flow<List<ArtifactEntity>>

    @Query("SELECT * FROM artifacts WHERE messageId = :messageId ORDER BY createdAt ASC")
    suspend fun getByMessage(messageId: String): List<ArtifactEntity>

    @Query("SELECT * FROM artifacts WHERE messageId = :messageId ORDER BY createdAt ASC")
    fun observeByMessage(messageId: String): Flow<List<ArtifactEntity>>

    @Query("SELECT * FROM artifacts WHERE messageId IN (:messageIds) ORDER BY createdAt ASC")
    fun observeByMessages(messageIds: List<String>): Flow<List<ArtifactEntity>>

    @Query("SELECT * FROM artifacts WHERE id = :id")
    suspend fun getById(id: String): ArtifactEntity?

    @Query("SELECT * FROM artifacts WHERE id = :id")
    fun observeById(id: String): Flow<ArtifactEntity?>

    @Query("SELECT * FROM artifacts")
    suspend fun getAll(): List<ArtifactEntity>

    @Query("SELECT id, content FROM artifacts WHERE type = 'workspace_file'")
    suspend fun listWorkspaceArtifactReferences(): List<WorkspaceArtifactReferenceRow>

    @Query("""SELECT id, content FROM artifacts WHERE type = 'workspace_file' AND instr(content, '"pendingMove"') > 0""")
    suspend fun listPendingWorkspaceArtifactReferences(): List<WorkspaceArtifactReferenceRow>

    @Query(
        "UPDATE artifacts SET content = :content, updatedAt = :updatedAt " +
            "WHERE id = :id AND type = 'workspace_file' AND content = :expectedContent",
    )
    suspend fun updateWorkspaceArtifactReference(id: String, expectedContent: String, content: String, updatedAt: Long): Int

    @Transaction
    suspend fun updateWorkspaceArtifactReferences(updates: List<WorkspaceArtifactReferenceUpdate>, updatedAt: Long) {
        updates.forEach {
            if (updateWorkspaceArtifactReference(it.id, it.previous, it.next, updatedAt) == 0) {
                val record = getById(it.id)
                check(record == null || record.type != WORKSPACE_FILE_ARTIFACT_TYPE || record.content == it.next) {
                    "Workspace artifact reference changed during the move"
                }
            }
        }
    }

    // v2.0.1: 产物中心 — 全量产物流（按时间倒序）
    @Query("SELECT * FROM artifacts ORDER BY createdAt DESC")
    fun observeAll(): Flow<List<ArtifactEntity>>

    @Query("SELECT EXISTS(SELECT 1 FROM artifacts) OR EXISTS(SELECT 1 FROM media_gen_assets)")
    fun observeLibraryHasItems(): Flow<Boolean>

    @Query(
        """
        WITH categorized AS (
            SELECT artifacts.*, sessions.title AS sourceSessionTitle,
                CASE
                    WHEN LOWER(artifacts.type) IN ('svg', 'html') THEN 'WEB'
                    WHEN LOWER(artifacts.type) IN ('chart', 'mermaid') THEN 'CHART'
                    WHEN LOWER(artifacts.language) IN ('svg', 'html') THEN 'WEB'
                    WHEN LOWER(artifacts.language) IN ('chart', 'mermaid') THEN 'CHART'
                    WHEN LOWER(artifacts.type) IN ('code', 'json') THEN 'CODE'
                    WHEN LOWER(artifacts.type) = 'image' THEN 'MEDIA'
                    ELSE 'DOC'
                END AS libraryCategory
            FROM artifacts LEFT JOIN sessions ON artifacts.sessionId = sessions.id
        )
        SELECT id, sessionId, messageId, type, title, content, language, createdAt, updatedAt, sourceSessionTitle
        FROM categorized
        WHERE (:category = 'ALL' OR libraryCategory = :category)
          AND (:query = '' OR title GLOB :query OR content GLOB :query OR type GLOB :query
            OR language GLOB :query OR sourceSessionTitle GLOB :query)
        ORDER BY createdAt DESC, id DESC LIMIT :limit
        """,
    )
    fun observeLibraryPage(query: String, category: String, limit: Int): Flow<List<ArtifactLibraryRow>>

    @Query("DELETE FROM artifacts")
    suspend fun deleteAll()
}
