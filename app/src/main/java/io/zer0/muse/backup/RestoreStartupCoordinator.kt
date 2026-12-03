package io.zer0.muse.backup

/**
 * 启动恢复与常规初始化的状态归属。
 *
 * 恢复失败不是普通初始化失败：保护副本必须保留、当前进程必须隔离、
 * 下次冷启动仍要重试，不能被持久安全模式标记挡住恢复顺序。
 */
object RestoreStartupCoordinator {

    sealed interface StartupState {
        data object Ready : StartupState
        data class NormalInitFailed(val cause: Throwable) : StartupState
        data class RestoreIsolated(val cause: Throwable, val retryOnNextLaunch: Boolean = true) : StartupState
        data class RestoreGateTimeout(val retryOnNextLaunch: Boolean = true) : StartupState
    }

    fun runNormalInit(initialize: () -> Unit): StartupState = try {
        initialize()
        StartupState.Ready
    } catch (error: Exception) {
        StartupState.NormalInitFailed(error)
    }

    suspend fun runRestore(
        acquireGate: () -> Boolean,
        recoverAndInitialize: suspend () -> Unit,
        lockWrites: () -> Unit,
    ): StartupState {
        if (!acquireGate()) return StartupState.RestoreGateTimeout()
        return try {
            recoverAndInitialize()
            StartupState.Ready
        } catch (error: Exception) {
            lockWrites()
            StartupState.RestoreIsolated(error)
        }
    }
}
