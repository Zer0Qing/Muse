package io.zer0.muse.channel

import android.content.Context
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.zer0.common.AppJson
import io.zer0.common.Hashing
import io.zer0.common.ProcessWriteGate
import io.zer0.muse.R
import io.zer0.muse.data.agentbot.AgentBotRepository
import io.zer0.muse.data.agentbot.RoutineWorkflowRun
import io.zer0.muse.data.agentbot.RoutineWorkflowShareSource
import io.zer0.muse.data.agentbot.RoutineWorkflowStatus
import io.zer0.muse.data.agentbot.StagedArtifactStore
import io.zer0.muse.workspace.WorkspaceManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.Base64
import java.util.UUID

class ChannelWorkflowTicketsTest {
    @get:Rule val temp = TemporaryFolder()
    private val config = ChannelConfig("feed", ChannelPlatform.FEISHU, autoReply = true, replyRouteId = "account-a")
    private val origin = ChannelWorkflowOrigin(config.platform, config.id, config.replyRouteId, "peer")
    private val groupEvent = ChannelInbox.Inbound(
        platform = "FEISHU",
        from = "oc_group",
        sourceChannelId = config.id,
        replyRouteId = config.replyRouteId,
        isGroup = true,
        feishuWorkflowSender = "ou_member",
    )
    private val generation: Long get() = ProcessWriteGate.generation
    private var clock = 1_000_000L

    @Test
    fun expectsExactWorkflowCommandsAndPrivateAuthenticatedOrigins() {
        assertEquals(ChannelWorkflowCommand.Run("routine-id", "line 1\nline 2"), parseChannelWorkflowCommand("/workflow routine-id line 1\nline 2"))
        assertEquals(ChannelWorkflowCommand.Status("request-id"), parseChannelWorkflowCommand("/task request-id"))
        assertEquals(ChannelWorkflowCommand.Cancel("request-id"), parseChannelWorkflowCommand("/cancel-task request-id"))
        assertEquals(ChannelWorkflowCommand.File("request-id", "会议 纪要.md"), parseChannelWorkflowCommand("/task-file request-id 会议 纪要.md"))
        assertEquals(ChannelWorkflowCommand.Usage, parseChannelWorkflowCommand("/task-file request-id ../notes.md"))
        assertEquals(ChannelWorkflowCommand.Usage, parseChannelWorkflowCommand("/task-file request-id reports\\notes.md"))
        assertEquals(ChannelWorkflowCommand.Usage, parseChannelWorkflowCommand("/task-file request-id notes\r\n.md"))
        assertEquals(ChannelWorkflowCommand.Usage, parseChannelWorkflowCommand("/task request-id another-id"))
        assertEquals(ChannelWorkflowCommand.Usage, parseChannelWorkflowCommand("/workflow ../other"))
        assertNull(parseChannelWorkflowCommand("notes\n/workflow routine-id"))

        val event = ChannelInbox.Inbound("FEISHU", from = origin.from, sourceChannelId = config.id, replyRouteId = config.replyRouteId)
        assertEquals(origin, ChannelWorkflowOrigin.from(event, config))
        assertNull(ChannelWorkflowOrigin.from(event.copy(isGroup = true), config))
        assertNull(ChannelWorkflowOrigin.from(event.copy(from = "group:someone"), config))
        assertNull(ChannelWorkflowOrigin.from(event.copy(replyRouteId = "other-account"), config))
        assertNull(ChannelWorkflowOrigin.from(event.copy(platform = "WECLAW"), config))
    }

    @Test
    fun storedPrivateRequestsKeepTheirOriginalScope() {
        val legacy = """{"platform":"FEISHU","channelId":"feed","routeId":"account-a","from":"peer"}"""
        val restored = AppJson.decodeFromString(ChannelWorkflowOrigin.serializer(), legacy)

        assertEquals(origin, restored)
        assertEquals(legacy, AppJson.encodeToString(ChannelWorkflowOrigin.serializer(), restored))
        assertEquals(UUID.nameUUIDFromBytes(legacy.encodeToByteArray()).toString(), restored.scopeId)
    }

