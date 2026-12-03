package io.zer0.muse.workspace

import android.content.Context
import io.zer0.common.Logger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import java.io.File
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

internal class WorkspaceScriptScope(
    val bindingFile: File,
    val sessionId: String,
    val authorizationToken: String,
    val bindings: WorkspaceSessionBindingStore,
) : AbstractCoroutineContextElement(Key) {
    val revoked = CompletableDeferred<Unit>()
    private val outputFiles = mutableSetOf<File>()
    private var outputsDiscarded = false

    fun trackOutput(file: File) {
        val discardImmediately = synchronized(outputFiles) {
            if (!outputsDiscarded) outputFiles.add(file)
            outputsDiscarded
        }
        if (discardImmediately) discardOutput(file)
    }

    fun discardOutputs() {
        val files = synchronized(outputFiles) {
            outputsDiscarded = true
            outputFiles.toList().also { outputFiles.clear() }
        }
        files.forEach(::discardOutput)
    }

    private fun discardOutput(file: File) {
        if (!file.delete() && file.exists()) {
            Logger.w("WorkspaceScriptScope", "Unable to remove undelivered script output")
        }
    }

    companion object Key : CoroutineContext.Key<WorkspaceScriptScope> {
        const val REFUSED = "此会话的目录授权限制了脚本执行，请使用工作区工具处理已授权的文件。"
        const val EXTERNAL_OUTPUT_REFUSED = "会话目录授权限制了外部命令或结果返回。如命令已经发出，请核对原执行结果。"

        suspend fun <T> execute(context: Context, sessionId: String?, block: suspend () -> T): T? =
            if (sessionId.isNullOrBlank()) block()
            else WorkspaceSessionBindingStore(context.applicationContext).withUnrestrictedScript(sessionId, block)

        suspend fun <T> startExternal(launch: () -> T): WorkspaceOutput<T> {
            val scope = currentCoroutineContext()[Key] ?: return WorkspaceOutput.Delivered(launch())
            if (scope.revoked.isCompleted) return WorkspaceOutput.Revoked
            return scope.bindings.withUnrestrictedOutput(scope.sessionId, scope.authorizationToken) { launch() }
        }

        suspend fun <T> useProcess(launch: () -> Process, collect: suspend (Process, WorkspaceScriptScope?) -> T): T? {
            val scope = currentCoroutineContext()[Key]
            if (scope == null) {
                return collect(launch(), null)
            }
            return scope.bindings.withUnrestrictedProcess(scope.sessionId, launch) { process, _ -> collect(process, scope) }
        }
    }
}
