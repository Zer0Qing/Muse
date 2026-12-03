package io.zer0.muse.data.agentbot

import android.content.Context
import io.zer0.common.Logger
import io.zer0.common.ProcessWriteGate
import io.zer0.common.resultOf
import io.zer0.muse.R
import io.zer0.muse.data.SettingsRepository
import io.zer0.muse.data.session.MuseDb
import io.zer0.muse.notification.MuseNotificationManager
import io.zer0.muse.notification.MuseNotificationTarget
import io.zer0.muse.notification.QueuedNotificationDelivery
import io.zer0.muse.tools.ToolDataPrivacy
import kotlinx.coroutines.flow.first

internal class RoutineWorkflowDelivery(
    private val db: MuseDb,
    private val publication: PublicationService,
    enabled: suspend () -> Boolean,
    private val notifications: Notifications,
    private val text: (RoutineWorkflowRun, RoutineWorkflowPlan) -> String,
    private val now: () -> Long = System::currentTimeMillis,
) {
    data class Notifications(
        val policy: suspend () -> String,
        val shouldQueue: (policy: String) -> Boolean,
        val post: (RoutineWorkflowRun, policy: String) -> QueuedNotificationDelivery.PostResult,
    )

    private val runs = db.routineWorkflowRunDao()
    private val notices = QueuedNotificationDelivery<RoutineWorkflowRun>(
        loadDue = { at, limit ->
            runs.listDueNotices(at, limit).map { QueuedNotificationDelivery.Pending(it, it.noticeDueAt, it.noticeAttempts) }
        },
        enabled = enabled,
        prepare = { run ->
            val session = db.sessionDao().getById(run.originSessionId)
            val policy = notifications.policy()
            val post: () -> QueuedNotificationDelivery.PostResult = {
                if (session.isRoutineWorkflowOrigin(run.botId) && RoutineWorkflowStatus.hasSummary(run.status)) {
                    notifications.post(run, policy)
                } else {
                    QueuedNotificationDelivery.PostResult.HANDLED
                }
            }
            post
        },
        record = { notice, expected, next -> runs.recordNoticeAttempt(notice.runId, expected, next) },
        now = now,
    )

    suspend fun tick() {
        val generation = ProcessWriteGate.generation
        if (ProcessWriteGate.restoring) return
        for (runId in runs.listPendingSummaries(limit = 10)) {
            if (ProcessWriteGate.restoring || ProcessWriteGate.generation != generation) return
            resultOf {
                val due = if (notifications.shouldQueue(notifications.policy())) now().coerceAtLeast(1L) else 0L
                publication.publishRoutineWorkflowSummary(runId, due, generation, text)
            }.onError { _, error ->
                Logger.w("RoutineWorkflow", "Could not publish summary: ${error?.javaClass?.simpleName}")
            }
        }
        notices.drain()
    }

    companion object {
        fun forApp(context: Context, db: MuseDb, publication: PublicationService, settings: SettingsRepository): RoutineWorkflowDelivery {
            val manager = MuseNotificationManager(context)
            return RoutineWorkflowDelivery(
                db = db,
                publication = publication,
                enabled = { settings.scheduleWorkEnabledFlow.first() },
                notifications = Notifications(
                    policy = { settings.notificationPolicyFlow.first() },
                    shouldQueue = manager::shouldPostCompletionNotice,
                    post = { run, policy ->
                        manager.postWorkflowCompletionNotice(
                            policy = policy,
                            runId = run.runId,
                            target = routineWorkflowNotificationTarget(run),
                            title = context.getString(
                                if (run.status == RoutineWorkflowStatus.PARTIAL) R.string.routine_workflow_notice_partial
                                else R.string.routine_workflow_notice_complete,
                            ),
                        )
                    },
                ),
                text = { run, plan ->
                    val title = ToolDataPrivacy.redactText(plan.title).trim().take(120)
                    val heading = if (run.status == RoutineWorkflowStatus.PARTIAL) {
                        context.getString(R.string.routine_workflow_summary_partial, title, run.skippedSteps)
                    } else {
                        context.getString(R.string.routine_workflow_summary_complete, title)
                    }
                    if (run.previousResult.isBlank()) heading else "$heading\n\n${run.previousResult}"
                },
            )
        }
    }
}

internal fun routineWorkflowNotificationTarget(run: RoutineWorkflowRun): MuseNotificationTarget =
    if (run.remoteAccess == null) MuseNotificationTarget.RoutineWorkflowResult(run.originSessionId, run.runId)
    else MuseNotificationTarget.Session(run.originSessionId)