    @Test
    fun groupRequestsRequireAFeishuUserAndAGroupChatId() {
        val sender = AppJson.parseToJsonElement(
            """{"sender_type":"user","sender_id":{"open_id":"ou_member"}}""",
        ).jsonObject
        val appSender = AppJson.parseToJsonElement(
            """{"sender_type":"app","sender_id":{"open_id":"ou_member"}}""",
        ).jsonObject
        val malformedSender = AppJson.parseToJsonElement("""{"sender_type":"user","sender_id":[]}""").jsonObject
        assertEquals("ou_member", verifiedFeishuWorkflowSender(sender, "group"))
        assertEquals("ou_member", verifiedFeishuWorkflowSender(sender, "p2p"))
        assertEquals("", verifiedFeishuWorkflowSender(sender, "unknown"))
        assertEquals("", verifiedFeishuWorkflowSender(appSender, "group"))
        assertEquals("", verifiedFeishuWorkflowSender(malformedSender, "group"))

        val group = requireNotNull(ChannelWorkflowOrigin.from(groupEvent, config))
        assertEquals("oc_group", group.from)
        assertEquals("ou_member", group.groupSenderId)
        assertTrue(group.isGroup)
        assertNull(ChannelWorkflowOrigin.from(groupEvent.copy(feishuWorkflowSender = ""), config))
        assertNull(ChannelWorkflowOrigin.from(groupEvent.copy(feishuWorkflowSender = "oc_group"), config))
        assertNull(ChannelWorkflowOrigin.from(groupEvent.copy(from = "ou_member"), config))
        assertNull(ChannelWorkflowOrigin.from(groupEvent.copy(isGroup = false), config))
        assertNull(ChannelWorkflowOrigin.from(groupEvent.copy(platform = "WECLAW"), config.copy(platform = ChannelPlatform.WECLAW)))
    }

    @Test
    fun groupRequestOwnershipAndRouteSurviveReload() = runBlocking {
        val file = File(temp.root, "group.requests.preferences_pb")
        val group = requireNotNull(ChannelWorkflowOrigin.from(groupEvent, config))
        val member = origin.copy(from = group.groupSenderId)
        lateinit var ticket: ChannelWorkflowTicket
        withStore(file) { store ->
            ticket = requireNotNull(store.submit(group, "group-event", "assistant", "routine", "", generation))
            val other = requireNotNull(store.submit(group.copy(groupSenderId = "ou_other"), "group-event", "assistant", "routine", "", generation))
            assertFalse(ticket.id == other.id)
        }
        withStore(file) { store ->
            assertEquals(ticket, store.getOwned(ticket.id, group))
            assertNull(store.getOwned(ticket.id, group.copy(groupSenderId = "ou_other")))
            assertNull(store.getOwned(ticket.id, group.copy(from = "oc_other")))
            assertNull(store.getOwned(ticket.id, member))
            assertNull(store.getOwned(ticket.id, member.copy(channelId = "another-channel"), group.groupSenderId))
            assertNull(store.getOwned(ticket.id, member.copy(routeId = "account-b"), group.groupSenderId))
            assertNull(store.getOwned(ticket.id, member.copy(from = "ou_other"), group.groupSenderId))
            assertEquals(ticket, store.getOwned(ticket.id, member, group.groupSenderId))
        }
    }

    @Test
    fun duplicateDeliveryReusesTheFirstTicketAndOtherContactsCannotReadIt() = runBlocking {
        val file = File(temp.root, "requests.preferences_pb")
        withStore(file) { store ->
            val delivered = listOf(
                async { store.submit(origin, "event-id", "assistant", "workflow-id", "first text", generation) },
                async { store.submit(origin, "event-id", "assistant", "workflow-id", "first text", generation) },
            ).awaitAll()
            val ticket = requireNotNull(delivered.first())
            assertEquals(ticket, delivered.last())
            assertEquals(1, store.records.first().size)
            assertEquals("first text", store.input(ticket))
            assertFalse(file.readBytes().decodeToString().contains("first text"))
            assertFalse(store.authorizes(ticket.access, listOf(config)))
            assertNull(store.getOwned(ticket.id, origin.copy(from = "different-peer")))
            assertNull(store.getOwned(ticket.id, origin.copy(routeId = "different-account")))
            assertEquals(ticket, store.submit(origin, "event-id", "assistant", "another-routine", "replacement", generation))
        }
        withStore(file) { store ->
            val restored = store.records.first().single()
            assertEquals(ChannelWorkflowTicketState.PENDING, restored.state)
            assertEquals("first text", store.input(restored))
        }
    }

