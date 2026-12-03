package io.zer0.muse.ui.agentbot

import io.zer0.muse.data.agentbot.AgentWatcherEntity
import io.zer0.muse.data.agentbot.AgentWatcherStatus
import io.zer0.muse.data.agentbot.GitHubPullRequestWatcher
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** M13：后台计划关闭时，待投递提醒必须在界面上显示为暂停。 */
class AgentWatcherNotificationVisibilityTest {

    private fun githubWatcher(lastError: String) = AgentWatcherEntity(
        watcherId = "w1",
        scriptKind = GitHubPullRequestWatcher.KIND,
        lastError = lastError,
    )

    @Test
    fun `pending github notification is shown paused when scheduling is off`() {
        val watcher = githubWatcher(AgentWatcherStatus.WATCHER_NOTIFY_PENDING_PREFIX + "123|abc|msg")

        assertTrue(isWatcherNotificationPausedBySchedule(watcher, githubScheduleEnabled = false))
        assertFalse(isWatcherNotificationPausedBySchedule(watcher, githubScheduleEnabled = true))
    }

    @Test
    fun `non github or non pending watcher is not marked paused`() {
        val local = AgentWatcherEntity(watcherId = "w2", lastError = AgentWatcherStatus.WATCHER_NOTIFY_PENDING_PREFIX + "123|abc|msg")
        val githubWithoutPending = githubWatcher("")

        assertFalse(isWatcherNotificationPausedBySchedule(local, githubScheduleEnabled = false))
        assertFalse(isWatcherNotificationPausedBySchedule(githubWithoutPending, githubScheduleEnabled = false))
    }
}
