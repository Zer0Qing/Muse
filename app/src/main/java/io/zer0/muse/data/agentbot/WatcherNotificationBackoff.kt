package io.zer0.muse.data.agentbot

/**
 * 跟进项通知失败后的退避与可见状态。
 *
 * 通知失败不代表跟进项已经处理完：在退避窗口内不重复打扰，
 * 但状态必须对用户可见，并且到期后仍可再次尝试。
 */
object WatcherNotificationBackoff {

    private val delaysMs = longArrayOf(30_000L, 2 * 60_000L, 10 * 60_000L)

    data class State(
        val attempts: Int,
        val nextRetryAtMs: Long,
        val paused: Boolean,
    ) {
        val visibleStatus: String
            get() = when {
                paused -> "通知已暂停"
                attempts > 0 -> "通知未送达，等待重试"
                else -> "通知待投递"
            }
    }

    fun firstFailure(nowMs: Long): State = State(
        attempts = 1,
        nextRetryAtMs = nowMs + delaysMs[0],
        paused = false,
    )

    fun next(previous: State, nowMs: Long, paused: Boolean): State {
        if (paused) return previous.copy(paused = true)
        val index = previous.attempts.coerceIn(0, delaysMs.lastIndex)
        return State(
            attempts = previous.attempts + 1,
            nextRetryAtMs = nowMs + delaysMs[index],
            paused = false,
        )
    }

    fun isDue(state: State, nowMs: Long): Boolean = !state.paused && nowMs >= state.nextRetryAtMs
}
