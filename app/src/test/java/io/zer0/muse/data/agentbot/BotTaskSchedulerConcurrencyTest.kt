package io.zer0.muse.data.agentbot

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import io.zer0.common.ProcessWriteGate
import io.zer0.muse.data.session.MuseDb
import io.zer0.muse.tools.SubagentRunner
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class BotTaskSchedulerConcurrencyTest {

    private lateinit var db: MuseDb
    private lateinit var repository: AgentBotRepository
    private var schedulerScope: CoroutineScope? = null

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, MuseDb::class.java)
            .allowMainThreadQueries()
            .build()
        repository = AgentBotRepository(
            taskDao = db.botTaskDao(),
            runDao = db.taskRunDao(),
            stepDao = db.taskStepDao(),
            eventDao = db.botEventDao(),
            approvalDao = db.approvalRequestDao(),
            publicationDao = db.publicationOutboxDao(),
            bindingDao = db.botBindingDao(),
            database = db,
        )
    }

    @After
    fun tearDown() {
        schedulerScope?.cancel()
        db.close()
    }

    @Test
    fun concurrentTicksNeverExceedCapacityOrCreateDuplicateRuns() = runTest {
        repeat(3) { index ->
            repository.createTask(
                botId = "bot-a",
                originSessionId = "session-$index",
                requestMessageId = "message-$index",
                goal = "task-$index",
                acceptanceCriteria = "complete",
            )
        }
        val runner = mockk<SubagentRunner>()
        coEvery { runner.run(any(), any()) } coAnswers { awaitCancellation() }
        schedulerScope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        val scheduler = BotTaskScheduler(
            repository = repository,
            runner = runner,
            scope = requireNotNull(schedulerScope),
            dependencies = BotTaskSchedulerDependencies(
                execution = BotTaskSchedulerDependencies.Execution(maxConcurrentRuns = 2),
            ),
        )

        coroutineScope {
            listOf(async { scheduler.tick() }, async { scheduler.tick() }).awaitAll()
        }
        testScheduler.runCurrent()

        val tasks = repository.listTasks("bot-a")
        val running = tasks.filter { it.status == BotTaskStatus.RUNNING }
        var persistedRunCount = 0
        for (task in running) persistedRunCount += repository.listRuns(task.taskId).size
        assertEquals(2, running.size)
        assertEquals(2, repository.runningRuns().size)
        assertEquals(2, persistedRunCount)
        assertEquals(1, tasks.count { it.status == BotTaskStatus.WAITING_RESOURCE })
        scheduler.reconcileAfterRestart()
        assertEquals(running.map { it.taskId }.toSet(), repository.runningTasks().map { it.taskId }.toSet())
        schedulerScope?.cancel()
        testScheduler.runCurrent()
    }

    @Test
    fun restartKeepsCheckpointAndCompletedResultButDoesNotRepeatAnUncertainAttempt() = runTest {
        val runner = mockk<SubagentRunner>()
        val scheduler = BotTaskScheduler(
            repository, runner, this,
            BotTaskSchedulerDependencies(
                artifacts = BotTaskSchedulerDependencies.Artifacts(
                    applier = BotResultApplier(repository, staging = null, reviewer = BotReviewWorker()),
                ),
            ),
        )
        val (uncertain, unknownRun) = openAttempt("uncertain")
        val (checkpoint, checkpointRun) = openAttempt("checkpoint")
        val (completed, completedRun) = openAttempt("completed")
        val (missingReceipt, missingReceiptRun) = openAttempt("missing-receipt")
        val generation = ProcessWriteGate.generation
        assertTrue(repository.bindDeviceWorkflow(checkpointRun, "workflow-checkpoint", generation))
        assertTrue(repository.finishExecution(completed.taskId, completedRun.runId, completed.revision, "Verified result"))
        repository.transition(missingReceipt.taskId, BotTaskStatusMachine.Event.EXECUTE_DONE)
        repository.closeRun(missingReceiptRun.runId, TaskRunStatus.COMPLETED)

        scheduler.reconcileAfterRestart()
        scheduler.reconcileAfterRestart()

        assertEquals(BotTaskStatus.UNKNOWN, repository.getTask(uncertain.taskId)?.status)
        assertEquals(TaskRunStatus.UNKNOWN, repository.listRuns(uncertain.taskId).single().status)
        assertEquals(unknownRun.runId, repository.listRuns(uncertain.taskId).single().runId)
        assertEquals(BotTaskStatus.NEEDS_USER, repository.getTask(checkpoint.taskId)?.status)
        val parked = repository.listRuns(checkpoint.taskId).single()
        assertEquals(TaskRunStatus.WAITING_USER, parked.status)
        assertEquals("workflow-checkpoint", parked.deviceWorkflowId)
        assertEquals(BotTaskStatus.SUCCEEDED, repository.getTask(completed.taskId)?.status)
        assertEquals(completedRun.runId, repository.listRuns(completed.taskId).single().runId)
        assertEquals(BotTaskStatus.UNKNOWN, repository.getTask(missingReceipt.taskId)?.status)
        assertEquals(TaskRunStatus.COMPLETED, repository.listRuns(missingReceipt.taskId).single().status)
        coVerify(exactly = 0) { runner.run(any(), any()) }
    }

    @Test
    fun restartSettlesInterruptedCancellationAndRejectsLateToolStarts() = runTest {
        val scheduler = BotTaskScheduler(repository, mockk(), this)
        val (untouched, untouchedRun) = openAttempt("untouched")
        val (withEffect, effectRun) = openAttempt("with-effect")
        val generation = ProcessWriteGate.generation
        repository.recordStep(
            effectRun.runId, 0, "device_notify", "args", "", "", StepSideEffect.NO_BLIND_REPLAY,
            expectedRun = effectRun, generation = generation,
        )
        assertTrue(repository.requestTaskCancellation(untouched, generation))
        assertTrue(repository.requestTaskCancellation(withEffect, generation))
        val lateStep = runCatching {
            repository.recordStep(
                untouchedRun.runId, 0, "device_notify", "late-args", "", "", StepSideEffect.NO_BLIND_REPLAY,
                expectedRun = untouchedRun, generation = generation,
            )
        }
        assertTrue(lateStep.exceptionOrNull() is IllegalStateException)
        assertTrue(repository.listSteps(untouchedRun.runId).isEmpty())

        scheduler.reconcileAfterRestart()
        scheduler.reconcileAfterRestart()

        assertEquals(BotTaskStatus.CANCELLED, repository.getTask(untouched.taskId)?.status)
        assertEquals(BotTaskStatus.PARTIAL, repository.getTask(withEffect.taskId)?.status)
        assertEquals(TaskRunStatus.CANCELLED, repository.listRuns(untouched.taskId).single().status)
        assertEquals(TaskRunStatus.CANCELLED, repository.listRuns(withEffect.taskId).single().status)
        assertEquals(2, repository.pendingEvents("bot-a").count { it.kind == BotEventKind.TASK_CANCELLED })
    }

    @Test
    fun aStaleAttemptCannotChangeACompletedTaskOrCrossRestoreGeneration() = runTest {
        val (task, staleRun) = openAttempt("stale-attempt")
        val currentRun = requireNotNull(repository.openRun(task.taskId))
        val generation = ProcessWriteGate.generation
        assertTrue(repository.finishExecution(task.taskId, currentRun.runId, task.revision, "Newer result"))
        repository.transition(task.taskId, BotTaskStatusMachine.Event.REVIEW_ACCEPT)
        assertFalse(repository.reconcileInterruptedRun(staleRun, generation - 1, "stale_lease"))
        assertTrue(repository.reconcileInterruptedRun(staleRun, generation, "stale_lease"))

        assertEquals(BotTaskStatus.SUCCEEDED, repository.getTask(task.taskId)?.status)
        assertEquals(
            listOf(TaskRunStatus.COMPLETED, TaskRunStatus.UNKNOWN),
            repository.listRuns(task.taskId).map { it.status },
        )
    }

    private suspend fun openAttempt(label: String): Pair<BotTaskEntity, TaskRunEntity> {
        val task = repository.createTask(
            botId = "bot-a",
            originSessionId = "session-$label",
            requestMessageId = "message-$label",
            goal = label,
            acceptanceCriteria = "",
        )
        return requireNotNull(repository.claimAndOpenRun(task.taskId))
    }
}
