package io.zer0.muse.data.agentbot

import io.zer0.common.AppJson
import io.zer0.common.Logger
import io.zer0.common.resultOf
import kotlinx.serialization.Serializable
import java.util.UUID

private const val REMOTE_EXEC_OWNER_RETENTION_MS = 90L * 24 * 60 * 60 * 1000

/** Keeps compute execution ownership records separate from task state transitions. */
internal class AgentRemoteExecOwnerStore(
    private val eventDao: BotEventDao,
    private val now: () -> Long,
) {

    suspend fun record(nodeId: String, remoteRunId: String, botId: String, originSessionId: String, workspaceToken: String): Boolean {
        if (nodeId.isBlank() || remoteRunId.isBlank() || botId.isBlank() || originSessionId.isBlank()) return false
        eventDao.deleteConsumedBefore(BotEventKind.COMPUTE_EXEC_OWNER, now() - REMOTE_EXEC_OWNER_RETENTION_MS)
        val dedupeKey = key(nodeId, remoteRunId)
        val timestamp = now()
        val metadata = OwnerMetadata(nodeId, workspaceToken)
        eventDao.insertIgnore(
            BotEventEntity(
                eventId = UUID.randomUUID().toString(),
                botId = botId,
                originSessionId = originSessionId,
                runId = remoteRunId,
                kind = BotEventKind.COMPUTE_EXEC_OWNER,
                dedupeKey = dedupeKey,
                payloadRef = AppJson.encodeToString(OwnerMetadata.serializer(), metadata),
                createdAt = timestamp,
                consumedAt = timestamp,
            ),
        )
        val stored = eventDao.findByDedupeKey(dedupeKey) ?: return false
        return stored.kind == BotEventKind.COMPUTE_EXEC_OWNER && stored.ownerMetadata() == metadata &&
            stored.botId == botId && stored.originSessionId == originSessionId
    }

    suspend fun find(nodeId: String, remoteRunId: String): RemoteExecOwner? {
        if (nodeId.isBlank() || remoteRunId.isBlank()) return null
        val event = eventDao.findByDedupeKey(key(nodeId, remoteRunId))?.takeIf {
            it.kind == BotEventKind.COMPUTE_EXEC_OWNER &&
                it.runId == remoteRunId && it.botId.isNotBlank() && it.originSessionId.isNotBlank() &&
                it.createdAt >= now() - REMOTE_EXEC_OWNER_RETENTION_MS
        } ?: return null
        val metadata = event.ownerMetadata()?.takeIf { it.nodeId == nodeId } ?: return null
        return RemoteExecOwner(event.eventId, event.botId, event.originSessionId, metadata.workspaceToken)
    }

    suspend fun clear(nodeId: String, remoteRunId: String) {
        find(nodeId, remoteRunId)?.let { eventDao.deleteById(it.eventId) }
    }

    private fun key(nodeId: String, remoteRunId: String): String =
        "compute-exec-owner:" + io.zer0.muse.computenode.RemoteExecOwnerKey.digest(nodeId, remoteRunId)

    private fun BotEventEntity.ownerMetadata(): OwnerMetadata? {
        if (!payloadRef.startsWith("{")) return OwnerMetadata(payloadRef, "")
        return resultOf { AppJson.decodeFromString(OwnerMetadata.serializer(), payloadRef) }
            .onError { _, cause -> Logger.w("RemoteExecOwner", "Unable to read remote run ownership", cause) }
            .getOrNull()
    }

    @Serializable
    private data class OwnerMetadata(val nodeId: String, val workspaceToken: String)
}

internal data class RemoteExecOwner(
    val eventId: String,
    val botId: String,
    val originSessionId: String,
    val workspaceToken: String,
)
