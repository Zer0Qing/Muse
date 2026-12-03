package io.zer0.muse.schedule

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import io.zer0.common.AppJson
import io.zer0.muse.data.schedule.ScheduledTaskEntity
import io.zer0.muse.data.schedule.ScheduledTaskExecutionEntity
import io.zer0.muse.data.session.MuseDb
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class ScheduledNoticeDeliveryTest {
    @Test
    fun failedDeliverySurvivesRestartAndRetriesOnlyAfterReenable() = runTest {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), MuseDb::class.java).build()
        try {
            val task = ScheduledTaskEntity(id = "one-time", name = "Fixture", interval = "once")
            db.scheduledTaskDao().upsert(task)
            var now = 100_000L
            val execution = ScheduledTaskExecutionEntity(
                id = "run-1",
                taskId = task.id,
                executedAt = now,
                replySummary = "Completed",
                noticeTitle = task.name,
                noticeDueAt = now,
            )
            db.scheduledTaskDao().recordExecutionAndScheduleNext(execution, task.id, 0, now, 0)
            val executions = db.scheduledTaskExecutionDao()
            var enabled = true
            val attempts = mutableListOf<String>()
            ScheduledNoticeDelivery(executions, { enabled }, {
                attempts += it.id
                error("simulated notification failure")
            }, { now }).drain()
            assertEquals(1, executions.getAll().single().noticeAttempts)

            enabled = false
            now += 60_000
            val restored = ScheduledNoticeDelivery(executions, { enabled }, {
                attempts += it.id
                ScheduledNoticeDelivery.PostResult.POSTED
            }, { now })
            restored.drain()
            assertEquals(listOf("run-1"), attempts)

            enabled = true
            restored.drain()
            restored.drain()
            val recorded = executions.getAll().single()
            assertEquals(listOf("run-1", "run-1"), attempts)
            assertEquals("Completed", recorded.replySummary)
            assertEquals(2, recorded.noticeAttempts)
            assertEquals(0L, recorded.noticeDueAt)
            assertTrue(executions.dueNotices(now, limit = 10).isEmpty())
        } finally {
            db.close()
        }
    }

    @Test
    fun portableRestoreKeepsHistoryWithoutImportingPendingDelivery() {
        val execution = ScheduledTaskExecutionEntity(
            id = "execution",
            taskId = "task",
            replySummary = "Saved result",
            noticeTitle = "Pending",
            noticeDueAt = 120L,
            noticeAttempts = 1,
            batteryBaseline = 62,
            resultAssistantId = "original-assistant",
            resultSessionId = "original-session",
        )
        val serializer = ScheduledTaskExecutionEntity.serializer()
        val restored = AppJson.decodeFromString(serializer, AppJson.encodeToString(serializer, execution))

        assertEquals("Saved result", restored.replySummary)
        assertNull(restored.noticeTitle)
        assertEquals(0L, restored.noticeDueAt)
        assertEquals(0, restored.noticeAttempts)
        assertNull(restored.batteryBaseline)
        assertEquals("original-assistant", restored.resultAssistantId)
        assertEquals("original-session", restored.resultSessionId)
    }

    @Test
    fun exactExecutionIsIndependentOfHistoryLimitAndCannotBelongToAnotherTask() = runTest {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), MuseDb::class.java).build()
        try {
            val tasks = db.scheduledTaskDao()
            val history = db.scheduledTaskExecutionDao()
            tasks.upsert(ScheduledTaskEntity(id = "task", name = "Fixture"))
            tasks.upsert(ScheduledTaskEntity(id = "other", name = "Other"))
            val old = ScheduledTaskExecutionEntity(id = "exec-old", taskId = "task", executedAt = 1L, replySummary = "Original result")
            history.insert(old)
            repeat(101) { index ->
                history.insert(ScheduledTaskExecutionEntity(id = "exec-$index", taskId = "task", executedAt = index + 2L))
            }
            assertTrue(history.queryByTaskId("task", 100).none { it.id == old.id })
            assertEquals(old, history.getExecution("task", old.id))
            assertEquals(old, history.observeExecution("task", old.id).first())
            assertNull(history.getExecution("other", old.id))
            tasks.delete("task")
            assertNull(history.getExecution("task", old.id))
        } finally {
            db.close()
        }
    }
}