    @Test
    fun approvalIsSingleUseAndCancellationOrWrongScopeRemovesExecutionAccess() = runBlocking {
        withStore(File(temp.root, "requests.preferences_pb")) { store ->
            val ticket = requireNotNull(store.submit(origin, "dispatch", "assistant", "routine", "input", generation))
            assertNull(store.move(ticket, ChannelWorkflowTicketState.APPROVING, generation) { false })
            val approval = requireNotNull(store.move(ticket, ChannelWorkflowTicketState.APPROVING, generation))
            assertNull(store.move(ticket, ChannelWorkflowTicketState.APPROVING, generation))
            assertTrue(store.authorizes(approval.access, listOf(config)))
            assertFalse(store.authorizes(approval.access.copy(signingScope = "other"), listOf(config)))
            assertFalse(store.authorizes(approval.access, listOf(config.copy(replyRouteId = "other"))))
            assertFalse(store.authorizes(approval.access, listOf(config.copy(autoReply = false))))
            val denied = config.copy(policyMode = ChannelPolicy.MODE_ALLOWLIST, policyTargets = listOf("another-peer"))
            assertFalse(store.authorizes(approval.access, listOf(denied)))
            val canceled = requireNotNull(store.move(approval, ChannelWorkflowTicketState.CANCELED, generation))
            assertEquals("", canceled.protectedInput)
            assertNull(store.move(approval, ChannelWorkflowTicketState.STARTED, generation))
            assertFalse(store.authorizes(approval.access, listOf(config)))
        }
    }

    @Test
    fun expiredRequestsFreePendingCapacityAndAnInterruptedApprovalCannotBeClaimedAgain() = runBlocking {
        val file = File(temp.root, "requests.preferences_pb")
        lateinit var expired: ChannelWorkflowTicket
        lateinit var interrupted: ChannelWorkflowTicket
        withStore(file) { store ->
            expired = requireNotNull(store.submit(origin, "one", "assistant", "routine", "", generation))
            requireNotNull(store.submit(origin, "two", "assistant", "routine", "", generation))
            requireNotNull(store.submit(origin, "three", "assistant", "routine", "", generation))
            assertNull(store.submit(origin, "four", "assistant", "routine", "", generation))
            clock = expired.approvalDeadline
            assertNull(store.move(expired, ChannelWorkflowTicketState.APPROVING, generation))
            val fresh = requireNotNull(store.submit(origin, "four", "assistant", "routine", "", generation))
            interrupted = requireNotNull(store.move(fresh, ChannelWorkflowTicketState.APPROVING, generation))
        }
        withStore(file) { store ->
            val restored = requireNotNull(store.get(interrupted.id))
            assertEquals(interrupted, restored)
            assertFalse(restored.worker == store.worker)
            assertFalse(restored.canDecide(clock))
            assertNull(store.move(restored, ChannelWorkflowTicketState.APPROVING, generation))
            assertEquals(expired, store.submit(origin, "one", "assistant", "routine", "", generation))
        }
    }

