package io.zer0.muse.channel

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import io.zer0.common.AppJson
import io.zer0.common.ProcessWriteGate
import io.zer0.muse.data.SecureKeyStore
import io.zer0.muse.data.agentbot.RemoteRoutineAccess
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import java.util.UUID

private val Context.channelWorkflowPreferences by preferencesDataStore(name = "channel_workflow_requests")
internal const val CHANNEL_WORKFLOW_OWNER = "muse-channel-workflow"
private const val CHANNEL_WORKFLOW_APPROVAL_MS = 5 * 60 * 1000L
private const val CHANNEL_WORKFLOW_PENDING_LIMIT = 3
private const val CHANNEL_WORKFLOW_RECEIPT_LIMIT = 512

internal sealed interface ChannelWorkflowCommand {
    data class Run(val routineId: String, val input: String) : ChannelWorkflowCommand
    data class Status(val requestId: String) : ChannelWorkflowCommand
    data class Cancel(val requestId: String) : ChannelWorkflowCommand
    data class File(val requestId: String, val fileName: String) : ChannelWorkflowCommand
    data object Usage : ChannelWorkflowCommand
    data object InputTooLong : ChannelWorkflowCommand
}

private val workflowIdentifier = Regex("[a-zA-Z0-9_-]{1,80}")

internal fun ChannelPlatform.supportsWorkflowCommands(): Boolean = this == ChannelPlatform.FEISHU || this == ChannelPlatform.WECLAW
internal fun String.supportsWorkflowCommands(): Boolean = this == ChannelPlatform.FEISHU.name || this == ChannelPlatform.WECLAW.name

internal fun parseChannelWorkflowCommand(text: String): ChannelWorkflowCommand? {
    val trimmed = text.trim()
    val command = trimmed.takeWhile { !it.isWhitespace() }
    val arguments = trimmed.drop(command.length).trimStart()
    val id = arguments.takeWhile { !it.isWhitespace() }
    val input = arguments.drop(id.length).trimStart()
    return when (command.lowercase()) {
        "/workflow" -> if (id.matches(workflowIdentifier)) ChannelWorkflowCommand.Run(id, input) else ChannelWorkflowCommand.Usage
        "/task" -> if (id.matches(workflowIdentifier) && input.isEmpty()) ChannelWorkflowCommand.Status(id) else ChannelWorkflowCommand.Usage
        "/cancel-task" -> if (id.matches(workflowIdentifier) && input.isEmpty()) ChannelWorkflowCommand.Cancel(id) else ChannelWorkflowCommand.Usage
        "/task-file" -> if (id.matches(workflowIdentifier) && validWorkflowFileName(input)) {
            ChannelWorkflowCommand.File(id, input)
        } else {
            ChannelWorkflowCommand.Usage
        }
        else -> null
    }
}

private fun validWorkflowFileName(name: String): Boolean =
    name.length in 1..160 && name != "." && name != ".." && name.none { it.isISOControl() || it in "/\\:" }

