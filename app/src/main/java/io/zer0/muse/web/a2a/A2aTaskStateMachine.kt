package io.zer0.muse.web.a2a

/**
 * A2A 任务状态机：WORKING → COMMITTING → COMPLETED/FAILED，取消只在 WORKING 争抢。
 * 普通 record 不得覆盖终态；完成只在消息事务提交成功后发布。
 */
internal object A2aTaskStateMachine {

    enum class Phase { WORKING, COMMITTING, COMPLETED, FAILED, CANCELED }

    /** 取得提交权：只有 WORKING 能进入 COMMITTING。 */
    fun beginCommit(current: Phase): Boolean = current == Phase.WORKING

    /** 取消只能抢 WORKING；进入 COMMITTING 后由提交方决定终态。 */
    fun tryCancel(current: Phase): Boolean = current == Phase.WORKING

    fun commitSucceeded(): Phase = Phase.COMPLETED
    fun commitFailed(): Phase = Phase.FAILED

    fun isTerminal(phase: Phase): Boolean = phase in setOf(Phase.COMPLETED, Phase.FAILED, Phase.CANCELED)

    fun fromTaskState(state: String): Phase = when (state) {
        A2aTaskState.WORKING -> Phase.WORKING
        A2aTaskState.COMMITTING -> Phase.COMMITTING
        A2aTaskState.COMPLETED -> Phase.COMPLETED
        A2aTaskState.FAILED -> Phase.FAILED
        A2aTaskState.CANCELED -> Phase.CANCELED
        else -> Phase.FAILED
    }
}