    @Test
    fun preparedSummaryRequiresTheSamePublishedResultAndAStillAuthorizedOrigin() = runBlocking {
        withStore(File(temp.root, "requests.preferences_pb")) { store ->
            val pending = requireNotNull(store.submit(origin, "dispatch", "assistant", "routine", "", generation))
            val approved = requireNotNull(store.move(pending, ChannelWorkflowTicketState.APPROVING, generation))
            val configs = MutableStateFlow(listOf(config))
            val manager = mockk<ChannelManager>()
            every { manager.channels } returns configs
            val repository = mockk<AgentBotRepository>()
            var summary: RoutineWorkflowShareSource.Summary? = RoutineWorkflowShareSource.Summary("run-session", "approved text")
            coEvery {
                repository.readRoutineWorkflowShareSource(approved.id, fileName = null, expectedAccess = approved.access)
            } answers { summary }
            val service = ChannelWorkflowService(mockk(), store, manager, repository, mockk(), mockk())
            val event = ChannelInbox.Inbound("FEISHU", from = origin.from, sourceChannelId = config.id, replyRouteId = config.replyRouteId)
            val grant = ChannelWorkflowResultGrant(approved.id, channelWorkflowSummaryDigest("approved text"))

            assertTrue(service.maySendPreparedResult(event, config, grant))
            assertFalse(service.maySendPreparedResult(event.copy(from = "another-peer"), config, grant))
            configs.value = listOf(config.copy(autoReply = false))
            assertFalse(service.maySendPreparedResult(event, config, grant))
            configs.value = listOf(config)
            summary = RoutineWorkflowShareSource.Summary("run-session", "different text")
            assertFalse(service.maySendPreparedResult(event, config, grant))
            summary = null
            assertFalse(service.maySendPreparedResult(event, config, grant))
            summary = RoutineWorkflowShareSource.Summary("run-session", "approved text")
            requireNotNull(store.move(approved, ChannelWorkflowTicketState.CANCELED, generation))
            assertFalse(service.maySendPreparedResult(event, config, grant))
            assertTrue(service.maySendPreparedResult(event, config, grant = null))
        }
    }

    @Test
    fun groupStatusKeepsTheSummaryPrivateAndRechecksBothRoutesBeforeSending() = runBlocking {
        withStore(File(temp.root, "group.requests.preferences_pb")) { store ->
            val group = requireNotNull(ChannelWorkflowOrigin.from(groupEvent, config))
            val pending = requireNotNull(store.submit(group, "event", "assistant", "routine", "", generation))
            val approved = requireNotNull(store.move(pending, ChannelWorkflowTicketState.APPROVING, generation))
            val configs = MutableStateFlow(listOf(config))
            val manager = mockk<ChannelManager>()
            every { manager.channels } returns configs
            val repository = mockk<AgentBotRepository>()
            val run = mockk<RoutineWorkflowRun>()
            every { run.status } returns RoutineWorkflowStatus.SUCCEEDED
            every { run.summaryPending } returns false
            coEvery { repository.getRemoteRoutineWorkflow(approved.id, approved.access) } returns run
            coEvery {
                repository.readRoutineWorkflowShareSource(approved.id, fileName = null, expectedAccess = approved.access)
            } returns RoutineWorkflowShareSource.Summary("run-session", "approved text")
            val context = mockk<Context>()
            every { context.getString(R.string.channel_workflow_completed) } returns "completed"
            every { context.getString(R.string.channel_workflow_group_result_hint) } returns "private hint"
            every { context.getString(R.string.channel_workflow_unavailable) } returns "unavailable"
            every { context.getString(R.string.channel_workflow_status_reply, approved.id, "completed\nprivate hint") } returns "group status"
            every { context.getString(R.string.channel_workflow_status_reply, approved.id, "completed\n\napproved text") } returns "private status"
            val service = ChannelWorkflowService(context, store, manager, repository, mockk(), mockk())
            val member = groupEvent.copy(from = group.groupSenderId, isGroup = false)
            val status = ChannelWorkflowCommand.Status(approved.id)

            assertEquals(ChannelWorkflowResponse("group status"), service.respond(groupEvent, config, status, generation, "assistant"))
            val privateResponse = service.respond(member, config, status, generation, "assistant")
            val grant = requireNotNull(privateResponse.resultGrant)
            assertEquals("private status", privateResponse.text)
            assertTrue(service.maySendPreparedResult(member, config, grant))
            assertFalse(service.maySendPreparedResult(groupEvent, config, grant))
            assertFalse(service.maySendPreparedResult(member.copy(feishuWorkflowSender = ""), config, grant))
            assertEquals(
                ChannelWorkflowResponse("unavailable"),
                service.respond(groupEvent.copy(feishuWorkflowSender = "ou_other"), config, status, generation, "assistant"),
            )
            assertEquals(
                ChannelWorkflowResponse("unavailable"),
                service.respond(
                    groupEvent.copy(feishuWorkflowSender = "ou_other"), config, ChannelWorkflowCommand.Cancel(approved.id),
                    generation, "assistant",
                ),
            )
            assertEquals(approved, store.get(approved.id))
            configs.value = listOf(config.copy(policyMode = ChannelPolicy.MODE_ALLOWLIST, policyTargets = listOf(group.from)))
            assertFalse(service.maySendPreparedResult(member, config, grant))
            configs.value = listOf(config.copy(policyMode = ChannelPolicy.MODE_DENYLIST, policyTargets = listOf(group.from)))
            assertFalse(service.maySendPreparedResult(member, config, grant))
        }
    }

