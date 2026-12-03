package io.zer0.muse.channel

import android.content.Context
import io.zer0.common.ProcessWriteGate
import io.zer0.muse.R
import io.zer0.muse.data.agentbot.AgentBotRepository
import io.zer0.muse.data.agentbot.BotRoutineEntity
import io.zer0.muse.data.agentbot.BotTaskScheduler
import io.zer0.muse.data.agentbot.BotTaskStatus
import io.zer0.muse.data.agentbot.RoutineWorkflowPlan
import io.zer0.muse.data.agentbot.RoutineWorkflowRun
import io.zer0.muse.data.agentbot.RoutineWorkflowShareSource
import io.zer0.muse.data.agentbot.RoutineWorkflowStatus
import io.zer0.muse.data.agentbot.StagedArtifactStore
import io.zer0.muse.data.agentbot.hasSameWorkflowPlan
import io.zer0.muse.data.agentbot.isScopedSkillRoutine
import io.zer0.muse.data.agentbot.isSkillBacked
import io.zer0.muse.data.agentbot.verifiedWorkflowArtifactMime
import io.zer0.muse.feature.FeatureFlags
import io.zer0.muse.tools.ToolDataPrivacy
import io.zer0.muse.workspace.WorkspaceManager
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import java.security.MessageDigest

internal data class ChannelWorkflowPreview(val ticket: ChannelWorkflowTicket, val routine: BotRoutineEntity, val input: String)
internal data class ChannelWorkflowResponse(val text: String, val resultGrant: ChannelWorkflowResultGrant? = null)

internal data class ChannelWorkflowFileResult(val source: RoutineWorkflowShareSource.File, val bytes: ByteArray)

internal enum class ChannelWorkflowApproval { STARTED, CHANGED, UNAVAILABLE }