@Serializable
@OptIn(ExperimentalSerializationApi::class)
internal data class ChannelWorkflowOrigin(
    val platform: ChannelPlatform,
    val channelId: String,
    val routeId: String,
    val from: String,
    // Keep the serialized private origin stable for persisted workflow scopes and request IDs.
    @EncodeDefault(EncodeDefault.Mode.NEVER) val groupSenderId: String = "",
) {
    val replyScope: String get() = channelReplyScope(channelId, routeId)
    val scopeId: String get() = UUID.nameUUIDFromBytes(AppJson.encodeToString(serializer(), this).encodeToByteArray()).toString()
    val isGroup: Boolean get() = groupSenderId.isNotBlank()

    fun matchesConversation(config: ChannelConfig, peer: String): Boolean =
        peer == from && config.id == channelId && config.platform == platform && config.replyRouteId == routeId

    fun allows(config: ChannelConfig): Boolean = matchesConversation(config, from) &&
        config.enabled && config.autoReply && ChannelPolicy.allows(config, from) &&
        (!isGroup || config.policyMode != ChannelPolicy.MODE_DENYLIST || ChannelPolicy.allows(config, groupSenderId))

    fun permits(requester: ChannelWorkflowOrigin, verifiedDirectSender: String): Boolean =
        this == requester ||
            (isGroup && platform == ChannelPlatform.FEISHU && !requester.isGroup &&
                platform == requester.platform && channelId == requester.channelId && routeId == requester.routeId &&
                groupSenderId == requester.from && groupSenderId == verifiedDirectSender)

    companion object {
        fun from(inbound: ChannelInbox.Inbound, config: ChannelConfig): ChannelWorkflowOrigin? {
            if (inbound.from.isBlank() || !config.platform.supportsWorkflowCommands() ||
                inbound.sourceChannelId != config.id || inbound.platform != config.platform.name ||
                inbound.replyRouteId != config.replyRouteId
            ) return null
            if (inbound.isGroup) {
                if (config.platform != ChannelPlatform.FEISHU || !isFeishuWorkflowGroupId(inbound.from) ||
                    !isFeishuWorkflowOpenId(inbound.feishuWorkflowSender)
                ) return null
                return ChannelWorkflowOrigin(config.platform, config.id, config.replyRouteId, inbound.from, inbound.feishuWorkflowSender)
            }
            if (inbound.from.startsWith("group:") || (config.platform == ChannelPlatform.FEISHU && isFeishuWorkflowGroupId(inbound.from))) {
                return null
            }
            return ChannelWorkflowOrigin(config.platform, config.id, config.replyRouteId, inbound.from)
        }
    }
}

@Serializable
internal enum class ChannelWorkflowTicketState {
    PENDING, APPROVING, STARTED, DENIED, CANCELED, FAILED
}

@Serializable
data class ChannelWorkflowResultGrant(val requestId: String, val summaryDigest: String)

@Serializable
data class ChannelWorkflowFileGrant(val reviewKey: String, val contentHash: String)

@Serializable
internal data class ChannelWorkflowTicket(
    val id: String,
    val origin: ChannelWorkflowOrigin,
    val assistantId: String,
    val routineId: String,
    val protectedInput: String,
    val createdAt: Long,
    val state: ChannelWorkflowTicketState = ChannelWorkflowTicketState.PENDING,
    val worker: String = "",
    val approvalGeneration: Long = -1L,
    val fileResultsApproved: Boolean = false,
) {
    val access: RemoteRoutineAccess get() = RemoteRoutineAccess(CHANNEL_WORKFLOW_OWNER, origin.scopeId, id)
    val approvalDeadline: Long get() = createdAt + CHANNEL_WORKFLOW_APPROVAL_MS
    val approved: Boolean get() = state == ChannelWorkflowTicketState.APPROVING || state == ChannelWorkflowTicketState.STARTED
    fun canDecide(now: Long): Boolean = state == ChannelWorkflowTicketState.PENDING && now < approvalDeadline
}

@Serializable
internal enum class ChannelWorkflowNoticeState { PENDING, SENDING, SENT, UNKNOWN, FAILED }

@Serializable
internal data class ChannelWorkflowNotice(
    val state: ChannelWorkflowNoticeState = ChannelWorkflowNoticeState.PENDING,
    val attempts: Int = 0,
    val nextAttemptAt: Long = 0,
)

internal data class ChannelWorkflowNoticeRequest(val ticket: ChannelWorkflowTicket, val notice: ChannelWorkflowNotice)

