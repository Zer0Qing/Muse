package io.zer0.muse.data.agentbot

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import io.zer0.common.AppJson
import io.zer0.muse.data.session.MuseDb
import io.zer0.muse.data.session.SessionRepository
import io.zer0.muse.notification.MuseNotificationTarget
import io.zer0.muse.notification.QueuedNotificationDelivery
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 对外发布的输出边界与恢复语义。
 *
 * 核心断言：**只有经过 PublicationService 的内容才可见**，而且
 * 一批多条 item 中断后不会重投已发出的那些。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class PublicationServiceTest {

    private lateinit var db: MuseDb
    private lateinit var repo: AgentBotRepository
    private lateinit var service: PublicationService
    private lateinit var sessionRepo: SessionRepository
    private var clock = 1_000L

    @Before
    fun setUp() {
        val context: Context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(context, MuseDb::class.java)
            .allowMainThreadQueries()
            .build()
        repo = AgentBotRepository(
            taskDao = db.botTaskDao(),
            runDao = db.taskRunDao(),
            stepDao = db.taskStepDao(),
            eventDao = db.botEventDao(),
            approvalDao = db.approvalRequestDao(),
            publicationDao = db.publicationOutboxDao(),
            bindingDao = db.botBindingDao(),
            now = { clock },
        )
        sessionRepo = SessionRepository(
            sessionDao = db.sessionDao(),
            messageDao = db.messageDao(),
            database = db,
            context = context,
            messageImageStore = io.zer0.muse.data.session.MessageImageStore(java.io.File(context.cacheDir, "muse_images")),
        )
        service = PublicationService(db, repo, sessionRepo)
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun workflowNoticeFailureRetriesAfterReenableWithoutWritingAnotherMessage() = runTest {
        val sessionId = sessionRepo.createAgentSession("bot-a")
        val otherSessionId = sessionRepo.createAgentSession("bot-b")
        val run = completedWorkflow("completed-run", sessionId)
        val runs = db.routineWorkflowRunDao()
        runs.upsert(run)
        var enabled = true
        val attempts = mutableListOf<String>()
        val firstDelivery = workflowDelivery(enabled = { enabled }) { due ->
            attempts += due.runId
            error("Simulated Android notification failure")
        }
        firstDelivery.tick()
        val pending = requireNotNull(runs.get(run.runId))
        val firstMessage = db.messageDao().getRecentBySession(sessionId, limit = 2).single()
        assertEquals("Fixture workflow\nReviewed output", firstMessage.content)
        assertFalse(pending.summaryPending)
        assertEquals(1, pending.noticeAttempts)
        assertEquals(clock + 30_000L, pending.noticeDueAt)
        assertEquals(0, db.messageDao().countBySession(otherSessionId))

        enabled = false
        clock += 60_000L
        val restarted = workflowDelivery(enabled = { enabled }) { due ->
            attempts += due.runId
            QueuedNotificationDelivery.PostResult.HANDLED
        }
        restarted.tick()
        assertEquals(listOf(run.runId), attempts)
        assertEquals(pending.noticeDueAt, runs.get(run.runId)?.noticeDueAt)

        enabled = true
        restarted.tick()
        restarted.tick()
        assertEquals(listOf(run.runId, run.runId), attempts)
        assertEquals(0L, runs.get(run.runId)?.noticeDueAt)
        assertEquals(2, runs.get(run.runId)?.noticeAttempts)
        assertEquals(firstMessage.id, db.messageDao().getRecentBySession(sessionId, limit = 2).single().id)
    }

    @Test
    fun workflowNoticeStaysPendingWhenScheduleSwitchChangesDuringPreparation() = runTest {
        val run = completedWorkflow("switch-run", sessionRepo.createAgentSession("bot-a"))
        val runs = db.routineWorkflowRunDao()
        runs.upsert(run)
        var enabled = false
        var disableOnRead = false
        var posts = 0
        val delivery = workflowDelivery(
            enabled = { enabled },
            policy = {
                if (disableOnRead) enabled = false
                "always"
            },
        ) {
            posts++
            QueuedNotificationDelivery.PostResult.HANDLED
        }
        delivery.tick()
        assertEquals(1, db.messageDao().countBySession(run.originSessionId))
        assertEquals(clock, runs.get(run.runId)?.noticeDueAt)
        enabled = true
        disableOnRead = true
        delivery.tick()
        assertEquals(0, posts)
        assertEquals(0, runs.get(run.runId)?.noticeAttempts)
        enabled = true
        disableOnRead = false
        delivery.tick()
        assertEquals(1, posts)
    }

    @Test
    fun workflowSummaryForForeignSessionIsDiscarded() = runTest {
        val foreign = sessionRepo.createAgentSession("bot-b")
        val run = completedWorkflow("wrong-owner", foreign)
        val runs = db.routineWorkflowRunDao()
        runs.upsert(run)
        workflowDelivery(enabled = { true }) { error("Foreign completion cannot notify") }.tick()
        assertEquals(0, db.messageDao().countBySession(foreign))
        assertFalse(requireNotNull(runs.get(run.runId)).summaryPending)
        assertEquals(0L, runs.get(run.runId)?.noticeDueAt)
    }

    @Test
    fun notificationResultReadsOnlyTheSpecifiedPublishedLocalRun() = runTest {
        val origin = sessionRepo.createAgentSession("bot-a")
        val other = sessionRepo.createAgentSession("bot-a")
        val foreign = sessionRepo.createAgentSession("bot-b")
        val runs = db.routineWorkflowRunDao()
        val old = completedWorkflow("old-result", origin).copy(previousResult = "Original result", summaryPending = false)
        val new = completedWorkflow("new-result", origin).copy(previousResult = "Newer result", updatedAt = clock + 1, summaryPending = false)
        val pending = completedWorkflow("pending-result", origin)
        val remote = old.copy(runId = "remote-result", remoteOwner = "connection", remoteScope = "scope", remoteGrant = "grant")
        listOf(old, new, pending, remote, old.copy(runId = "foreign-result", originSessionId = foreign)).forEach { runs.upsert(it) }

        assertEquals(old, runs.observeLocalResult(origin, old.runId).first())
        assertEquals(new, runs.observeLocalResult(origin, new.runId).first())
        assertNull(runs.observeLocalResult(other, old.runId).first())
        assertNull(runs.observeLocalResult(origin, pending.runId).first())
        assertNull(runs.observeLocalResult(origin, remote.runId).first())
        assertNull(runs.observeLocalResult(foreign, "foreign-result").first())
        assertEquals(MuseNotificationTarget.RoutineWorkflowResult(origin, old.runId), routineWorkflowNotificationTarget(old))
        assertEquals(MuseNotificationTarget.Session(origin), routineWorkflowNotificationTarget(remote))

        db.sessionDao().softDelete(origin, clock + 2)
        assertNull(runs.observeLocalResult(origin, old.runId).first())
    }

    @Test
    fun portableWorkflowHistoryOmitsPendingDeliveryAndRemoteAuthorization() {
        val run = completedWorkflow("export-run", "session-a").copy(
            noticeDueAt = clock, noticeAttempts = 2, remoteOwner = "fixture-connection",
            remoteScope = "fixture-scope", remoteGrant = "fixture-grant",
        )
        val serializer = RoutineWorkflowRun.serializer()
        val restored = AppJson.decodeFromString(serializer, AppJson.encodeToString(serializer, run))
        assertEquals(run.previousResult, restored.previousResult)
        assertEquals(run.planJson, restored.planJson)
        assertFalse(restored.summaryPending)
        assertEquals(0L, restored.noticeDueAt)
        assertEquals(0, restored.noticeAttempts)
        assertEquals(null, restored.remoteAccess)
    }

    private fun completedWorkflow(runId: String, sessionId: String) = RoutineWorkflowRun(
        runId = runId, routineId = "routine-a", botId = "bot-a", originSessionId = sessionId,
        planJson = RoutineWorkflowPlan("Fixture workflow", "Fixture goal", listOf("Read", "Compare"), "", "").encode(),
        firstTaskId = "first-task", currentTaskId = "last-task", stepIndex = 1, skippedSteps = 0, interventionsJson = "[]",
        previousResult = "Reviewed output", status = RoutineWorkflowStatus.SUCCEEDED, pauseRequested = false,
        runAt = clock, scheduledAt = null, createdAt = clock, updatedAt = clock, summaryPending = true,
    )

    private fun workflowDelivery(
        enabled: suspend () -> Boolean,
        policy: suspend () -> String = { "always" },
        post: (RoutineWorkflowRun) -> QueuedNotificationDelivery.PostResult,
    ) = RoutineWorkflowDelivery(
        db = db, publication = service, enabled = enabled,
        notifications = RoutineWorkflowDelivery.Notifications(policy, { it != "never" }, { run, _ -> post(run) }),
        text = { run, plan -> "${plan.title}\n${run.previousResult}" },
        now = { clock },
    )

    @Test
    fun `publishing a single text item commits outbox and message together`() = runTest {
        val sessionId = sessionRepo.createAgentSession("default")
        val result = service.publish(
            botId = "bot-1",
            originSessionId = sessionId,
            causeEventIds = "e1",
            requestRevision = 1L,
            taskRevision = 1,
            items = listOf(PublicationService.Item(PublicationKind.TEXT, "我来处理，结果出来告诉你")),
        )

        assertEquals(1, result.committed)
        assertEquals(0, result.failed)
        assertTrue(result.allCommitted)

        val pending = repo.pendingPublications()
        assertTrue("提交后不该还挂着 PENDING", pending.isEmpty())
    }

    @Test
    fun `new input arriving mid-batch discards the whole batch`() = runTest {
        val sessionId = sessionRepo.createAgentSession("default")
        val result = service.publish(
            botId = "bot-1",
            originSessionId = sessionId,
            causeEventIds = "e1",
            requestRevision = 1L,
            taskRevision = 1,
            items = listOf(PublicationService.Item(PublicationKind.TEXT, "旧回复")),
            currentRequestRevision = 2L,
        )

        assertEquals("新输入已到达，一条都不该发", 0, result.committed)
        assertEquals(1, result.superseded)
    }

    @Test
    fun `missing origin session is refused`() = runTest {
        val result = service.publish(
            botId = "bot-1",
            originSessionId = "",
            causeEventIds = "",
            requestRevision = 1L,
            taskRevision = 1,
            items = listOf(PublicationService.Item(PublicationKind.TEXT, "不该发出去")),
        )
        assertEquals(0, result.committed)
        assertEquals(1, result.failed)
    }

    @Test
    fun `empty batch is a no-op`() = runTest {
        val result = service.publish(
            botId = "bot-1",
            originSessionId = "s1",
            causeEventIds = "",
            requestRevision = 1L,
            taskRevision = 1,
            items = emptyList(),
        )
        assertEquals(0, result.committed)
        assertTrue(result.allCommitted)
    }

    @Test
    fun `model raw text kind is rejected at the boundary`() = runTest {
        val sessionId = sessionRepo.createAgentSession("default")
        var threw = false
        try {
            service.publish(
                botId = "bot-1",
                originSessionId = sessionId,
                causeEventIds = "",
                requestRevision = 1L,
                taskRevision = 1,
                items = listOf(PublicationService.Item("MODEL_RAW_TEXT", "私有推理")),
            )
        } catch (e: IllegalArgumentException) {
            assertNotNull(e.message)
            threw = true
        }
        assertTrue("模型正文不得进入公共发布通道", threw)
    }

    @Test
    fun `resume only re-sends items that were never committed`() = runTest {
        val sessionId = sessionRepo.createAgentSession("default")
        val publicationId = repo.enqueuePublication(
            botId = "bot-1",
            originSessionId = sessionId,
            causeEventIds = "",
            requestRevision = 1L,
            taskRevision = 1,
            items = listOf(
                PublicationKind.TEXT to "第一句",
                PublicationKind.TEXT to "第二句",
            ),
        )

        // 模拟"第一条已发、进程被杀"：手动提交第一条
        assertTrue(repo.commitPublication("$publicationId:0", "m-0"))

        val resumed = service.resumePublication(publicationId)
        assertEquals("只补发未发出的那条", 1, resumed.committed)

        val items = db.publicationOutboxDao().listByPublication(publicationId)
        assertTrue(items.all { it.status == PublicationStatus.COMMITTED })
    }

    @Test
    fun `resume on a fully committed batch does nothing`() = runTest {
        val sessionId = sessionRepo.createAgentSession("default")
        val publicationId = repo.enqueuePublication(
            botId = "bot-1",
            originSessionId = sessionId,
            causeEventIds = "",
            requestRevision = 1L,
            taskRevision = 1,
            items = listOf(PublicationKind.TEXT to "只有一句"),
        )
        repo.commitPublication("$publicationId:0", "m-0")

        val resumed = service.resumePublication(publicationId)
        assertEquals("已全部提交的批次不该重投", 0, resumed.committed)
    }

    @Test
    fun `supersede keeps committed items intact`() = runTest {
        val sessionId = sessionRepo.createAgentSession("default")
        val publicationId = repo.enqueuePublication(
            botId = "bot-1",
            originSessionId = sessionId,
            causeEventIds = "",
            requestRevision = 1L,
            taskRevision = 1,
            items = listOf(
                PublicationKind.TEXT to "已发出的",
                PublicationKind.TEXT to "还没发的",
            ),
        )
        repo.commitPublication("$publicationId:0", "m-0")

        assertEquals(1, service.supersede(publicationId))
        val items = db.publicationOutboxDao().listByPublication(publicationId).associateBy { it.itemIndex }
        assertEquals(PublicationStatus.COMMITTED, items[0]!!.status)
        assertEquals(PublicationStatus.SUPERSEDED, items[1]!!.status)
    }

    @Test
    fun `multi item batch publishes in order`() = runTest {
        val sessionId = sessionRepo.createAgentSession("default")
        val result = service.publish(
            botId = "bot-1",
            originSessionId = sessionId,
            causeEventIds = "e1",
            requestRevision = 1L,
            taskRevision = 1,
            items = listOf(
                PublicationService.Item(PublicationKind.TEXT, "第一句"),
                PublicationService.Item(PublicationKind.TEXT, "第二句"),
                PublicationService.Item(PublicationKind.APPROVAL_NOTICE, "需要你批准一步"),
            ),
        )
        assertEquals(3, result.committed)
        assertEquals(3, result.messageIds.size)
    }
}
