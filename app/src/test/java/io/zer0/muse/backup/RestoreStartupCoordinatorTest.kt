package io.zer0.muse.backup

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** M02 行为验证：恢复失败与常规初始化失败走不同状态，隔离状态可重试。 */
class RestoreStartupCoordinatorTest {

    @Test
    fun `normal init failure stays distinct from restore isolation`() {
        val state = RestoreStartupCoordinator.runNormalInit { error("init failed") }

        assertTrue(state is RestoreStartupCoordinator.StartupState.NormalInitFailed)
        assertFalse(state is RestoreStartupCoordinator.StartupState.RestoreIsolated)
    }

    @Test
    fun `restore failure locks writes and stays retryable`() = runBlocking {
        var locked = false
        val state = RestoreStartupCoordinator.runRestore(
            acquireGate = { true },
            recoverAndInitialize = { error("rollback failed") },
            lockWrites = { locked = true },
        )

        assertTrue(locked)
        assertTrue(state is RestoreStartupCoordinator.StartupState.RestoreIsolated)
        assertTrue((state as RestoreStartupCoordinator.StartupState.RestoreIsolated).retryOnNextLaunch)
    }

    @Test
    fun `gate timeout is retryable and never marks isolation`() = runBlocking {
        val state = RestoreStartupCoordinator.runRestore(
            acquireGate = { false },
            recoverAndInitialize = { throw AssertionError("must not run") },
            lockWrites = { throw AssertionError("must not lock") },
        )

        assertTrue(state is RestoreStartupCoordinator.StartupState.RestoreGateTimeout)
        assertTrue((state as RestoreStartupCoordinator.StartupState.RestoreGateTimeout).retryOnNextLaunch)
    }

    @Test
    fun `successful restore reports ready`() = runBlocking {
        val state = RestoreStartupCoordinator.runRestore(
            acquireGate = { true },
            recoverAndInitialize = {},
            lockWrites = { throw AssertionError("must not lock") },
        )

        assertEquals(RestoreStartupCoordinator.StartupState.Ready, state)
    }
}
