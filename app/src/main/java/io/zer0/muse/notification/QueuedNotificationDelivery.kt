package io.zer0.muse.notification

import io.zer0.common.Logger
import io.zer0.common.ProcessWriteGate
import io.zer0.common.resultOf
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal class QueuedNotificationDelivery<T>(
    private val loadDue: suspend (now: Long, limit: Int) -> List<Pending<T>>,
    private val enabled: suspend () -> Boolean,
    private val prepare: suspend (T) -> (() -> PostResult),
    private val record: suspend (T, expectedDueAt: Long, nextDueAt: Long) -> Unit,
    private val now: () -> Long = System::currentTimeMillis,
) {
    data class Pending<T>(val value: T, val dueAt: Long, val attempts: Int)

    enum class PostResult { HANDLED, RETRY, DEFERRED }

    private val drainLock = Mutex()

    suspend fun drain() = drainLock.withLock {
        val generation = ProcessWriteGate.generation
        if (!canDeliver(generation)) return@withLock
        for (notice in loadDue(now(), BATCH_SIZE)) {
            if (!canDeliver(generation)) break
            val post = prepare(notice.value)
            // Preparation can suspend while resolving the origin. Check the switch again before posting.
            if (!canDeliver(generation)) break
            val outcome = resultOf { post() }.onError { _, error ->
                Logger.w("QueuedNotification", "Notification post failed: ${error?.javaClass?.simpleName}")
            }.getOrNull() ?: PostResult.RETRY
            if (outcome == PostResult.DEFERRED || ProcessWriteGate.restoring || ProcessWriteGate.generation != generation) break
            val nextAt = if (outcome == PostResult.HANDLED) 0L else now() + retryDelay(notice.attempts)
            record(notice.value, notice.dueAt, nextAt)
        }
    }

    private suspend fun canDeliver(generation: Long): Boolean {
        if (ProcessWriteGate.restoring || ProcessWriteGate.generation != generation) return false
        return enabled() && !ProcessWriteGate.restoring && ProcessWriteGate.generation == generation
    }

    private companion object {
        const val BATCH_SIZE = 10
        fun retryDelay(attempts: Int): Long = minOf(30_000L * (1L shl attempts.coerceIn(0, 4)), 300_000L)
    }
}
