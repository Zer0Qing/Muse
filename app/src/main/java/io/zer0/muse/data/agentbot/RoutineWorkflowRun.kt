package io.zer0.muse.data.agentbot

import androidx.room.Dao
import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Upsert
import io.zer0.common.AppJson
import io.zer0.common.Logger
import io.zer0.muse.data.session.SessionEntity
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlinx.serialization.builtins.ListSerializer

internal const val ROUTINE_WORKFLOW_STEP_PREFIX = "routine-step:"

internal val BotTaskEntity.isRoutineWorkflowStep: Boolean
    get() = requestMessageId.startsWith(ROUTINE_WORKFLOW_STEP_PREFIX)

internal fun SessionEntity?.isRoutineWorkflowOrigin(botId: String): Boolean =
    this != null && deletedAt == null && !externalA2aSession && assistantId == botId

internal fun BotRoutineEntity.hasSameWorkflowPlan(other: BotRoutineEntity): Boolean =
    routineId == other.routineId && botId == other.botId && title == other.title && goalPrompt == other.goalPrompt &&
        stepsSummary == other.stepsSummary && resourceScope == other.resourceScope &&
        runStepByStep == other.runStepByStep && skillId == other.skillId

@Serializable
internal data class RoutineWorkflowPlan(
    val title: String,
    val goal: String,
    val steps: List<String>,
    val resourceScope: String,
    val input: String,
) {
    fun encode(): String = AppJson.encodeToString(serializer(), this)

    companion object {
        const val MAX_STEPS = 20
        const val MAX_STEP_LENGTH = 2_000
        const val MAX_VALUE_LENGTH = 8_000

        fun stepsFrom(text: String): List<String> = text.lineSequence().map(String::trim)
            .filter(String::isNotEmpty).toList()

        fun isValid(steps: List<String>): Boolean =
            steps.size in 2..MAX_STEPS && steps.all { it.isNotBlank() && it.length <= MAX_STEP_LENGTH }

        fun decode(raw: String): RoutineWorkflowPlan? =
            runCatching { AppJson.decodeFromString(serializer(), raw) }
                .onFailure { Logger.w("RoutineWorkflow", "Could not read workflow plan: ${it.javaClass.simpleName}") }
                .getOrNull()?.takeIf { isValid(it.steps) && it.input.length <= MAX_VALUE_LENGTH }
    }
}

@Serializable
@Entity(
    tableName = "bot_routine_workflow_runs",
    indices = [
        Index(value = ["botId", "originSessionId", "routineId", "createdAt"]),
        Index(value = ["routineId", "scheduledAt"], unique = true),
        Index(value = ["status", "updatedAt"]),
        Index(value = ["summary_pending", "updatedAt"]),
        Index(value = ["notice_due_at"]),
    ],
)
data class RoutineWorkflowRun(
    @PrimaryKey val runId: String,
    val routineId: String,
    val botId: String,
    val originSessionId: String,
    val planJson: String,
    val firstTaskId: String,
    val currentTaskId: String,
    val stepIndex: Int,
    val skippedSteps: Int,
    val interventionsJson: String,
    val previousResult: String,
    val status: String,
    val pauseRequested: Boolean,
    val runAt: Long,
    val scheduledAt: Long?,
    val createdAt: Long,
    val updatedAt: Long,
    @Transient @ColumnInfo(name = "summary_pending", defaultValue = "0") val summaryPending: Boolean = false,
    @Transient @ColumnInfo(name = "notice_due_at", defaultValue = "0") val noticeDueAt: Long = 0L,
    @Transient @ColumnInfo(name = "notice_attempts", defaultValue = "0") val noticeAttempts: Int = 0,
    @Transient @ColumnInfo(name = "remote_owner", defaultValue = "") val remoteOwner: String = "",
    @Transient @ColumnInfo(name = "remote_scope", defaultValue = "") val remoteScope: String = "",
    @Transient @ColumnInfo(name = "remote_grant", defaultValue = "") val remoteGrant: String = "",
)

