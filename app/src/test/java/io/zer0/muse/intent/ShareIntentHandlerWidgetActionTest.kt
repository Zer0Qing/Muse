package io.zer0.muse.intent

import android.app.Application
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import io.zer0.muse.notification.MuseNotificationTarget
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 桌面小组件点击动作的解析测试。
 *
 * 这条链路此前断在「小组件存了所选助手,但没人读」上,只靠真机点一下才能发现,
 * 所以这里把解析层钉住:新建会话必须带上小组件传来的助手 id。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class ShareIntentHandlerWidgetActionTest {

    private fun intent(action: String, extras: Map<String, String> = emptyMap()): Intent = Intent().apply {
        putExtra(ShareIntentHandler.EXTRA_WIDGET_ACTION, action)
        extras.forEach { (key, value) -> putExtra(key, value) }
    }

    @Test
    fun `new session carries the assistant chosen in the widget`() {
        val result = ShareIntentHandler.parseWidgetAction(
            intent(
                ShareIntentHandler.WIDGET_ACTION_NEW_SESSION,
                mapOf(ShareIntentHandler.EXTRA_WIDGET_ASSISTANT_ID to "assistant-1"),
            ),
        )

        assertEquals(ShareIntentHandler.ShareResult.NewSession("assistant-1"), result)
    }

    @Test
    fun `voice input action starts a voice session on the chosen assistant`() {
        val result = ShareIntentHandler.parseWidgetAction(
            intent(
                ShareIntentHandler.WIDGET_ACTION_VOICE_INPUT,
                mapOf(ShareIntentHandler.EXTRA_WIDGET_ASSISTANT_ID to "assistant-2"),
            ),
        )

        assertEquals(ShareIntentHandler.ShareResult.NewSession("assistant-2", startVoice = true), result)
    }

    @Test
    fun `plain new session does not auto-start voice`() {
        val result = ShareIntentHandler.parseWidgetAction(
            intent(
                ShareIntentHandler.WIDGET_ACTION_NEW_SESSION,
                mapOf(ShareIntentHandler.EXTRA_WIDGET_ASSISTANT_ID to "assistant-1"),
            ),
        )

        val session = result as ShareIntentHandler.ShareResult.NewSession
        assertFalse("「新对话」不该开麦，否则两点都开麦就没区别了", session.startVoice)
    }

    @Test
    fun `new session without assistant id falls back to the default assistant`() {
        val result = ShareIntentHandler.parseWidgetAction(
            intent(ShareIntentHandler.WIDGET_ACTION_NEW_SESSION),
        )

        assertEquals(ShareIntentHandler.ShareResult.NewSession(null), result)
    }

    @Test
    fun `blank assistant id is treated as unspecified`() {
        val result = ShareIntentHandler.parseWidgetAction(
            intent(
                ShareIntentHandler.WIDGET_ACTION_NEW_SESSION,
                mapOf(ShareIntentHandler.EXTRA_WIDGET_ASSISTANT_ID to "   "),
            ),
        )

        assertEquals(ShareIntentHandler.ShareResult.NewSession(null), result)
    }

    @Test
    fun `open chats maps to the session list`() {
        assertEquals(
            ShareIntentHandler.ShareResult.OpenChats,
            ShareIntentHandler.parseWidgetAction(intent(ShareIntentHandler.WIDGET_ACTION_OPEN_CHATS)),
        )
    }

    @Test
    fun `open session carries the session id`() {
        val result = ShareIntentHandler.parseWidgetAction(
            intent(
                ShareIntentHandler.WIDGET_ACTION_OPEN_SESSION,
                mapOf(ShareIntentHandler.EXTRA_WIDGET_SESSION_ID to "session-9"),
            ),
        )

        assertEquals(ShareIntentHandler.ShareResult.OpenSession("session-9"), result)
    }

    @Test
    fun `open session without session id is ignored`() {
        assertNull(
            ShareIntentHandler.parseWidgetAction(intent(ShareIntentHandler.WIDGET_ACTION_OPEN_SESSION)),
        )
    }

    @Test
    fun `intent without widget action is not a widget action`() {
        assertNull(ShareIntentHandler.parseWidgetAction(Intent()))
        assertNull(ShareIntentHandler.parseWidgetAction(null))
    }

    @Test
    fun `unknown widget action is ignored`() {
        assertNull(ShareIntentHandler.parseWidgetAction(intent("something_else")))
    }

    @Test
    fun `decision notification carries the exact origin and task without resuming it`() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val handler = ShareIntentHandler(context)
        val target = MuseNotificationTarget.AgentDecision("session-9", "task-19")
        assertEquals(
            ShareIntentHandler.ShareResult.OpenSession("session-9", agentDecisionTaskId = "task-19"),
            handler.handle(Intent(Intent.ACTION_VIEW, target.deepLink)),
        )
        val invalid = Uri.parse("muse://session/session-9?agentDecisionTaskId=illegal%2Ftask")
        assertEquals(
            ShareIntentHandler.ShareResult.OpenSession("session-9"),
            handler.handle(Intent(Intent.ACTION_VIEW, invalid)),
        )
    }

    @Test
    fun `scheduled notifications identify the exact execution and keep old links working`() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val handler = ShareIntentHandler(context)
        val earlier = MuseNotificationTarget.ScheduledTask("routine:task-9", "exec-old")
        val later = MuseNotificationTarget.ScheduledTask("routine:task-9", "exec-new")
        assertFalse(earlier.requestKey == later.requestKey)
        assertFalse(earlier.deepLink == later.deepLink)
        assertEquals(
            ShareIntentHandler.ShareResult.OpenScheduledTask("routine:task-9", "exec-old"),
            handler.handle(Intent(Intent.ACTION_VIEW, earlier.deepLink)),
        )
        assertEquals(
            ShareIntentHandler.ShareResult.OpenScheduledTask("task-9"),
            handler.handle(Intent(Intent.ACTION_VIEW, MuseNotificationTarget.ScheduledTask("task-9").deepLink)),
        )
        val wrong = Uri.parse("muse://scheduled-task/task-9?executionId=other%2Fexec")
        assertEquals(ShareIntentHandler.ShareResult.None, handler.handle(Intent(Intent.ACTION_VIEW, wrong)))
    }

    @Test
    fun `workflow notification contains both the original session and the specific run`() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val handler = ShareIntentHandler(context)
        val target = MuseNotificationTarget.RoutineWorkflowResult("original-chat", "older-run")
        assertFalse(target.requestKey == MuseNotificationTarget.RoutineWorkflowResult("original-chat", "newer-run").requestKey)
        assertEquals(
            ShareIntentHandler.ShareResult.OpenSession("original-chat", routineWorkflowRunId = "older-run"),
            handler.handle(Intent(Intent.ACTION_VIEW, target.deepLink)),
        )
        val duplicate = Uri.parse("muse://session/original-chat?routineWorkflowRunId=older-run&routineWorkflowRunId=newer-run")
        assertEquals(
            ShareIntentHandler.ShareResult.OpenSession("original-chat"),
            handler.handle(Intent(Intent.ACTION_VIEW, duplicate)),
        )
    }
}
