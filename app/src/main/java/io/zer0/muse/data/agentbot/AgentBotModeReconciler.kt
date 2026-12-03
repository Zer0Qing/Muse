package io.zer0.muse.data.agentbot

import io.zer0.common.Logger

/** 启用时清理过期审批并汇总任务状态，运行结算由持有执行者状态的调度器处理。 */
class AgentBotModeReconciler(
    private val repository: AgentBotRepository,
    private val approvalService: ApprovalService = ApprovalService(repository),
) {

    /** 对账结果，供界面提示用户。 */
    data class Report(
        /** 可以继续执行的任务数。 */
        val resumable: Int = 0,
        /** 需要用户决定的任务数（结果不确定）。 */
        val needsUser: Int = 0,
        /** 已失效的审批数。 */
        val expiredApprovals: Int = 0,
        /** 未消费事件数（会被重新处理）。 */
        val pendingEvents: Int = 0,
    ) {
        val hasAnything: Boolean
            get() = resumable > 0 || needsUser > 0 || expiredApprovals > 0 || pendingEvents > 0
    }

    suspend fun reconcileOnEnable(botId: String): Report {
        val expired = approvalService.sweepExpired()

        val tasks = repository.listTasks(botId)
        val resumable = tasks.count {
            it.status == BotTaskStatus.QUEUED || it.status == BotTaskStatus.WAITING_RESOURCE
        }
        val pendingEvents = repository.pendingEvents(botId, Int.MAX_VALUE).size

        val report = Report(
            resumable = resumable,
            needsUser = tasks.count { it.status == BotTaskStatus.NEEDS_USER || it.status == BotTaskStatus.UNKNOWN },
            expiredApprovals = expired,
            pendingEvents = pendingEvents,
        )
        Logger.i(
            "ModeReconciler",
            "对账完成: 可继续=${report.resumable} 需确认=${report.needsUser} " +
                "过期审批=${report.expiredApprovals} 待处理事件=${report.pendingEvents}",
        )
        return report
    }
}
