package io.zer0.muse.workspace

import android.content.Context
import io.zer0.common.Logger
import io.zer0.muse.data.AtomicFileStore
import io.zer0.common.Result
import io.zer0.common.resultOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.File
import java.util.UUID

/**
 * 会话与挂载的绑定关系。
 *
 * 未登记的会话沿用全工作区。已登记但目录被撤销的会话保留空范围，直到用户明确调整。
 *
 * @param context 应用 Context，用于定位 filesDir
 */
class WorkspaceSessionBindingStore(private val context: Context) {

    /** 绑定表文件：会话 id → 允许的挂载 id 列表。 */
    private val storeFile: File = File(context.filesDir, "workspace_session_mounts.json")

    private val json: Json = Json {
        prettyPrint = true
        encodeDefaults = true
    }

    private val serializer = MapSerializer(String.serializer(), ListSerializer(String.serializer()))

    /**
     * 某个会话可用的挂载标识。
     *
     * @param sessionId 会话 id；为空表示没有会话上下文（例如后台定时任务）
     * @return 允许的挂载集合；null 表示不限制
     */
    suspend fun allowedMountIds(sessionId: String?): Set<String>? {
        if (sessionId.isNullOrBlank()) return null
        return withContext(Dispatchers.IO) {
            mutex.withLock {
                when (val result = resultOf { read().mounts[sessionId]?.toSet() }) {
                    is Result.Success -> result.data
                    is Result.Error -> {
                        Logger.w(TAG, "无法核对会话的目录授权", result.throwable)
                        emptySet()
                    }
                }
            }
        }
    }

    /**
     * 设置某个会话可用的挂载。
     *
     * @param ids 为空集合时表示清除绑定，回到不限制
     */
    suspend fun setAllowed(sessionId: String, ids: Set<String>): Boolean =
        replaceScope(sessionId, ids.takeIf { it.isNotEmpty() })

    internal suspend fun replaceScope(sessionId: String, ids: Set<String>?): Boolean = withContext(Dispatchers.IO) {
        if (sessionId.isBlank()) return@withContext false
        mutex.withLock {
            val saved = resultOf {
                val state = read()
                val updated = if (ids == null) state.copy(mounts = state.mounts - sessionId) else state.copy(
                    mounts = state.mounts + (sessionId to ids.sorted()),
                    revocations = state.revocations + (sessionId to UUID.randomUUID().toString()),
                )
                write(updated)
            }.onError { _, error -> Logger.w(TAG, "无法保存会话的目录授权", error) }.isSuccess
            if (saved && ids != null) {
                val key = storeFile to sessionId
                runningScripts[key]?.forEach { script -> script.revoked.complete(Unit) }
                runningProcesses[key]?.forEach { command ->
                    command.revoked.complete(Unit)
                    stopProcess(command.process)
                }
            }
            saved
        }
    }

    internal suspend fun <T> startUnrestrictedCommand(sessionId: String, launch: () -> T): T? = withContext(Dispatchers.IO) {
        if (sessionId.isBlank()) return@withContext null
        mutex.withLock {
            if (allowsUnrestrictedCommand(sessionId)) launch() else null
        }
    }

    internal suspend fun <T> withUnrestrictedProcess(
        sessionId: String,
        launch: () -> Process,
        collect: suspend (Process, Deferred<Unit>) -> T,
    ): T? = withContext(Dispatchers.IO) {
        if (sessionId.isBlank()) return@withContext null
        val key = storeFile to sessionId
        val script = currentCoroutineContext()[WorkspaceScriptScope]
            ?.takeIf { it.bindingFile == storeFile && it.sessionId == sessionId }
        val command = mutex.withLock {
            val state = readForAuthorization() ?: return@withLock null
            val allowed = if (script == null) sessionId !in state.mounts
            else !script.revoked.isCompleted && authorizationMatches(state, sessionId, script.authorizationToken)
            if (!allowed) return@withLock null
            RunningProcess(launch()).also { runningProcesses.getOrPut(key) { mutableSetOf() }.add(it) }
        } ?: return@withContext null
        try {
            val result = collect(command.process, command.revoked)
            mutex.withLock {
                removeProcess(key, command)
                result.takeUnless { command.revoked.isCompleted }
            }
        } finally {
            withContext(NonCancellable) {
                mutex.withLock { removeProcess(key, command) }
                stopProcess(command.process)
            }
        }
    }

    internal suspend fun <T> withUnrestrictedScript(sessionId: String, execute: suspend () -> T): T? = withContext(Dispatchers.IO) {
        if (sessionId.isBlank()) return@withContext null
        val key = storeFile to sessionId
        val script = mutex.withLock {
            val state = readForAuthorization() ?: return@withLock null
            if (sessionId in state.mounts) return@withLock null
            WorkspaceScriptScope(storeFile, sessionId, state.revocations[sessionId].orEmpty(), this@WorkspaceSessionBindingStore)
                .also { runningScripts.getOrPut(key) { mutableSetOf() }.add(it) }
        } ?: return@withContext null
        var delivered = false
        try {
            val result = withContext(script) { execute() }
            mutex.withLock {
                removeScript(key, script)
                delivered = !script.revoked.isCompleted && authorizationMatches(readForAuthorization(), sessionId, script.authorizationToken)
            }
            result.takeIf { delivered }
        } finally {
            withContext(NonCancellable) {
                mutex.withLock { removeScript(key, script) }
                if (!delivered) script.discardOutputs()
            }
        }
    }

