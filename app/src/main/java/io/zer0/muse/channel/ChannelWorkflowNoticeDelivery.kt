package io.zer0.muse.channel

import android.content.Context
import io.zer0.common.Logger
import io.zer0.common.ProcessWriteGate
import io.zer0.common.resultOf
import io.zer0.muse.R
import io.zer0.muse.data.agentbot.AgentBotRepository
import io.zer0.muse.data.agentbot.RoutineWorkflowRun
import io.zer0.muse.data.agentbot.RoutineWorkflowStatus
import io.zer0.muse.data.agentbot.remoteAccess
import io.zer0.muse.feature.FeatureFlags
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal class ChannelWorkflowNoticeDelivery(
    private val context: Context,
    private val tickets: ChannelWorkflowTickets,
    private val channels: ChannelManager,
    private val repository: AgentBotRepository,
    private val enabled: suspend () -> Boolean,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val drainLock = Mutex()

    suspend fun tick() = drainLock.withLock {
        val generation = ProcessWriteGate.generation
        if (!canDeliver(generation)) return@withLock
        val pending = tickets.completionNotices(now()).filter { request ->
            if (request.notice.state == ChannelWorkflowNoticeState.SENDING) {
                // A previous attempt stopped between claiming and recording the receipt.
                tickets.updateCompletionNotice(request, request.notice.copy(state = ChannelWorkflowNoticeState.UNKNOWN), generation)
                false
            } else {
                replyOptions(request.ticket.origin) != null
            }
        }
        if (pending.isEmpty() || !canDeliver(generation)) return@withLock
        val published = repository.listPublishedRemoteRoutineWorkflows(CHANNEL_WORKFLOW_OWNER, pending.map { it.ticket.id })
            .associateBy(RoutineWorkflowRun::runId)
        for ((request, run) in pending.mapNotNull { request ->
            published[request.ticket.id]?.takeIf { it.remoteAccess == request.ticket.access }?.let { request to it }
        }.take(MAX_BATCH_SIZE)) {
            if (!canDeliver(generation)) break
            send(request, run, generation)
        }
    }

    private suspend fun send(request: ChannelWorkflowNoticeRequest, run: RoutineWorkflowRun, generation: Long) {
        val origin = request.ticket.origin
        val status = context.getString(
            if (run.status == RoutineWorkflowStatus.PARTIAL) R.string.channel_workflow_partial else R.string.channel_workflow_completed,
        )
        val state = if (origin.isGroup) "$status\n${context.getString(R.string.channel_workflow_group_result_hint)}" else status
        val text = context.getString(R.string.channel_workflow_status_reply, request.ticket.id, state)
        val inFlight = request.notice.copy(state = ChannelWorkflowNoticeState.SENDING, attempts = request.notice.attempts + 1)
        if (!tickets.updateCompletionNotice(request, inFlight, generation) { replyOptions(origin) != null }) return
        val claimed = request.copy(notice = inFlight)
        val options = if (canDeliver(generation)) replyOptions(origin) else null
        if (options == null) {
            tickets.updateCompletionNotice(claimed, request.notice, generation)
            return
        }
        val receipt = resultOf { channels.sendTextWithOptions(origin.channelId, text, options) }
            .onError { _, cause -> Logger.w("ChannelWorkflowNotice", "Missing send receipt: ${cause?.javaClass?.simpleName}") }
            .getOrNull()
        val next = when {
            receipt == null || receipt.deliveryUncertain -> inFlight.copy(state = ChannelWorkflowNoticeState.UNKNOWN)
            receipt.ok -> inFlight.copy(state = ChannelWorkflowNoticeState.SENT)
            receipt.replyRouteChanged -> request.notice
            inFlight.attempts >= MAX_ATTEMPTS -> inFlight.copy(state = ChannelWorkflowNoticeState.FAILED)
            else -> inFlight.copy(
                state = ChannelWorkflowNoticeState.PENDING,
                nextAttemptAt = now() + minOf(30_000L shl (inFlight.attempts - 1), 300_000L),
            )
        }
        tickets.updateCompletionNotice(claimed, next, generation)
    }

    private fun replyOptions(origin: ChannelWorkflowOrigin): ChannelSendOptions? {
        if (channels.channels.value.none(origin::allows) || ChannelContactMetaStore.isAiPaused(origin.replyScope, origin.from)) return null
        val contextToken = if (origin.platform == ChannelPlatform.WECLAW) {
            WeClawContextCache.get(origin.replyScope, origin.from) ?: return null
        } else {
            null
        }
        return ChannelSendOptions(
            targetOverride = origin.from,
            contextTokenOverride = contextToken,
            expectedReplyRouteId = origin.routeId,
            automaticReply = true,
        )
    }

    private suspend fun canDeliver(generation: Long): Boolean =
        FeatureFlags.AGENT_BOT && !ProcessWriteGate.restoring && ProcessWriteGate.generation == generation &&
            enabled() && !ProcessWriteGate.restoring && ProcessWriteGate.generation == generation

    private companion object {
        const val MAX_BATCH_SIZE = 10
        const val MAX_ATTEMPTS = 6
    }
}