    @Test
    fun approvedFileRequiresTheOriginalRequesterAndTheReviewedBytes() = runBlocking {
        withStore(File(temp.root, "files.preferences_pb")) { store ->
            val group = requireNotNull(ChannelWorkflowOrigin.from(groupEvent, config))
            val pending = requireNotNull(store.submit(group, "file-event", "assistant", "routine", "", generation))
            val approved = requireNotNull(store.move(pending, ChannelWorkflowTicketState.APPROVING, generation, approveFileResults = true))
            val repository = mockk<AgentBotRepository>()
            val workspace = mockk<WorkspaceManager>()
            val configs = MutableStateFlow(listOf(config))
            val manager = mockk<ChannelManager>()
            every { manager.channels } returns configs
            val service = ChannelWorkflowService(mockk(), store, manager, repository, mockk(), workspace)
            val reviewed = "审核通过正文"
            var currentText = reviewed
            var source = RoutineWorkflowShareSource.File("internal-session", "reports/notes.md", "notes.md", "review", StagedArtifactStore.hashOf(reviewed))
            coEvery { repository.readRoutineWorkflowShareSource(approved.id, "notes.md", approved.access) } answers { source }
            coEvery { workspace.sessionMountIds(source.sessionId) } returns setOf("task-mount")
            coEvery { workspace.readTextSnapshot(source.targetRef, WorkspaceManager.MAX_READ_BYTES.toInt() / 4, setOf("task-mount")) } answers { currentText }
            val request = ChannelWorkflowCommand.File(approved.id, "notes.md")
            val direct = groupEvent.copy(from = group.groupSenderId, isGroup = false)

            assertNull(service.readFileResult(groupEvent, config, request, generation))
            assertNull(service.readFileResult(direct.copy(feishuWorkflowSender = ""), config, request, generation))
            assertNull(service.readFileResult(direct.copy(from = "ou_other", feishuWorkflowSender = "ou_other"), config, request, generation))
            assertArrayEquals(reviewed.encodeToByteArray(), service.readFileResult(direct, config, request, generation)?.bytes)
            currentText = "替换后的正文"
            assertNull(service.readFileResult(direct, config, request, generation))
            currentText = reviewed
            val originalSource = source
            source = source.copy(reviewKey = "different-review")
            assertFalse(service.canSendFileResult(direct, config, request, generation, originalSource))
            source = originalSource.copy(contentHash = "")
            assertNull(service.readFileResult(direct, config, request, generation))
            source = originalSource
            configs.value = listOf(config.copy(policyMode = ChannelPolicy.MODE_DENYLIST, policyTargets = listOf(group.from)))
            assertFalse(service.canSendFileResult(direct, config, request, generation, originalSource))
        }
    }

    @Test
    fun workflowFileBytesAndWeChatUploadStayWithinTheirContracts() {
        val text = "password=exampleSecret123"
        val source = RoutineWorkflowShareSource.File("session", "report.md", "report.md", "review", StagedArtifactStore.hashOf(text))
        assertNull(reviewedWorkflowFileBytes(source, text))
        val fallback = requireNotNull(weClawWorkflowUploadUrl("", "a+b&c", "file-key"))
        assertEquals("a+b&c", fallback.queryParameter("encrypted_query_param"))
        assertEquals("file-key", fallback.queryParameter("filekey"))
        assertNull(weClawWorkflowUploadUrl("https://novac2c.cdn.weixin.qq.com.example.com/upload", "", "file-key"))
        assertNull(weClawWorkflowUploadUrl("http://novac2c.cdn.weixin.qq.com/upload", "valid", "file-key"))
        assertNull(weClawWorkflowUploadUrl("https://username@novac2c.cdn.weixin.qq.com/upload", "", "file-key"))
    }