data class RemoteRoutineAccess(val owner: String, val signingScope: String, val grant: String) {
    internal val isComplete: Boolean get() = owner.isNotBlank() && signingScope.isNotBlank() && grant.isNotBlank()
}

internal val RoutineWorkflowRun.remoteAccess: RemoteRoutineAccess? get() =
    if (remoteOwner.isEmpty() && remoteScope.isEmpty() && remoteGrant.isEmpty()) null
    else RemoteRoutineAccess(remoteOwner, remoteScope, remoteGrant)

internal object RoutineWorkflowStatus {
    const val RUNNING = "RUNNING"
    const val NEEDS_REVIEW = "NEEDS_USER"
    const val PAUSED = "PAUSED"
    const val SUCCEEDED = "SUCCEEDED"
    const val PARTIAL = "PARTIAL"
    const val CANCELLED = "CANCELLED"
    const val STOPPING = "CANCEL_REQUESTED"

    fun hasSummary(status: String): Boolean = status == SUCCEEDED || status == PARTIAL
}

@Serializable
internal enum class RoutineWorkflowDecision { SUPPLY_RESULT, SKIP, RETRY }

internal sealed interface RoutineWorkflowShareSource {
    data class Summary(val sessionId: String, val text: String) : RoutineWorkflowShareSource
    data class File(
        val sessionId: String,
        val targetRef: String,
        val fileName: String,
        val reviewKey: String,
        val contentHash: String = "",
        val generatedFile: Boolean = false,
    ) : RoutineWorkflowShareSource
}

@Serializable
internal data class RoutineWorkflowIntervention(
    val stepIndex: Int,
    val taskId: String,
    val decision: RoutineWorkflowDecision,
    val result: String = "",
) {
    companion object {
        private val listSerializer = ListSerializer(serializer())

        fun encode(values: List<RoutineWorkflowIntervention>): String = AppJson.encodeToString(listSerializer, values)

        fun decode(raw: String): List<RoutineWorkflowIntervention> =
            runCatching { AppJson.decodeFromString(listSerializer, raw) }
                .onFailure { Logger.w("RoutineWorkflow", "Could not read step decisions: ${it.javaClass.simpleName}") }
                .getOrDefault(emptyList())
    }
}

@Dao
interface RoutineWorkflowRunDao {
    @Upsert
    suspend fun upsert(run: RoutineWorkflowRun)

    @Query("SELECT * FROM bot_routine_workflow_runs WHERE runId = :runId")
    suspend fun get(runId: String): RoutineWorkflowRun?

    @Query(
        "SELECT w.* FROM bot_routine_workflow_runs w JOIN sessions s ON s.id = w.originSessionId " +
            "WHERE w.runId = :runId AND w.originSessionId = :sessionId " +
            "AND s.assistantId = w.botId AND s.deletedAt IS NULL AND s.external_a2a_session = 0 " +
            "AND w.remote_owner = '' AND w.remote_scope = '' AND w.remote_grant = '' " +
            "AND w.summary_pending = 0 AND w.status IN ('SUCCEEDED', 'PARTIAL')",
    )
    fun observeLocalResult(sessionId: String, runId: String): Flow<RoutineWorkflowRun?>

    @Query(
        "SELECT * FROM bot_routine_workflow_runs WHERE routineId = :routineId AND scheduledAt IS NOT NULL " +
            "AND (scheduledAt = :scheduledAt OR status IN ('RUNNING', 'NEEDS_USER', 'PAUSED', 'CANCEL_REQUESTED')) " +
            "ORDER BY CASE WHEN scheduledAt = :scheduledAt THEN 0 ELSE 1 END, createdAt DESC LIMIT 1",
    )
    suspend fun findScheduledRun(routineId: String, scheduledAt: Long): RoutineWorkflowRun?

