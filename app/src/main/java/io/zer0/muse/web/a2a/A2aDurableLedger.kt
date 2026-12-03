package io.zer0.muse.web.a2a

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.withTransaction
import io.zer0.common.AppJson
import io.zer0.common.ProcessWriteGate
import io.zer0.muse.data.session.MuseDb
import io.zer0.muse.data.session.SessionEntity
import java.security.MessageDigest
import java.util.UUID

@Entity(
    tableName = "a2a_task_receipts",
    primaryKeys = ["owner_id", "task_id"],
    indices = [Index("updated_at"), Index(value = ["owner_id", "updated_at", "task_id"])],
)
data class A2aTaskReceipt(
    @ColumnInfo(name = "owner_id") val ownerId: String,
    @ColumnInfo(name = "task_id") val taskId: String,
    @ColumnInfo(name = "request_hash") val requestHash: String,
    @ColumnInfo(name = "worker_id") val workerId: String,
    val state: String,
    @ColumnInfo(name = "task_json") val taskJson: String,
    @ColumnInfo(name = "updated_at") val updatedAt: Long,
    @ColumnInfo(name = "context_id") val contextId: String? = null,
)

@Entity(
    tableName = "a2a_context_bindings",
    primaryKeys = ["owner_id", "context_id"],
    foreignKeys = [
        ForeignKey(
            entity = SessionEntity::class,
            parentColumns = ["id"],
            childColumns = ["session_id"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [Index("session_id", unique = true), Index("touched_at")],
)
data class A2aContextBinding(
    @ColumnInfo(name = "owner_id") val ownerId: String,
    @ColumnInfo(name = "context_id") val contextId: String,
    @ColumnInfo(name = "session_id") val sessionId: String,
    @ColumnInfo(name = "touched_at") val touchedAt: Long,
)

@Dao
interface A2aLedgerDao {
    @Query("SELECT * FROM a2a_task_receipts WHERE owner_id = :owner AND task_id = :taskId")
    suspend fun receipt(owner: String, taskId: String): A2aTaskReceipt?

    @Query(
        "SELECT * FROM a2a_task_receipts WHERE " + RECEIPT_FILTER +
            " AND (:cursorAt IS NULL OR updated_at < :cursorAt OR (updated_at = :cursorAt AND task_id < :cursorId))" +
            " ORDER BY updated_at DESC, task_id DESC LIMIT :limit",
    )
    suspend fun taskPage(
        owner: String,
        contextId: String?,
        state: String?,
        after: Long?,
        worker: String,
        cursorAt: Long?,
        cursorId: String?,
        limit: Int,
    ): List<A2aTaskReceipt>

    @Query("SELECT COUNT(*) FROM a2a_task_receipts WHERE " + RECEIPT_FILTER)
    suspend fun countMatching(owner: String, contextId: String?, state: String?, after: Long?, worker: String): Int

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertReceipt(receipt: A2aTaskReceipt): Long

    @Query(
        "UPDATE a2a_task_receipts SET state = :state, task_json = :taskJson, updated_at = :now " +
            "WHERE owner_id = :owner AND task_id = :taskId AND worker_id = :workerId AND state IN ('submitted', 'working')",
    )
    suspend fun finishReceipt(owner: String, taskId: String, workerId: String, state: String, taskJson: String, now: Long): Int

    @Query(
        "UPDATE a2a_task_receipts SET state = 'working', task_json = :taskJson, updated_at = :now " +
            "WHERE owner_id = :owner AND task_id = :taskId AND worker_id = :workerId AND state = 'submitted'",
    )
    suspend fun startReceipt(owner: String, taskId: String, workerId: String, taskJson: String, now: Long): Int

    @Query("DELETE FROM a2a_task_receipts WHERE updated_at < :before")
    suspend fun pruneReceipts(before: Long)

    @Query("DELETE FROM a2a_task_receipts")
    suspend fun clearReceipts()

    @Query("SELECT session_id FROM a2a_context_bindings WHERE owner_id = :owner AND context_id = :contextId")
    suspend fun sessionId(owner: String, contextId: String): String?

    @Query("UPDATE a2a_context_bindings SET touched_at = :now WHERE owner_id = :owner AND context_id = :contextId")
    suspend fun touchContext(owner: String, contextId: String, now: Long)

    @Query("SELECT session_id FROM a2a_context_bindings WHERE touched_at < :before ORDER BY touched_at LIMIT :limit")
    suspend fun expiredSessions(before: Long, limit: Int): List<String>

    @Insert
    suspend fun bindContext(binding: A2aContextBinding)
}

private const val RECEIPT_FILTER =
    "owner_id = :owner AND (:contextId IS NULL OR context_id = :contextId) " +
        "AND (:after IS NULL OR updated_at >= :after) " +
        "AND (:state IS NULL OR :state = CASE WHEN state IN ('submitted', 'working') AND worker_id != :worker " +
        "THEN 'failed' ELSE state END)"

internal data class A2aTaskCursor(val updatedAt: Long, val taskId: String)

internal data class A2aTaskQuery(
    val contextId: String?,
    val state: String?,
    val after: Long?,
    val limit: Int,
    val cursor: A2aTaskCursor?,
)

internal data class A2aTaskPageEntry(val task: A2aTask, val cursor: A2aTaskCursor)

internal data class A2aTaskPage(val entries: List<A2aTaskPageEntry>, val total: Int, val next: A2aTaskCursor?)

internal class A2aDurableLedger(
    private val database: MuseDb,
    private val workerId: String = UUID.randomUUID().toString(),
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val dao = database.a2aLedgerDao()

    suspend fun get(owner: String, taskId: String): A2aTask? =
        dao.receipt(owner, taskId)?.let { visibleTask(it) }

    suspend fun list(owner: String, query: A2aTaskQuery, generation: Long): A2aTaskPage = database.withTransaction {
        checkRestoreGeneration(generation)
        val worker = workerAt(generation)
        val rows = dao.taskPage(
            owner = owner,
            contextId = query.contextId,
            state = query.state,
            after = query.after,
            worker = worker,
            cursorAt = query.cursor?.updatedAt,
            cursorId = query.cursor?.taskId,
            limit = query.limit + 1,
        )
        val total = dao.countMatching(owner, query.contextId, query.state, query.after, worker)
        checkRestoreGeneration(generation)
        val visible = rows.take(query.limit)
        val next = if (rows.size > visible.size) visible.last().let { A2aTaskCursor(it.updatedAt, it.taskId) } else null
        A2aTaskPage(visible.map { A2aTaskPageEntry(visibleTask(it), A2aTaskCursor(it.updatedAt, it.taskId)) }, total, next)
    }

    suspend fun claim(
        owner: String,
        task: A2aTask,
        requestHash: String,
        generation: Long,
        bindNewContext: Boolean = false,
    ): A2aTask? =
        database.withTransaction {
            checkRestoreGeneration(generation)
            dao.pruneReceipts(now() - RETENTION_MS)
            val receipt = A2aTaskReceipt(
                owner, task.id, requestHash, workerAt(generation), task.state, encode(task), now(), task.contextId,
            )
            val inserted = dao.insertReceipt(receipt) != -1L
            if (inserted && bindNewContext) createContext(owner, checkNotNull(task.contextId), generation)
            checkRestoreGeneration(generation)
            if (inserted) return@withTransaction null
            val existing = checkNotNull(dao.receipt(owner, task.id))
            if (existing.requestHash == requestHash) {
                visibleTask(existing)
            } else {
                A2aTask(id = task.id, state = A2aTaskState.FAILED, error = "task id already used for another request")
            }
        }

    suspend fun sessionId(owner: String, contextId: String, generation: Long): String? = database.withTransaction {
        checkRestoreGeneration(generation)
        val sessionId = dao.sessionId(owner, contextId) ?: return@withTransaction null
        dao.touchContext(owner, contextId, now())
        checkRestoreGeneration(generation)
        sessionId
    }

    suspend fun findSessionId(owner: String, contextId: String): String? = dao.sessionId(owner, contextId)

    suspend fun expiredSessions(): List<String> = dao.expiredSessions(now() - RETENTION_MS, limit = 16)

    suspend fun createContext(owner: String, contextId: String, generation: Long): String =
        database.withTransaction {
            checkRestoreGeneration(generation)
            dao.sessionId(owner, contextId)?.let { return@withTransaction it }
            val sessionId = UUID.randomUUID().toString()
            val createdAt = now()
            database.sessionDao().insert(
                SessionEntity(
                    id = sessionId,
                    title = "A2A",
                    createdAt = createdAt,
                    updatedAt = createdAt,
                    isAgentSession = true,
                    ignoreMemory = true,
                    externalA2aSession = true,
                ),
            )
            dao.bindContext(A2aContextBinding(owner, contextId, sessionId, createdAt))
            checkRestoreGeneration(generation)
            sessionId
        }

    suspend fun finish(owner: String, terminal: A2aTask, generation: Long): Boolean = database.withTransaction {
        if (ProcessWriteGate.restoring || ProcessWriteGate.generation != generation) return@withTransaction false
        val updated = writeTerminal(owner, terminal, generation)
        checkRestoreGeneration(generation)
        updated
    }

    suspend fun start(owner: String, working: A2aTask, generation: Long): Boolean = database.withTransaction {
        checkRestoreGeneration(generation)
        val started = dao.startReceipt(owner, working.id, workerAt(generation), encode(working), now()) == 1
        checkRestoreGeneration(generation)
        started
    }

    suspend fun complete(
        owner: String,
        completed: A2aTask,
        generation: Long,
        appendMessages: suspend () -> Boolean,
    ): A2aTask = database.withTransaction {
        checkRestoreGeneration(generation)
        val receipt = dao.receipt(owner, completed.id) ?: error("A2A task receipt missing")
        if (receipt.state != A2aTaskState.WORKING || receipt.workerId != workerAt(generation)) {
            return@withTransaction visibleTask(receipt)
        }
        val terminal = if (appendMessages()) completed else completed.copy(
            state = A2aTaskState.FAILED,
            error = "message commit failed",
            artifacts = emptyList(),
        )
        checkRestoreGeneration(generation)
        check(writeTerminal(owner, terminal, generation))
        terminal
    }

    private suspend fun writeTerminal(owner: String, task: A2aTask, generation: Long): Boolean =
        dao.finishReceipt(owner, task.id, workerAt(generation), task.state, encode(task), now()) == 1

    private fun visibleTask(receipt: A2aTaskReceipt): A2aTask {
        val stored = AppJson.decodeFromString(A2aTask.serializer(), receipt.taskJson)
        return if (receipt.state.isA2aInProgress() && receipt.workerId != workerAt(ProcessWriteGate.generation)) {
            stored.copy(state = A2aTaskState.FAILED, error = "task interrupted by app restart or database restore")
        } else {
            stored
        }
    }

    private fun checkRestoreGeneration(generation: Long) {
        check(!ProcessWriteGate.restoring && ProcessWriteGate.generation == generation) { "backup restore changed the database" }
    }

    private fun encode(task: A2aTask): String = AppJson.encodeToString(A2aTask.serializer(), task)

    private fun workerAt(generation: Long): String = "$workerId:$generation"

    companion object {
        // A task remains replayable until after the credential that submitted it can expire.
        private const val RETENTION_MS = 48L * 60 * 60 * 1000
    }
}

internal fun a2aIdentityDigest(value: String): String = MessageDigest.getInstance("SHA-256")
    .digest(value.toByteArray(Charsets.UTF_8))
    .let { java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(it) }