    @Test
    fun generatedWorkflowFilesRequireThePublishedTypeAndByteHash() {
        val file = byteArrayOf(0x50, 0x4b, 0x03, 0x04, 0, -1)
        val source = RoutineWorkflowShareSource.File(
            "session", "reports/published.docx", "published.docx", "review", Hashing.sha256Hex(file), generatedFile = true,
        )
        assertArrayEquals(file, reviewedGeneratedWorkflowFile(source, file))
        assertNull(reviewedGeneratedWorkflowFile(source.copy(generatedFile = false), file))
        assertNull(reviewedGeneratedWorkflowFile(source.copy(fileName = "published.zip"), file))
        assertNull(reviewedGeneratedWorkflowFile(source, file.copyOf().apply { this[2] = 0 }))
    }

    @Test
    fun completionNoticesWaitForSchedulingAndTheOriginalRouteThenRetryWithoutDuplication() = runBlocking {
        withStore(File(temp.root, "notices.preferences_pb")) { store ->
            val group = requireNotNull(ChannelWorkflowOrigin.from(groupEvent, config))
            val ticket = approveForNotice(store, group)
            val configs = MutableStateFlow(listOf(config))
            val manager = mockk<ChannelManager>()
            every { manager.channels } returns configs
            val repository = mockk<AgentBotRepository>()
            val context = mockk<Context>()
            var enabled = false
            val delivery = ChannelWorkflowNoticeDelivery(context, store, manager, repository, { enabled }, { clock })
            val options = ChannelSendOptions(targetOverride = group.from, expectedReplyRouteId = group.routeId, automaticReply = true)
            every { context.getString(R.string.channel_workflow_completed) } returns "completed"
            every { context.getString(R.string.channel_workflow_group_result_hint) } returns "private hint"
            every { context.getString(R.string.channel_workflow_status_reply, ticket.id, "completed\nprivate hint") } returns "status only"
            coEvery { repository.listPublishedRemoteRoutineWorkflows(CHANNEL_WORKFLOW_OWNER, listOf(ticket.id)) } returns emptyList()
            coEvery { manager.sendTextWithOptions(config.id, "status only", options) } returnsMany listOf(
                ChannelSendResult(false, "temporary rejection"), ChannelSendResult(true, "sent"),
            )

            delivery.tick()
            coVerify(exactly = 0) { repository.listPublishedRemoteRoutineWorkflows(any(), any()) }
            enabled = true
            delivery.tick()
            coVerify(exactly = 0) { manager.sendTextWithOptions(any(), any(), any()) }
            coEvery { repository.listPublishedRemoteRoutineWorkflows(CHANNEL_WORKFLOW_OWNER, listOf(ticket.id)) } returns listOf(publishedRun(ticket))
            configs.value = listOf(config.copy(replyRouteId = "replacement-account"))
            delivery.tick()
            coVerify(exactly = 0) { manager.sendTextWithOptions(any(), any(), any()) }

            configs.value = listOf(config)
            delivery.tick()
            clock += 29_999
            delivery.tick()
            coVerify(exactly = 1) { manager.sendTextWithOptions(config.id, "status only", options) }
            clock += 1
            enabled = false
            delivery.tick()
            assertEquals(ChannelWorkflowNoticeState.PENDING, store.observeNoticeStates().first()[ticket.id])
            enabled = true
            listOf(async { delivery.tick() }, async { delivery.tick() }).awaitAll()
            coVerify(exactly = 2) { manager.sendTextWithOptions(config.id, "status only", options) }
            assertEquals(ChannelWorkflowNoticeState.SENT, store.observeNoticeStates().first()[ticket.id])
        }
    }

    @Test
    fun completionNoticesWithAnInterruptedReceiptStayUnknownAfterRestart() = runBlocking {
        val file = File(temp.root, "notices.preferences_pb")
        lateinit var requestId: String
        withStore(file) { store ->
            val existing = requireNotNull(store.submit(origin, "legacy", "assistant", "routine", "", generation))
            requireNotNull(store.move(existing, ChannelWorkflowTicketState.APPROVING, generation))
            val ticket = approveForNotice(store, origin)
            requestId = ticket.id
            val notice = store.completionNotices(clock).single()
            assertEquals(ticket, notice.ticket)
            assertTrue(store.updateCompletionNotice(notice, notice.notice.copy(state = ChannelWorkflowNoticeState.SENDING), generation))
        }
        withStore(file) { store ->
            val manager = mockk<ChannelManager>()
            val delivery = ChannelWorkflowNoticeDelivery(mockk(), store, manager, mockk(), { true }, { clock })
            delivery.tick()
            delivery.tick()
            assertTrue(store.completionNotices(clock).isEmpty())
            assertEquals(mapOf(requestId to ChannelWorkflowNoticeState.UNKNOWN), store.observeNoticeStates().first())
            coVerify(exactly = 0) { manager.sendTextWithOptions(any(), any(), any()) }
        }
    }