    @Query(
        "SELECT w.* FROM bot_routine_workflow_runs w LEFT JOIN bot_tasks t ON w.currentTaskId = t.taskId " +
            "LEFT JOIN sessions s ON w.originSessionId = s.id " +
            "WHERE w.status = 'RUNNING' AND (s.id IS NULL OR s.deletedAt IS NOT NULL OR s.assistantId != w.botId " +
            "OR s.external_a2a_session != 0 OR t.taskId IS NULL OR t.status IN ('SUCCEEDED','PARTIAL','FAILED','CANCELLED','UNKNOWN')) " +
            "ORDER BY w.updatedAt ASC",
    )
    suspend fun listReadyToAdvance(): List<RoutineWorkflowRun>

    @Query("SELECT * FROM bot_routine_workflow_runs WHERE status = 'CANCEL_REQUESTED' ORDER BY updatedAt")
    suspend fun listStopping(): List<RoutineWorkflowRun>

    @Query(
        "SELECT * FROM bot_routine_workflow_runs WHERE (remote_owner != '' OR remote_scope != '' OR remote_grant != '') " +
            "AND status IN ('RUNNING', 'PAUSED', 'NEEDS_USER')",
    )
    suspend fun listActiveRemoteRuns(): List<RoutineWorkflowRun>

    @Query(
        "SELECT w.* FROM bot_routine_workflow_runs w INNER JOIN sessions s ON w.originSessionId = s.id " +
            "WHERE w.remote_owner != '' AND s.deletedAt IS NULL AND s.assistantId = w.botId AND s.external_a2a_session = 0 " +
            "ORDER BY w.createdAt DESC, w.runId DESC LIMIT 20",
    )
    fun observeRemoteRuns(): Flow<List<RoutineWorkflowRun>>

    @Query(
        "SELECT w.* FROM bot_routine_workflow_runs w INNER JOIN sessions s ON w.originSessionId = s.id " +
            "WHERE w.runId IN (:runIds) AND w.remote_owner = :owner AND w.remote_grant = w.runId " +
            "AND s.deletedAt IS NULL AND s.assistantId = w.botId AND s.external_a2a_session = 0 " +
            "AND w.summary_pending = 0 AND w.status IN ('SUCCEEDED', 'PARTIAL')",
    )
    suspend fun listPublishedRemoteRuns(owner: String, runIds: List<String>): List<RoutineWorkflowRun>

    @Query("SELECT runId FROM bot_routine_workflow_runs WHERE summary_pending = 1 ORDER BY updatedAt, runId LIMIT :limit")
    suspend fun listPendingSummaries(limit: Int): List<String>

    @Query(
        "UPDATE bot_routine_workflow_runs SET summary_pending = 0, notice_due_at = :nextNoticeAt " +
            "WHERE runId = :runId AND summary_pending = 1",
    )
    suspend fun settleSummary(runId: String, nextNoticeAt: Long): Int

    @Query(
        "SELECT * FROM bot_routine_workflow_runs WHERE notice_due_at > 0 AND notice_due_at <= :at " +
            "ORDER BY notice_due_at, runId LIMIT :limit",
    )
    suspend fun listDueNotices(at: Long, limit: Int): List<RoutineWorkflowRun>

    @Query(
        "UPDATE bot_routine_workflow_runs SET notice_due_at = :nextDueAt, notice_attempts = notice_attempts + 1 " +
            "WHERE runId = :runId AND notice_due_at = :expectedDueAt AND notice_due_at > 0",
    )
    suspend fun recordNoticeAttempt(runId: String, expectedDueAt: Long, nextDueAt: Long): Int

    @Query(
        "SELECT * FROM bot_routine_workflow_runs WHERE botId = :botId AND originSessionId = :sessionId " +
            "AND routineId = :routineId ORDER BY createdAt DESC, runId DESC",
    )
    fun observe(botId: String, sessionId: String, routineId: String): Flow<List<RoutineWorkflowRun>>

    @Query("SELECT * FROM bot_routine_workflow_runs")
    suspend fun getAll(): List<RoutineWorkflowRun>

    @Query("DELETE FROM bot_routine_workflow_runs")
    suspend fun deleteAll()
}
