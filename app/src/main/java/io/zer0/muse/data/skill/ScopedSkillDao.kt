package io.zer0.muse.data.skill

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

internal const val SCOPED_SKILL_ID_PREFIX = "local-skill:"
internal const val SCOPED_SKILL_ID_SQL = "id LIKE '" + SCOPED_SKILL_ID_PREFIX + "%'"
private const val OWNER_SQL = "owner_assistant_id = :assistantId AND owner_space_id = :spaceId AND " + SCOPED_SKILL_ID_SQL

internal data class SkillOwner(val assistantId: String, val spaceId: String) {
    init {
        require(assistantId.isNotBlank() && spaceId.isNotBlank())
    }
}

@Dao
interface ScopedSkillDao {
    @Query("SELECT * FROM skills WHERE " + OWNER_SQL + " ORDER BY updatedAt DESC, id")
    fun observe(assistantId: String, spaceId: String): Flow<List<SkillEntity>>

    @Query("SELECT * FROM skills WHERE id = :id AND " + OWNER_SQL)
    suspend fun get(id: String, assistantId: String, spaceId: String): SkillEntity?

    @Insert
    suspend fun insert(skill: SkillEntity)

    @Query("DELETE FROM skills WHERE id = :id AND " + OWNER_SQL)
    suspend fun delete(id: String, assistantId: String, spaceId: String): Int

    @Query("UPDATE skills SET enabled = :enabled, updatedAt = :now WHERE id = :id AND " + OWNER_SQL)
    suspend fun setEnabled(id: String, assistantId: String, spaceId: String, enabled: Boolean, now: Long): Int
}