    @Test
    fun wechatCompletionNoticeWaitsForTheOriginalContactsReplyContext() = runBlocking {
        withStore(File(temp.root, "notices.preferences_pb")) { store ->
            val wechat = config.copy(platform = ChannelPlatform.WECLAW, replyRouteId = UUID.randomUUID().toString())
            val peer = origin.copy(platform = wechat.platform, routeId = wechat.replyRouteId)
            val ticket = approveForNotice(store, peer)
            val context = mockk<Context>()
            every { context.getString(R.string.channel_workflow_completed) } returns "completed"
            every { context.getString(R.string.channel_workflow_status_reply, ticket.id, "completed") } returns "status only"
            val manager = mockk<ChannelManager>()
            every { manager.channels } returns MutableStateFlow(listOf(wechat))
            val repository = mockk<AgentBotRepository>()
            coEvery { repository.listPublishedRemoteRoutineWorkflows(CHANNEL_WORKFLOW_OWNER, listOf(ticket.id)) } returns listOf(publishedRun(ticket))
            val options = ChannelSendOptions(
                targetOverride = peer.from, contextTokenOverride = "peer-context", expectedReplyRouteId = peer.routeId, automaticReply = true,
            )
            coEvery { manager.sendTextWithOptions(wechat.id, "status only", options) } returns ChannelSendResult(false, "unknown", deliveryUncertain = true)
            val delivery = ChannelWorkflowNoticeDelivery(context, store, manager, repository, { true }, { clock })

            WeClawContextCache.put(peer.replyScope, "other-peer", "other-context")
            delivery.tick()
            coVerify(exactly = 0) { manager.sendTextWithOptions(any(), any(), any()) }
            assertEquals(ChannelWorkflowNoticeState.PENDING, store.observeNoticeStates().first()[ticket.id])
            WeClawContextCache.put(peer.replyScope, peer.from, "peer-context")
            delivery.tick()
            delivery.tick()
            coVerify(exactly = 1) { manager.sendTextWithOptions(wechat.id, "status only", options) }
            assertEquals(ChannelWorkflowNoticeState.UNKNOWN, store.observeNoticeStates().first()[ticket.id])
        }
    }

    private suspend fun approveForNotice(store: ChannelWorkflowTickets, source: ChannelWorkflowOrigin): ChannelWorkflowTicket {
        val pending = requireNotNull(store.submit(source, "completion-notice", "assistant", "routine", "", generation))
        val approved = requireNotNull(store.move(pending, ChannelWorkflowTicketState.APPROVING, generation, queueCompletionNotice = true))
        return requireNotNull(store.move(approved, ChannelWorkflowTicketState.STARTED, generation))
    }

    private fun publishedRun(ticket: ChannelWorkflowTicket): RoutineWorkflowRun = mockk<RoutineWorkflowRun>().also { run ->
        every { run.runId } returns ticket.id
        every { run.status } returns RoutineWorkflowStatus.SUCCEEDED
        every { run.remoteOwner } returns ticket.access.owner
        every { run.remoteScope } returns ticket.access.signingScope
        every { run.remoteGrant } returns ticket.access.grant
    }

    private suspend fun withStore(file: File, block: suspend (ChannelWorkflowTickets) -> Unit) {
        val job = SupervisorJob()
        val scope = CoroutineScope(job + Dispatchers.IO)
        try {
            val store = PreferenceDataStoreFactory.create(scope = scope, produceFile = { file })
            block(ChannelWorkflowTickets(
                store, now = { clock },
                encrypt = { Base64.getEncoder().encodeToString(it.encodeToByteArray()) },
                decrypt = { Base64.getDecoder().decode(it).decodeToString() },
            ))
        } finally {
            job.cancelAndJoin()
        }
    }
}