internal class ChannelWorkflowService(
    private val context: Context,
    private val tickets: ChannelWorkflowTickets,
    private val channels: ChannelManager,
    private val repository: AgentBotRepository,
    private val scheduler: BotTaskScheduler,
    private val workspace: WorkspaceManager,
    private val now: () -> Long = System::currentTimeMillis,
) {
    fun observeTickets(config: ChannelConfig, from: String): Flow<List<ChannelWorkflowTicket>> = tickets.records.map { all ->
        all.filter { it.origin.matchesConversation(config, from) }.sortedByDescending { it.createdAt }
    }

    fun observeNoticeStates(): Flow<Map<String, ChannelWorkflowNoticeState>> = tickets.observeNoticeStates()

    suspend fun respond(
        inbound: ChannelInbox.Inbound,
        config: ChannelConfig,
        command: ChannelWorkflowCommand,
        generation: Long,
        assistantId: String,
    ): ChannelWorkflowResponse {
        val origin = ChannelWorkflowOrigin.from(inbound, config)
            ?: return response(R.string.channel_workflow_sender_unavailable)
        if (!isActive(origin) || ProcessWriteGate.generation != generation) return unavailable()
        val verifiedDirectSender = inbound.feishuWorkflowSender.takeUnless { origin.isGroup }.orEmpty()
        return when (command) {
            ChannelWorkflowCommand.Usage -> ChannelWorkflowResponse(workflowHelp(config))
            ChannelWorkflowCommand.InputTooLong -> response(R.string.channel_workflow_input_too_long)
            is ChannelWorkflowCommand.File -> response(R.string.channel_workflow_file_unavailable)
            is ChannelWorkflowCommand.Run -> submit(origin, inbound, command, generation, assistantId)
            is ChannelWorkflowCommand.Status -> ownedTicket(command.requestId, origin, verifiedDirectSender)
                ?.let { describe(it, includeResult = !origin.isGroup) } ?: unavailable()
            is ChannelWorkflowCommand.Cancel -> ownedTicket(command.requestId, origin, verifiedDirectSender)
                ?.let { cancel(it, origin, generation) } ?: unavailable()
        }
    }

    suspend fun readFileResult(
        inbound: ChannelInbox.Inbound,
        config: ChannelConfig,
        command: ChannelWorkflowCommand.File,
        generation: Long,
    ): ChannelWorkflowFileResult? {
        val source = approvedFileSource(inbound, config, command, generation) ?: return null
        val scope = workspace.sessionMountIds(source.sessionId)
        val bytes = if (source.generatedFile) {
            val generated = workspace.readGeneratedFile(source.targetRef, scope) ?: return null
            reviewedGeneratedWorkflowFile(source, generated)
        } else {
            val text = workspace.readTextSnapshot(source.targetRef, WorkspaceManager.MAX_READ_BYTES.toInt() / 4, scope) ?: return null
            reviewedWorkflowFileBytes(source, text)
        } ?: return null
        if (approvedFileSource(inbound, config, command, generation) != source) return null
        return ChannelWorkflowFileResult(source, bytes)
    }

    suspend fun canSendFileResult(
        inbound: ChannelInbox.Inbound,
        config: ChannelConfig,
        command: ChannelWorkflowCommand.File,
        generation: Long,
        expected: RoutineWorkflowShareSource.File,
    ): Boolean = approvedFileSource(inbound, config, command, generation) == expected

    private suspend fun approvedFileSource(
        inbound: ChannelInbox.Inbound,
        config: ChannelConfig,
        command: ChannelWorkflowCommand.File,
        generation: Long,
    ): RoutineWorkflowShareSource.File? {
        if (ProcessWriteGate.generation != generation) return null
        val requester = ChannelWorkflowOrigin.from(inbound, config)?.takeUnless { it.isGroup } ?: return null
        if (requester.platform == ChannelPlatform.FEISHU &&
            (!isFeishuWorkflowOpenId(requester.from) || inbound.feishuWorkflowSender != requester.from)
        ) return null
        val ticket = ownedTicket(command.requestId, requester, inbound.feishuWorkflowSender)
            ?.takeIf { it.approved && it.fileResultsApproved } ?: return null
        if (ChannelContactMetaStore.isAiPaused(requester.replyScope, requester.from) ||
            ChannelContactMetaStore.isAiPaused(ticket.origin.replyScope, ticket.origin.from)
        ) return null
        val source = repository.readRoutineWorkflowShareSource(ticket.id, command.fileName, ticket.access) as? RoutineWorkflowShareSource.File
        return source?.takeIf {
            it.contentHash.isNotBlank() && it.fileName == command.fileName &&
                ProcessWriteGate.generation == generation && isActive(requester) && isActive(ticket.origin)
        }
    }

    suspend fun maySendPreparedResult(
        inbound: ChannelInbox.Inbound,
        config: ChannelConfig,
        grant: ChannelWorkflowResultGrant?,
    ): Boolean {
        if (grant == null) return true
        val origin = ChannelWorkflowOrigin.from(inbound, config) ?: return false
        if (origin.isGroup) return false
        val verifiedDirectSender = inbound.feishuWorkflowSender
        val ticket = ownedTicket(grant.requestId, origin, verifiedDirectSender)?.takeIf { it.approved } ?: return false
        val summary = approvedSummary(ticket) ?: return false
        return grant.matches(ticket.id, summary.text) && ownedTicket(ticket.id, origin, verifiedDirectSender) == ticket
    }

    suspend fun preview(ticket: ChannelWorkflowTicket): ChannelWorkflowPreview? {
        if (!isActive(ticket.origin) || !ticket.canDecide(now()) || tickets.get(ticket.id) != ticket) return null
        val routine = availableRoutine(ticket.routineId, ticket.assistantId) ?: return null
        val input = tickets.input(ticket) ?: return null
        return ChannelWorkflowPreview(ticket, routine, input)
    }

    suspend fun approve(expected: ChannelWorkflowPreview, canConfirm: () -> Boolean): ChannelWorkflowApproval {
        val generation = ProcessWriteGate.generation
        if (!canConfirm()) return ChannelWorkflowApproval.UNAVAILABLE
        val latest = preview(expected.ticket) ?: return ChannelWorkflowApproval.UNAVAILABLE
        if (!latest.routine.hasSameWorkflowPlan(expected.routine) || latest.input != expected.input) {
            return ChannelWorkflowApproval.CHANGED
        }
        val starting = tickets.move(
            latest.ticket, ChannelWorkflowTicketState.APPROVING, generation,
            queueCompletionNotice = true, approveFileResults = true,
        ) {
            canConfirm() && isActive(latest.ticket.origin)
        } ?: return ChannelWorkflowApproval.UNAVAILABLE
        if (!canConfirm() || !isActive(starting.origin)) {
            tickets.move(starting, ChannelWorkflowTicketState.FAILED, generation)
            return ChannelWorkflowApproval.UNAVAILABLE
        }
        val run = repository.startRemoteRoutineWorkflow(latest.routine, latest.input, starting.id, starting.access, generation)
        tickets.move(
            starting,
            if (run == null) ChannelWorkflowTicketState.FAILED else ChannelWorkflowTicketState.STARTED,
            generation,
        )
        if (run == null) return ChannelWorkflowApproval.UNAVAILABLE
        scheduler.requestImmediateTick()
        return ChannelWorkflowApproval.STARTED
    }

    suspend fun deny(ticket: ChannelWorkflowTicket): Boolean =
        tickets.move(ticket, ChannelWorkflowTicketState.DENIED, ProcessWriteGate.generation) != null

    suspend fun localRun(ticket: ChannelWorkflowTicket): String? =
        if (ticket.approved && isActive(ticket.origin)) {
            repository.getRemoteRoutineWorkflow(ticket.id, ticket.access)?.originSessionId
        } else {
            null
        }

    private suspend fun submit(
        origin: ChannelWorkflowOrigin,
        inbound: ChannelInbox.Inbound,
        command: ChannelWorkflowCommand.Run,
        generation: Long,
        assistantId: String,
    ): ChannelWorkflowResponse {
        if (command.input.length > RoutineWorkflowPlan.MAX_VALUE_LENGTH) return response(R.string.channel_workflow_input_too_long)
        if (availableRoutine(command.routineId, assistantId) == null) return response(R.string.channel_workflow_template_unavailable)
        if (!isActive(origin)) return unavailable()
        val ticket = tickets.submit(
            origin, inbound.sourceEventId.ifBlank { inbound.dispatchId }, assistantId, command.routineId,
            ToolDataPrivacy.redactText(command.input), generation,
        ) ?: return response(R.string.channel_workflow_queue_unavailable)
        return describe(ticket)
    }

    private suspend fun ownedTicket(
        id: String,
        origin: ChannelWorkflowOrigin,
        verifiedDirectSender: String,
    ): ChannelWorkflowTicket? = tickets.getOwned(id, origin, verifiedDirectSender)
        ?.takeIf { isActive(origin) && isActive(it.origin) }

    private suspend fun cancel(ticket: ChannelWorkflowTicket, caller: ChannelWorkflowOrigin, generation: Long): ChannelWorkflowResponse {
        val run = repository.getRemoteRoutineWorkflow(ticket.id, ticket.access)
        if (run != null && (RoutineWorkflowStatus.hasSummary(run.status) || run.status == RoutineWorkflowStatus.CANCELLED)) {
            return describe(ticket)
        }
        val canceled = tickets.move(ticket, ChannelWorkflowTicketState.CANCELED, generation) {
            isActive(ticket.origin) && isActive(caller)
        } ?: return tickets.getOwned(ticket.id, ticket.origin)?.takeIf { isActive(caller) }?.let { describe(it) } ?: unavailable()
        if (run != null) repository.requestRoutineWorkflowStop(run)
        scheduler.requestImmediateTick()
        return describe(canceled)
    }

    private suspend fun describe(ticket: ChannelWorkflowTicket, includeResult: Boolean = false): ChannelWorkflowResponse {
        if (!isActive(ticket.origin) || tickets.getOwned(ticket.id, ticket.origin) != ticket) return unavailable()
        val run = repository.getRemoteRoutineWorkflow(ticket.id, ticket.access)
        val state = when {
            run == null -> response(unstartedStatus(ticket))
            ticket.state == ChannelWorkflowTicketState.CANCELED && !RoutineWorkflowStatus.hasSummary(run.status) &&
                run.status != RoutineWorkflowStatus.CANCELLED ->
                response(R.string.channel_workflow_stopping)
            ticket.state == ChannelWorkflowTicketState.CANCELED -> response(R.string.channel_workflow_canceled)
            else -> describeRun(ticket, run, includeResult)
        }
        if (!isActive(ticket.origin) || tickets.getOwned(ticket.id, ticket.origin) != ticket) return unavailable()
        return state.copy(text = context.getString(R.string.channel_workflow_status_reply, ticket.id, state.text))
    }

    private suspend fun describeRun(ticket: ChannelWorkflowTicket, run: RoutineWorkflowRun, includeResult: Boolean): ChannelWorkflowResponse {
        val state = when {
            RoutineWorkflowStatus.hasSummary(run.status) -> {
                if (run.summaryPending) return response(R.string.channel_workflow_result_pending)
                val status = response(
                    if (run.status == RoutineWorkflowStatus.PARTIAL) R.string.channel_workflow_partial else R.string.channel_workflow_completed,
                )
                if (!includeResult) {
                    return if (ticket.origin.isGroup && ticket.approved) {
                        status.copy(text = "${status.text}\n${context.getString(R.string.channel_workflow_group_result_hint)}")
                    } else {
                        status
                    }
                }
                val summary = approvedSummary(ticket)?.text?.takeIf(String::isNotBlank)
                return if (summary == null) status else ChannelWorkflowResponse(
                    "${status.text}\n\n$summary",
                    ChannelWorkflowResultGrant(ticket.id, channelWorkflowSummaryDigest(summary)),
                )
            }
            run.status == RoutineWorkflowStatus.CANCELLED -> R.string.channel_workflow_canceled
            run.status == RoutineWorkflowStatus.STOPPING -> R.string.channel_workflow_stopping
            run.status in setOf(RoutineWorkflowStatus.PAUSED, RoutineWorkflowStatus.NEEDS_REVIEW) ->
                R.string.channel_workflow_action_needed
            run.status == RoutineWorkflowStatus.RUNNING -> when (repository.remoteRoutineStepStatus(run)?.status) {
                BotTaskStatus.WAITING_APPROVAL, BotTaskStatus.NEEDS_USER -> R.string.channel_workflow_action_needed
                BotTaskStatus.QUEUED, BotTaskStatus.WAITING_RESOURCE -> R.string.channel_workflow_queued
                else -> R.string.channel_workflow_running
            }
            else -> R.string.channel_workflow_not_started
        }
        return response(state)
    }

    private suspend fun approvedSummary(ticket: ChannelWorkflowTicket): RoutineWorkflowShareSource.Summary? =
        if (ticket.approved) {
            repository.readRoutineWorkflowShareSource(ticket.id, fileName = null, expectedAccess = ticket.access)
                as? RoutineWorkflowShareSource.Summary
        } else {
            null
        }

    private fun unstartedStatus(ticket: ChannelWorkflowTicket): Int = when (ticket.state) {
        ChannelWorkflowTicketState.PENDING ->
            if (ticket.canDecide(now())) R.string.channel_workflow_awaiting else R.string.channel_workflow_expired
        ChannelWorkflowTicketState.DENIED -> R.string.channel_workflow_denied
        ChannelWorkflowTicketState.CANCELED -> R.string.channel_workflow_canceled
        ChannelWorkflowTicketState.APPROVING ->
            if (ticket.worker == tickets.worker && ticket.approvalGeneration == ProcessWriteGate.generation) {
                R.string.channel_workflow_queued
            } else {
                R.string.channel_workflow_not_started
            }
        ChannelWorkflowTicketState.STARTED, ChannelWorkflowTicketState.FAILED -> R.string.channel_workflow_not_started
    }

    private suspend fun availableRoutine(id: String, assistantId: String): BotRoutineEntity? =
        repository.getRoutine(id)?.takeIf {
            it.botId == assistantId && it.enabled && it.runStepByStep && !it.isSkillBacked && !it.isScopedSkillRoutine &&
                RoutineWorkflowPlan.isValid(RoutineWorkflowPlan.stepsFrom(it.stepsSummary))
        }

    private fun isActive(origin: ChannelWorkflowOrigin): Boolean =
        FeatureFlags.AGENT_BOT && !ProcessWriteGate.restoring && channels.channels.value.any(origin::allows)

    private fun response(res: Int): ChannelWorkflowResponse = ChannelWorkflowResponse(context.getString(res))

    fun workflowHelp(config: ChannelConfig): String = buildString {
        append(context.getString(R.string.channel_workflow_help))
        if (config.platform == ChannelPlatform.FEISHU) appendLine().append(context.getString(R.string.channel_workflow_group_help))
    }

    private fun unavailable(): ChannelWorkflowResponse = response(R.string.channel_workflow_unavailable)
}

internal fun reviewedWorkflowFileBytes(source: RoutineWorkflowShareSource.File, text: String): ByteArray? {
    if (source.contentHash.isBlank() || StagedArtifactStore.hashOf(text) != source.contentHash) return null
    if (ToolDataPrivacy.redactText(text) != text || ToolDataPrivacy.redactText(source.fileName) != source.fileName) return null
    return text.encodeToByteArray()
}

internal fun reviewedGeneratedWorkflowFile(source: RoutineWorkflowShareSource.File, bytes: ByteArray): ByteArray? = bytes.takeIf {
    verifiedWorkflowArtifactMime(source, it) != null
}

internal fun channelWorkflowSummaryDigest(text: String): String = MessageDigest.getInstance("SHA-256")
    .digest(text.encodeToByteArray()).joinToString("") { "%02x".format(it) }

internal fun ChannelWorkflowResultGrant.matches(id: String, text: String): Boolean =
    id == requestId && channelWorkflowSummaryDigest(text) == summaryDigest
