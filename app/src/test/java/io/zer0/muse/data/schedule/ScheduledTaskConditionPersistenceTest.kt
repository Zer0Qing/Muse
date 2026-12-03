package io.zer0.muse.data.schedule

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import io.zer0.muse.data.session.MuseDb
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class ScheduledTaskConditionPersistenceTest {
    private lateinit var db: MuseDb

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, MuseDb::class.java).build()
    }

    @After
    fun tearDown() = db.close()

    @Test
    fun changingTheThresholdResetsBaselineButKeepsExecutionAndPendingNotice() = runTest {
        val schedules = db.scheduledTaskDao()
        val history = db.scheduledTaskExecutionDao()
        val original = task()
        schedules.upsert(original)
        history.insert(ScheduledTaskExecutionEntity(
            id = "previous", taskId = original.id, executedAt = 1_100L, batteryBaseline = 60,
            noticeTitle = "Battery", noticeDueAt = 2_000L, noticeAttempts = 1,
        ))
        schedules.updateRunState(original.id, nextRunAt = 5_000L, lastRunAt = 1_100L)
        schedules.updateDedicatedSessionId(original.id, "dedicated", now = 1_200L)
        schedules.updateRetryCount(original.id, 2)

        val renamed = original.copy(name = "Renamed", updatedAt = 1_300L)
        assertTrue(schedules.saveConfiguration(renamed, expected = original))
        assertEquals(60, history.latestBatteryBaseline(original.id))
        val saved = requireNotNull(schedules.getById(original.id))
        assertEquals(5_000L, saved.nextRunAt)
        assertEquals(1_100L, saved.lastRunAt)
        assertEquals("dedicated", saved.dedicatedSessionId)
        assertEquals(2, saved.retryCount)

        assertTrue(schedules.saveConfiguration(saved.copy(conditionJson = batteryChange(20), updatedAt = 1_400L), expected = saved))
        assertNull(history.latestBatteryBaseline(original.id))
        val previous = history.queryByTaskId(original.id).single()
        assertEquals("previous", previous.id)
        assertEquals(ScheduledTaskNoticeStatus.RETRY, previous.scheduledNoticeStatus)
        assertEquals(2_000L, previous.noticeDueAt)
        assertEquals(0, schedules.getById(original.id)?.retryCount)
    }

    @Test
    fun aStaleClaimOrTriggerCannotReplaceTheCurrentConfigurationOrActiveRun() = runTest {
        val schedules = db.scheduledTaskDao()
        val original = task()
        schedules.upsert(original)
        val updated = original.copy(conditionJson = batteryChange(20))
        assertTrue(schedules.saveConfiguration(updated, expected = original))
        assertEquals(0, schedules.claimCurrentTask(original, claimedAt = 1_100L))
        assertEquals(1, schedules.claimCurrentTask(updated, claimedAt = 1_100L))

        assertFalse(schedules.saveConfiguration(updated.copy(conditionJson = batteryChange(25)), expected = updated))
        assertEquals(0, schedules.triggerNextTasks(listOf(original.id), now = 1_200L, requireEnabled = true))
        assertEquals(0, schedules.triggerNextTasks(listOf(original.id), now = 1_200L))
        val claimed = requireNotNull(schedules.getById(original.id))
        assertEquals(updated.conditionJson, claimed.conditionJson)
        assertEquals(SCHEDULED_TASK_IN_PROGRESS, claimed.nextRunAt)
        assertEquals(1_100L, claimed.lastRunAt)
    }

    @Test
    fun completedOneTimeTasksReleaseTheClaimAndLegacyRowsCanBeRescheduled() = runTest {
        val schedules = db.scheduledTaskDao()
        val once = task().copy(interval = "once", conditionJson = "")
        schedules.upsert(once)
        assertEquals(1, schedules.claimCurrentTask(once, claimedAt = 1_100L))
        schedules.setEnabled(once.id, enabled = false, now = 1_150L)
        val paused = requireNotNull(schedules.getById(once.id))
        assertFalse(schedules.saveConfiguration(paused.copy(nextRunAt = 3_000L), expected = paused))

        val completed = ScheduledTaskExecutionEntity(id = "once", taskId = once.id, executedAt = 1_200L)
        schedules.recordExecutionAndScheduleNext(completed, once.id, nextRunAt = 0, lastRunAt = 1_100L, retryCount = 0)
        val finalized = requireNotNull(schedules.getById(once.id))
        assertFalse(finalized.enabled)
        assertEquals(0L, finalized.nextRunAt)

        val legacy = finalized.copy(nextRunAt = SCHEDULED_TASK_IN_PROGRESS)
        schedules.upsert(legacy)
        assertTrue(schedules.saveConfiguration(legacy.copy(nextRunAt = 3_000L), expected = legacy))
        assertEquals(3_000L, schedules.getById(once.id)?.nextRunAt)
    }

    private fun task() = ScheduledTaskEntity(
        id = "battery-task", name = "Battery", conditionJson = batteryChange(10),
        nextRunAt = 1_000L, createdAt = 100L, updatedAt = 100L,
    )

    private fun batteryChange(points: Int) = """{"type":"battery_change","config":{"changePoints":$points}}"""
}
