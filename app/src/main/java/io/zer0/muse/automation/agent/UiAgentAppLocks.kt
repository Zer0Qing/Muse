package io.zer0.muse.automation.agent

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeoutOrNull

// A second run must not relaunch the same app into a different display while it is in use.
internal class UiAgentAppLocks {
    private class Slot(val mutex: Mutex = Mutex(), var users: Int = 0)

    class Run internal constructor(val claimAdditionalApp: (String) -> Boolean)

    private val slots = mutableMapOf<String, Slot>()

    private fun reserve(packageName: String): Slot = synchronized(slots) {
        slots.getOrPut(packageName) { Slot() }.also { it.users++ }
    }

    private fun release(packageName: String, slot: Slot, acquired: Boolean) {
        if (acquired) slot.mutex.unlock()
        synchronized(slots) {
            if (--slot.users == 0) slots.remove(packageName)
        }
    }

    suspend fun <T> withApp(
        packageName: String?,
        timeoutMs: Long,
        onWaiting: () -> Unit,
        run: suspend (Run) -> T,
    ): T? {
        val primary = packageName?.let(::reserve)
        var acquired = false
        val additional = linkedMapOf<String, Slot>()
        try {
            if (primary != null) acquired = primary.mutex.tryLock()
            if (primary != null && !acquired) {
                onWaiting()
                val ready = withTimeoutOrNull(timeoutMs) {
                    primary.mutex.lock()
                    acquired = true
                    true
                }
                if (ready != true) return null
            }
            return run(Run claim@{ target ->
                if (target == packageName || target in additional) return@claim true
                val slot = reserve(target)
                // Waiting for a second app would let two runs hold each other's targets indefinitely.
                if (!slot.mutex.tryLock()) {
                    release(target, slot, acquired = false)
                    return@claim false
                }
                additional[target] = slot
                true
            })
        } finally {
            additional.forEach { (target, slot) -> release(target, slot, acquired = true) }
            if (packageName != null && primary != null) release(packageName, primary, acquired)
        }
    }
}
