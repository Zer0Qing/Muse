package io.zer0.muse.web.a2a

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import io.zer0.common.AppJson
import io.zer0.common.Logger
import io.zer0.common.ProcessWriteGate
import io.zer0.muse.data.SecureKeyCipher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.SerializationException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

internal class A2aPhoneTaskStore(
    private val store: DataStore<Preferences>,
    private val activeConnection: (Preferences, String, String) -> A2aConnection?,
    private val now: () -> Long,
    private val resultCipher: SecureKeyCipher,
    private val resultFiles: A2aResultFiles? = null,
) {
    private val worker = UUID.randomUUID().toString()
    private val launching = ConcurrentHashMap.newKeySet<String>()
    private val fileShareMutex = Mutex()

    @OptIn(ExperimentalCoroutinesApi::class)
    fun pending(signingScope: String): Flow<List<A2aPhoneTask>> = store.data.transformLatest { preferences ->
        val records = readTasks(preferences).sortedBy { it.createdAt }
        while (true) {
            val time = now()
            val waiting = records.filter {
                visible(it, time, activeConnection(preferences, it.owner, signingScope)).state == PhoneTaskState.PENDING
            }
            emit(waiting)
            val next = waiting.minOfOrNull { it.approvalDeadline } ?: break
            delay((next - now()).coerceAtLeast(1L))
        }
    }

    suspend fun submit(owner: String, signingScope: String, messageId: String, packageName: String): A2aTask =
        submit(owner, signingScope, messageId, PhoneTaskAction.OpenApp(packageName))

    suspend fun submit(
        owner: String, signingScope: String, messageId: String, action: PhoneTaskAction,
        workflowRuns: A2aWorkflowRunService? = null,
    ): A2aTask {
        val taskId = PHONE_TASK_ID_PREFIX + a2aIdentityDigest("$owner\u0000$messageId")
        val preferenceKey = key(owner, taskId)
        val packageName = (action as? PhoneTaskAction.OpenApp)?.packageName.orEmpty()
        val shareRequest = (action as? PhoneTaskAction.ShareResult)?.request
        val routine = (action as? PhoneTaskAction.RunWorkflow)
        val access = when (action) {
            is PhoneTaskAction.OpenApp -> PhoneTaskAccess.APP_LAUNCH
            is PhoneTaskAction.ShareResult -> PhoneTaskAccess.WORKFLOW_RESULT
            is PhoneTaskAction.RunWorkflow -> PhoneTaskAccess.WORKFLOW_RUN
        }
        val inputHash = routine?.let { a2aIdentityDigest(it.input) }
        val updated = store.edit { preferences ->
            val connection = activeConnection(preferences, owner, signingScope)
                ?: throw A2aRpcFailure(A2aErrors.UNSUPPORTED_OPERATION, "allow phone tasks for this connection in Muse")
            val grant = connection.grantFor(access)
                ?: throw A2aRpcFailure(A2aErrors.UNSUPPORTED_OPERATION, "allow this request type for the connection in Muse")
            val existing = preferences[preferenceKey]?.let(::decode)
            if (existing != null) {
                if (existing.packageName != packageName || existing.shareRequest != shareRequest ||
                    existing.routineRequest?.routineId != routine?.routineId || existing.routineRequest?.inputHash != inputHash
                ) {
                    invalidA2aParams("messageId already belongs to another request")
                }
                return@edit
            }
            val time = now()
            val prior = readTasks(preferences, owner)
            val pending = prior.count { visible(it, time, connection).state == PhoneTaskState.PENDING }
            if (pending >= MAX_PENDING || prior.size >= MAX_RECEIPTS) {
                throw A2aRpcFailure(A2aErrors.UNSUPPORTED_OPERATION, "phone task request limit reached for this connection")
            }
            val routineRequest = routine?.let {
                val protectedInput = if (it.input.isEmpty()) "" else resultCipher.encrypt(it.input).also { encrypted ->
                    check(encrypted.isNotBlank() && encrypted != it.input) { "Could not encrypt workflow input" }
                }
                PhoneRoutineRequest(it.routineId, checkNotNull(inputHash), protectedInput)
            }
            preferences[preferenceKey] = encode(A2aPhoneTask(
                taskId, owner, grant, packageName, time, minOf(time + APPROVAL_TTL_MS, connection.expiresAt),
                shareRequest = shareRequest,
                routineRequest = routineRequest,
            ))
        }
        val task = checkNotNull(updated[preferenceKey]?.let(::decode))
        val connection = activeConnection(updated, owner, signingScope)
        val workflow = connection?.let { workflowRuns?.project(task, it, includeRunId = false) }
        return workflow?.task ?: visible(task, now(), connection).toTask()
    }

    suspend fun get(
        owner: String, signingScope: String, taskId: String, includeSharedResult: Boolean = false,
        workflowRuns: A2aWorkflowRunService? = null,
        includeWorkflowRunId: Boolean = false,
    ): A2aTask? {
        val generation = ProcessWriteGate.generation
        val preferences = store.data.first()
        val connection = activeConnection(preferences, owner, signingScope) ?: return null
        val record = preferences[key(owner, taskId)]?.let(::decode) ?: return null
        val workflow = workflowRuns?.project(record, connection, includeRunId = includeWorkflowRunId)
        if (workflow != null) return workflow.task
        val task = visible(record, now(), connection)
        val eligible = task.state == PhoneTaskState.RESULT_SHARED && connection.grantFor(task.access) == task.grant
        if (!includeSharedResult || !eligible || ProcessWriteGate.restoring) return task.toTask()
        val shared = readSharedResult(task)
        val updated = store.data.first()
        val latest = updated[key(owner, taskId)]?.let(::decode) ?: return null
        val live = activeConnection(updated, owner, signingScope) ?: return null
        if (ProcessWriteGate.restoring || ProcessWriteGate.generation != generation ||
            live.grantFor(task.access) != task.grant || latest != record
        ) return latest.toTask()
        return if (shared != null) latest.toTask(shared) else latest.copy(protectedResult = "", resultFileId = "").toTask()
    }

    suspend fun list(owner: String, signingScope: String, query: A2aTaskQuery, workflowRuns: A2aWorkflowRunService? = null): A2aTaskPage {
        val preferences = store.data.first()
        val connection = activeConnection(preferences, owner, signingScope) ?: return A2aTaskPage(emptyList(), 0, null)
        val time = now()
        val matches = readTasks(preferences, owner).map { record ->
            workflowRuns?.project(record, connection, includeRunId = false) ?: visible(record, time, connection).let {
                A2aTaskPageEntry(it.toTask(), A2aTaskCursor(it.updatedAt, it.id))
            }
        }.filter { (task, cursor) ->
            (query.contextId == null || task.id == query.contextId) &&
                (query.state == null || task.state == query.state) &&
                (query.after == null || cursor.updatedAt >= query.after)
        }
        val cursor = query.cursor
        val window = matches.sortedWith(compareByDescending<A2aTaskPageEntry> { it.cursor.updatedAt }.thenByDescending { it.cursor.taskId })
            .filter { cursor == null || it.cursor.updatedAt < cursor.updatedAt ||
                (it.cursor.updatedAt == cursor.updatedAt && it.cursor.taskId < cursor.taskId)
            }
            .take(query.limit + 1)
        val page = window.take(query.limit)
        val next = page.lastOrNull()?.takeIf { window.size > query.limit }?.cursor
        return A2aTaskPage(page, matches.size, next)
    }

    suspend fun settlePending(
        owner: String, signingScope: String, taskId: String, state: PhoneTaskState, expected: A2aPhoneTask? = null,
    ): A2aPhoneTask? {
        require(state in setOf(PhoneTaskState.DENIED, PhoneTaskState.CANCELED, PhoneTaskState.LAUNCHING, PhoneTaskState.WORKFLOW_STARTING))
        var result: A2aPhoneTask? = null
        store.edit { preferences ->
            val connection = activeConnection(preferences, owner, signingScope) ?: return@edit
            val preferenceKey = key(owner, taskId)
            val pending = preferences[preferenceKey]?.let(::decode) ?: return@edit
            if (expected != null && pending != expected) return@edit
            if (state == PhoneTaskState.LAUNCHING && pending.access != PhoneTaskAccess.APP_LAUNCH) return@edit
            if (state == PhoneTaskState.WORKFLOW_STARTING && pending.access != PhoneTaskAccess.WORKFLOW_RUN) return@edit
            val time = now()
            if (visible(pending, time, connection).state == PhoneTaskState.PENDING) {
                val settled = pending.copy(state = state, updatedAt = time, worker = worker)
                preferences[preferenceKey] = encode(settled)
                result = settled
            }
        }
        return result
    }

    suspend fun approveWorkflow(task: A2aPhoneTask, signingScope: String, start: suspend () -> Boolean): Boolean? {
        if (!launching.add(task.id)) return null
        return try {
            val claim = settlePending(task.owner, signingScope, task.id, PhoneTaskState.WORKFLOW_STARTING, expected = task) ?: return null
            val accepted = start()
            val next = if (accepted) PhoneTaskState.WORKFLOW_STARTED else PhoneTaskState.WORKFLOW_START_FAILED
            store.edit { preferences ->
                val preferenceKey = key(claim.owner, claim.id)
                if (preferences[preferenceKey]?.let(::decode) == claim) {
                    preferences[preferenceKey] = encode(claim.copy(state = next, updatedAt = now()))
                }
            }
            accepted
        } finally {
            launching.remove(task.id)
        }
    }

    suspend fun cancel(
        owner: String, signingScope: String, taskId: String, workflowRuns: A2aWorkflowRunService?,
    ): A2aTask? {
        val pending = settlePending(owner, signingScope, taskId, PhoneTaskState.CANCELED)
        if (pending != null) return pending.toTask()
        val preferences = store.data.first()
        val connection = activeConnection(preferences, owner, signingScope) ?: return null
        val task = preferences[key(owner, taskId)]?.let(::decode) ?: return null
        return workflowRuns?.cancel(task, connection)
    }

    suspend fun readRoutineInput(task: A2aPhoneTask): String? {
        val request = task.routineRequest ?: return null
        val raw = request.protectedInput
        val input = if (raw.isEmpty()) "" else resultCipher.decryptOrNull(raw)?.takeUnless { it == raw } ?: return null
        return input.takeIf { it.length <= MAX_ROUTINE_INPUT_CHARS && a2aIdentityDigest(it) == request.inputHash }
    }

    suspend fun launch(owner: String, signingScope: String, taskId: String, dispatch: (String) -> Boolean): Boolean? {
        if (!launching.add(taskId)) return null
        return try {
            val claim = settlePending(owner, signingScope, taskId, PhoneTaskState.LAUNCHING) ?: return null
            val accepted = dispatch(claim.packageName)
            finishLaunch(claim, accepted)
            accepted
        } finally {
            launching.remove(taskId)
        }
    }

    private suspend fun finishLaunch(claim: A2aPhoneTask, accepted: Boolean) {
        val state = if (accepted) PhoneTaskState.LAUNCH_REQUESTED else PhoneTaskState.LAUNCH_FAILED
        store.edit { preferences ->
            val preferenceKey = key(claim.owner, claim.id)
            if (preferences[preferenceKey]?.let(::decode) == claim) {
                preferences[preferenceKey] = encode(claim.copy(state = state, updatedAt = now()))
            }
        }
    }

    suspend fun isPendingShare(task: A2aPhoneTask, signingScope: String): Boolean {
        if (task.shareRequest == null) return false
        return isPending(task, signingScope)
    }

    suspend fun isPending(task: A2aPhoneTask, signingScope: String): Boolean {
        val preferences = store.data.first()
        val connection = activeConnection(preferences, task.owner, signingScope) ?: return false
        val current = preferences[key(task.owner, task.id)]?.let(::decode) ?: return false
        return current == task && visible(current, now(), connection).state == PhoneTaskState.PENDING
    }

    suspend fun shareResult(
        task: A2aPhoneTask,
        signingScope: String,
        result: SharedWorkflowResult,
        canCommit: () -> Boolean,
    ): Boolean {
        val requested = task.shareRequest ?: return false
        if (requested.fileName != null && result.name != requested.fileName) return false
        if (result.file != null && requested.fileName == null) return false
        if (!canCommit() || !result.isAvailable() || !requested.accepts(result.mediaType)) return false
        if (result.file != null) {
            val files = resultFiles ?: return false
            return fileShareMutex.withLock {
                if (!canCommit() || !isPendingShare(task, signingScope)) return@withLock false
                files.sweep(resultFileRefs())
                val id = files.write(task, result) ?: return@withLock false
                // An interrupted DataStore write can leave a committed pointer. The next sweep checks the persisted references.
                val committed = commitSharedResult(task, signingScope, protected = "", fileId = id, canCommit = canCommit)
                if (!committed) files.delete(id)
                committed
            }
        }
        val plain = AppJson.encodeToString(SharedWorkflowResult.serializer(), result)
        val protected = resultCipher.encrypt(plain)
        check(protected.isNotBlank() && protected != plain) { "Could not encrypt approved workflow result" }
        return commitSharedResult(task, signingScope, protected, fileId = "", canCommit = canCommit)
    }

    private suspend fun commitSharedResult(
        task: A2aPhoneTask, signingScope: String, protected: String, fileId: String, canCommit: () -> Boolean,
    ): Boolean {
        var saved = false
        store.edit { preferences ->
            if (!canCommit()) return@edit
            val connection = activeConnection(preferences, task.owner, signingScope) ?: return@edit
            val preferenceKey = key(task.owner, task.id)
            val current = preferences[preferenceKey]?.let(::decode) ?: return@edit
            val time = now()
            if (current != task || visible(current, time, connection).state != PhoneTaskState.PENDING) return@edit
            preferences[preferenceKey] = encode(current.copy(
                state = PhoneTaskState.RESULT_SHARED, updatedAt = time, protectedResult = protected, resultFileId = fileId,
            ))
            saved = true
        }
        return saved
    }

    private suspend fun readSharedResult(task: A2aPhoneTask): SharedWorkflowResult? {
        if (task.resultFileId.isNotBlank()) return resultFiles?.read(task)
        val protected = task.protectedResult.takeIf(String::isNotBlank) ?: return null
        val plain = resultCipher.decryptOrNull(protected)?.takeUnless { it == protected } ?: return null
        return try {
            AppJson.decodeFromString(SharedWorkflowResult.serializer(), plain).takeIf { it.file == null && it.isAvailable() }
        } catch (invalid: SerializationException) {
            Logger.w("A2aPhoneTaskStore", "Ignoring an unreadable shared result: ${invalid.javaClass.simpleName}")
            null
        }
    }

    fun withdrawAccess(preferences: MutablePreferences, owner: String, time: Long, access: PhoneTaskAccess) {
        for (task in readTasks(preferences, owner)) {
            if (task.access != access) continue
            if (task.state == PhoneTaskState.RESULT_SHARED && (task.protectedResult.isNotBlank() || task.resultFileId.isNotBlank())) {
                preferences[key(owner, task.id)] = encode(task.copy(protectedResult = "", resultFileId = ""))
            }
            if (task.state != PhoneTaskState.PENDING) continue
            val state = if (task.approvalDeadline <= time) PhoneTaskState.EXPIRED else PhoneTaskState.CANCELED
            val updatedAt = if (state == PhoneTaskState.EXPIRED) task.approvalDeadline else time
            preferences[key(owner, task.id)] = encode(task.copy(state = state, updatedAt = updatedAt))
        }
    }

    suspend fun sweepResultFiles() = fileShareMutex.withLock { resultFiles?.sweep(resultFileRefs()) }

    private suspend fun resultFileRefs(): Set<String> = readTasks(store.data.first())
        .mapNotNull { it.resultFileId.takeIf(String::isNotBlank) }.toSet()

    fun ownerOfKey(name: String): String = name.removePrefix(KEY_PREFIX).substringBefore('/')

    private fun visible(task: A2aPhoneTask, time: Long, connection: A2aConnection?): A2aPhoneTask =
        task.visibleAt(time, connection, worker.takeIf { task.id in launching })

    private fun readTasks(preferences: Preferences, owner: String? = null): List<A2aPhoneTask> {
        val prefix = if (owner == null) KEY_PREFIX else "$KEY_PREFIX$owner/"
        return preferences.asMap().mapNotNull { (entry, value) ->
            if (entry.name.startsWith(prefix)) (value as? String)?.let(::decode) else null
        }
    }

    private fun key(owner: String, taskId: String) = stringPreferencesKey("$KEY_PREFIX$owner/$taskId")

    private fun encode(task: A2aPhoneTask): String = AppJson.encodeToString(A2aPhoneTask.serializer(), task)

    private fun decode(raw: String): A2aPhoneTask? = try {
        AppJson.decodeFromString(A2aPhoneTask.serializer(), raw)
    } catch (invalid: SerializationException) {
        Logger.w("A2aPhoneTaskStore", "Ignoring an invalid phone task: ${invalid.javaClass.simpleName}")
        null
    }

    companion object {
        private const val KEY_PREFIX = "phone-task/"
        private const val APPROVAL_TTL_MS = 5 * 60 * 1000L
        private const val MAX_PENDING = 3
        private const val MAX_RECEIPTS = 32
    }
}