internal class ChannelWorkflowTickets(
    private val store: DataStore<Preferences>,
    private val now: () -> Long = System::currentTimeMillis,
    private val encrypt: suspend (String) -> String = SecureKeyStore::encrypt,
    private val decrypt: suspend (String) -> String = SecureKeyStore::decrypt,
    val worker: String = UUID.randomUUID().toString(),
) {
    constructor(context: Context) : this(context.applicationContext.channelWorkflowPreferences)

    val records: Flow<List<ChannelWorkflowTicket>> = store.data.map(::read)

    suspend fun get(id: String): ChannelWorkflowTicket? = readTicket(store.data.first(), id)
    suspend fun getOwned(
        id: String,
        origin: ChannelWorkflowOrigin,
        verifiedDirectSender: String = "",
    ): ChannelWorkflowTicket? = get(id)?.takeIf { it.origin.permits(origin, verifiedDirectSender) }

    suspend fun authorizes(access: RemoteRoutineAccess, configs: List<ChannelConfig>): Boolean {
        if (access.owner != CHANNEL_WORKFLOW_OWNER || ProcessWriteGate.restoring) return false
        val ticket = get(access.grant) ?: return false
        return ticket.approved && ticket.access == access && configs.any(ticket.origin::allows)
    }

    suspend fun input(ticket: ChannelWorkflowTicket): String? =
        if (ticket.protectedInput.isEmpty()) "" else decrypt(ticket.protectedInput).takeIf(String::isNotBlank)

    fun observeNoticeStates(): Flow<Map<String, ChannelWorkflowNoticeState>> = store.data.map { preferences ->
        preferences.asMap().keys.mapNotNull { key ->
            val id = key.name.removePrefix(NOTICE_PREFIX)
            if (id == key.name) null else readNotice(preferences, id)?.let { id to it.state }
        }.toMap()
    }

    suspend fun completionNotices(at: Long): List<ChannelWorkflowNoticeRequest> {
        val preferences = store.data.first()
        return read(preferences).filter(ChannelWorkflowTicket::approved).mapNotNull { ticket ->
            val notice = readNotice(preferences, ticket.id) ?: return@mapNotNull null
            val ready = notice.state == ChannelWorkflowNoticeState.PENDING && notice.nextAttemptAt <= at
            if (ready || notice.state == ChannelWorkflowNoticeState.SENDING) ChannelWorkflowNoticeRequest(ticket, notice) else null
        }.sortedBy { it.notice.nextAttemptAt }
    }

    suspend fun updateCompletionNotice(
        request: ChannelWorkflowNoticeRequest,
        next: ChannelWorkflowNotice,
        generation: Long,
        canProceed: () -> Boolean = { true },
    ): Boolean {
        var changed = false
        store.edit { preferences ->
            if (!canWrite(generation) || !canProceed()) return@edit
            val id = request.ticket.id
            val ticket = readTicket(preferences, id) ?: return@edit
            if (!ticket.approved || ticket.access != request.ticket.access || readNotice(preferences, id) != request.notice) return@edit
            writeNotice(preferences, id, next)
            changed = true
        }
        return changed
    }

    suspend fun submit(
        origin: ChannelWorkflowOrigin,
        dispatch: String,
        assistantId: String,
        routineId: String,
        input: String,
        generation: Long,
    ): ChannelWorkflowTicket? {
        if (dispatch.isBlank() || !canWrite(generation)) return null
        val id = UUID.nameUUIDFromBytes("channel-workflow:${origin.scopeId}:$dispatch".encodeToByteArray()).toString()
        val existing = get(id)
        if (existing != null) return existing.takeIf { it.origin == origin }
        val encrypted = if (input.isEmpty()) "" else encrypt(input).also {
            check(it.isNotBlank() && it != input) { "Unable to protect the channel request input" }
        }
        val updated = store.edit { preferences ->
            if (!canWrite(generation)) return@edit
            val records = read(preferences)
            val time = now()
            if (records.any { it.id == id } || records.size >= CHANNEL_WORKFLOW_RECEIPT_LIMIT ||
                records.count { it.origin == origin && it.canDecide(time) } >= CHANNEL_WORKFLOW_PENDING_LIMIT
            ) return@edit
            write(preferences, ChannelWorkflowTicket(id, origin, assistantId, routineId, encrypted, time))
        }
        return readTicket(updated, id)?.takeIf { it.origin == origin }
    }

    suspend fun move(
        expected: ChannelWorkflowTicket,
        to: ChannelWorkflowTicketState,
        generation: Long,
        queueCompletionNotice: Boolean = false,
        approveFileResults: Boolean = false,
        canProceed: () -> Boolean = { true },
    ): ChannelWorkflowTicket? {
        var changed: ChannelWorkflowTicket? = null
        store.edit { preferences ->
            if (!canWrite(generation) || !canProceed()) return@edit
            val current = readTicket(preferences, expected.id) ?: return@edit
            if (current != expected) return@edit
            val allowed = when (current.state) {
                ChannelWorkflowTicketState.PENDING -> current.canDecide(now()) &&
                    to in setOf(ChannelWorkflowTicketState.APPROVING, ChannelWorkflowTicketState.CANCELED, ChannelWorkflowTicketState.DENIED)
                ChannelWorkflowTicketState.APPROVING -> to in setOf(
                    ChannelWorkflowTicketState.CANCELED, ChannelWorkflowTicketState.STARTED, ChannelWorkflowTicketState.FAILED,
                )
                ChannelWorkflowTicketState.STARTED -> to == ChannelWorkflowTicketState.CANCELED
                ChannelWorkflowTicketState.DENIED, ChannelWorkflowTicketState.CANCELED, ChannelWorkflowTicketState.FAILED -> false
            }
            if (!allowed) return@edit
            val next = current.copy(
                state = to,
                worker = if (to == ChannelWorkflowTicketState.APPROVING) worker else current.worker,
                approvalGeneration = if (to == ChannelWorkflowTicketState.APPROVING) generation else current.approvalGeneration,
                protectedInput = if (to == ChannelWorkflowTicketState.APPROVING) current.protectedInput else "",
                fileResultsApproved = current.fileResultsApproved || (to == ChannelWorkflowTicketState.APPROVING && approveFileResults),
            )
            write(preferences, next)
            if (to == ChannelWorkflowTicketState.APPROVING && queueCompletionNotice) {
                writeNotice(preferences, current.id, ChannelWorkflowNotice())
            }
            changed = next
        }
        return changed
    }

    private fun read(preferences: Preferences): List<ChannelWorkflowTicket> = preferences.asMap().keys
        .filter { it.name.startsWith("request.") }
        .mapNotNull { readTicket(preferences, it.name.removePrefix("request.")) }

    private fun readTicket(preferences: Preferences, id: String): ChannelWorkflowTicket? =
        preferences[key(id)]?.let { AppJson.decodeFromString(ChannelWorkflowTicket.serializer(), it) }?.takeIf { it.id == id }

    private fun write(preferences: androidx.datastore.preferences.core.MutablePreferences, ticket: ChannelWorkflowTicket) {
        preferences[key(ticket.id)] = AppJson.encodeToString(ChannelWorkflowTicket.serializer(), ticket)
    }

    private fun key(id: String) = stringPreferencesKey("request.$id")

    private fun readNotice(preferences: Preferences, id: String): ChannelWorkflowNotice? =
        preferences[stringPreferencesKey("$NOTICE_PREFIX$id")]?.let { AppJson.decodeFromString(ChannelWorkflowNotice.serializer(), it) }

    private fun writeNotice(
        preferences: androidx.datastore.preferences.core.MutablePreferences,
        id: String,
        notice: ChannelWorkflowNotice,
    ) {
        preferences[stringPreferencesKey("$NOTICE_PREFIX$id")] = AppJson.encodeToString(ChannelWorkflowNotice.serializer(), notice)
    }

    private fun canWrite(generation: Long): Boolean = !ProcessWriteGate.restoring && generation == ProcessWriteGate.generation

    private companion object {
        const val NOTICE_PREFIX = "notice."
    }
}