    private fun removeScript(key: Pair<File, String>, script: WorkspaceScriptScope) {
        val scripts = runningScripts[key] ?: return
        scripts.remove(script)
        if (scripts.isEmpty()) runningScripts.remove(key)
    }

    private fun removeProcess(key: Pair<File, String>, command: RunningProcess) {
        val commands = runningProcesses[key] ?: return
        commands.remove(command)
        if (commands.isEmpty()) runningProcesses.remove(key)
    }

    private fun allowsUnrestrictedCommand(sessionId: String): Boolean =
        readForAuthorization()?.let { sessionId !in it.mounts } == true

    internal suspend fun <T> withUnrestrictedOutput(
        sessionId: String,
        authorizationToken: String,
        deliver: suspend () -> T,
    ): WorkspaceOutput<T> = withContext(Dispatchers.IO) {
        mutex.withLock {
            val state = readForAuthorization() ?: return@withLock WorkspaceOutput.Unavailable
            if (!authorizationMatches(state, sessionId, authorizationToken)) return@withLock WorkspaceOutput.Revoked
            WorkspaceOutput.Delivered(deliver())
        }
    }

    private fun readForAuthorization(): BindingState? = resultOf { read() }
        .onError { _, error -> Logger.w(TAG, "无法核对命令的会话权限", error) }
        .getOrNull()

    private fun authorizationMatches(state: BindingState?, sessionId: String, token: String): Boolean =
        state != null && sessionId !in state.mounts && state.revocations[sessionId].orEmpty() == token

    private fun stopProcess(process: Process) {
        resultOf {
            if (process.isAlive) process.destroyForcibly()
            Unit
        }.onError { _, error ->
            Logger.w(TAG, "无法终止会话前台命令", error)
        }
    }

    /** 清除某个会话的绑定。 */
    suspend fun clear(sessionId: String): Boolean = setAllowed(sessionId, emptySet())

    /** 把挂载从所有会话的绑定里摘掉，避免删挂载后留下悬空 id。 */
    suspend fun forgetMount(mountId: String): Boolean = withContext(Dispatchers.IO) {
        mutex.withLock {
            resultOf {
                val state = read()
                if (state.mounts.values.any { mountId in it }) {
                    write(state.copy(mounts = state.mounts.mapValues { (_, ids) -> ids - mountId }))
                }
            }.onError { _, error -> Logger.w(TAG, "无法清理已移除目录的会话引用", error) }.isSuccess
        }
    }

    private fun read(): BindingState {
        if (!storeFile.exists()) return BindingState()
        val data = storeFile.readText(Charsets.UTF_8)
        val root = json.parseToJsonElement(data) as? JsonObject ?: error("Invalid workspace binding record")
        if (root["version"] == JsonPrimitive(1)) return json.decodeFromString(BindingState.serializer(), data)
        val legacyMounts = json.decodeFromString(serializer, data)
        return BindingState(mounts = legacyMounts, revocations = legacyMounts.keys.associateWith { "legacy-restricted" })
    }

    /**
     * 原子写入：同目录临时文件 + 替换。
     *
     * 与挂载表同一理由：AtomicFile 的 finishWrite 在替换失败时不抛错，会把「授权已保存」
     * 变成一句谎话 —— 撤权实际没落盘，重开应用后又恢复。
     */
    private fun write(state: BindingState) {
        AtomicFileStore.writeText(storeFile, json.encodeToString(BindingState.serializer(), state))
    }

    suspend fun backupSnapshot(): String = withContext(Dispatchers.IO) {
        mutex.withLock { json.encodeToString(BindingState.serializer(), read()) }
    }

    suspend fun restoreSnapshot(raw: String?, sessionIds: Set<String>) = withContext(Dispatchers.IO) {
        mutex.withLock {
            val restored = if (raw == null) {
                BindingState(mounts = sessionIds.associateWith { emptyList() })
            } else {
                val root = json.parseToJsonElement(raw) as? JsonObject ?: error("Invalid workspace scope backup")
                if (root["version"] == JsonPrimitive(1)) json.decodeFromString(BindingState.serializer(), raw)
                else BindingState(mounts = json.decodeFromString(serializer, raw))
            }
            write(restored.copy(
                mounts = restored.mounts.filterKeys { it in sessionIds },
                revocations = sessionIds.associateWith { UUID.randomUUID().toString() },
            ))
        }
    }

    companion object {
        private const val TAG = "WorkspaceSessionBindingStore"
        private val mutex = Mutex()
        private val runningProcesses = mutableMapOf<Pair<File, String>, MutableSet<RunningProcess>>()
        private val runningScripts = mutableMapOf<Pair<File, String>, MutableSet<WorkspaceScriptScope>>()
    }

    private class RunningProcess(val process: Process) {
        val revoked = CompletableDeferred<Unit>()
    }

    @Serializable
    private data class BindingState(
        val version: Int = 1,
        val mounts: Map<String, List<String>> = emptyMap(),
        val revocations: Map<String, String> = emptyMap(),
    )
}

internal sealed interface WorkspaceOutput<out T> {
    data class Delivered<T>(val value: T) : WorkspaceOutput<T>
    data object Revoked : WorkspaceOutput<Nothing>
    data object Unavailable : WorkspaceOutput<Nothing>
}
