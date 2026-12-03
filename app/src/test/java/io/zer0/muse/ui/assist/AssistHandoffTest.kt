package io.zer0.muse.ui.assist

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * 系统助理的上下文转写（对比清单 P1-04）。
 *
 * 守的是"如实转述"：有什么写什么，没有的段落整段不出现。
 * 拼一堆"（未知）"会让模型以为拿到了信息，反而更容易乱猜。
 */
class AssistHandoffTest {

    @Before
    fun setUp() = AssistInbox.resetForTests()

    @After
    fun tearDown() = AssistInbox.resetForTests()

    private fun publish(snapshot: AssistSnapshot) {
        assertTrue(AssistInbox.publish(AssistInbox.beginCapture(), snapshot))
    }

    @Test
    fun `a full snapshot becomes a readable prompt`() {
        val prompt = AssistHandoff.buildPrompt(
            AssistSnapshot(
                packageName = "com.example.shop",
                activityName = "com.example.shop.DetailActivity",
                visibleText = "订单详情\n总计 ¥128",
                contentText = "https://example.com/order/1",
            ),
        )

        assertTrue(prompt.contains("com.example.shop"))
        assertTrue(prompt.contains("订单详情"))
        assertTrue(prompt.contains("https://example.com/order/1"))
        assertTrue("要标明来源: $prompt", prompt.startsWith("[SYSTEM_ASSISTANT_CONTEXT]"))
    }

    @Test
    fun `an empty snapshot says so instead of pretending`() {
        val prompt = AssistHandoff.buildPrompt(AssistSnapshot())

        assertTrue(prompt.contains("assistant_context_unavailable"))
        assertFalse("不能凭空说看到了屏幕: $prompt", prompt.contains("text="))
    }

    @Test
    fun `blank fields are omitted rather than rendered as unknown`() {
        val prompt = AssistHandoff.buildPrompt(
            AssistSnapshot(packageName = "com.example.app", activityName = "  ", visibleText = "  "),
        )

        assertTrue(prompt.contains("com.example.app"))
        assertFalse("空字段不该出现: $prompt", prompt.contains("hint="))
        assertFalse(prompt.contains("text="))
        assertFalse(prompt.contains("未知"))
    }

    @Test
    fun `long screen text is capped so the draft stays usable`() {
        val long = "字".repeat(AssistHandoff.MAX_TEXT_CHARS + 800)

        val prompt = AssistHandoff.buildPrompt(AssistSnapshot(visibleText = long))

        assertTrue("上限之外的文字必须被截断", prompt.length < long.length)
        assertTrue(prompt.length <= AssistHandoff.MAX_TEXT_CHARS + 200)
    }

    @Test
    fun `prompt does not claim an absent screenshot`() {
        val prompt = AssistHandoff.buildPrompt(AssistSnapshot(packageName = "a.b", visibleText = "x"))

        assertFalse(prompt.contains("截图"))
        assertFalse(prompt.contains("看到屏幕"))
    }

    @Test
    fun `only explicitly selected screenshots enter the input`() {
        val snapshot = AssistSnapshot(visibleText = "系统文字", imageBase64 = "image")
        val textOnly = AssistHandoff.draftInput(snapshot, "已编辑", includeImage = false)
        val withImage = AssistHandoff.draftInput(snapshot, "", includeImage = true)

        assertTrue(textOnly.text.contains("已编辑"))
        assertFalse(textOnly.text.contains("系统文字"))
        assertNull(textOnly.imageBase64)
        assertEquals("image", withImage.imageBase64)
        assertTrue(withImage.text.contains("screen material"))
        assertFalse(withImage.text.contains("截图"))
    }

    @Test
    fun `a shared photo keeps the edited caption and is not described as a screen capture`() {
        val snapshot = AssistSnapshot(contentText = "原说明", imageBase64 = "photo", isSharedImage = true)

        val result = AssistHandoff.draftInput(snapshot, "保留的说明", includeImage = true)

        assertEquals("photo", result.imageBase64)
        assertTrue(result.text.contains("shared material"))
        assertTrue(result.text.contains("保留的说明"))
        assertFalse(result.text.contains("原说明"))
        assertFalse(result.text.contains("screen material"))
    }

    @Test
    fun `the inbox holds one snapshot and clears after consuming`() {
        val snapshot = AssistSnapshot(visibleText = "来自助理的上下文")
        publish(snapshot)
        val draft = requireNotNull(AssistInbox.pending.value)
        assertEquals(snapshot, draft.snapshot)

        assertTrue(AssistInbox.consume(draft))
        assertNull("取走后必须清空，否则旋转屏幕会重复填入", AssistInbox.pending.value)
    }

    @Test
    fun `confirmation of an older preview leaves the newer snapshot untouched`() {
        publish(AssistSnapshot(visibleText = "一份旧预览"))
        val old = requireNotNull(AssistInbox.pending.value)
        publish(AssistSnapshot(visibleText = "当前屏幕"))

        assertFalse(AssistInbox.consume(old))
        AssistInbox.dismiss(old)
        val current = requireNotNull(AssistInbox.pending.value)
        assertEquals("当前屏幕", AssistHandoff.previewText(current.snapshot))
    }

    @Test
    fun `reopening the preview keeps the original task`() {
        publish(AssistSnapshot(visibleText = "屏幕文字"))
        val draft = requireNotNull(AssistInbox.pending.value)
        val original = AssistTaskDraft("task-1", "原任务", "composer-1")
        assertEquals(original, draft.pinTask { original })
        assertEquals(original, draft.pinTask { AssistTaskDraft("task-2", "其他任务", "composer-2") })
    }

    @Test
    fun `changed task or composer leaves the preview available for new chat`() {
        publish(AssistSnapshot(visibleText = "屏幕文字"))
        val draft = requireNotNull(AssistInbox.pending.value)
        val target = requireNotNull(draft.pinTask { AssistTaskDraft("task-1", "原任务", "composer-1") })

        assertFalse(AssistInbox.consumeForTask(draft, target.copy(sessionId = "task-2")))
        assertFalse(AssistInbox.consumeForTask(draft, target.copy(recipient = "composer-2")))
        assertTrue(AssistInbox.consume(draft))
    }

    @Test
    fun `same task can accept the preview once even if renamed`() {
        publish(AssistSnapshot(visibleText = "屏幕文字"))
        val draft = requireNotNull(AssistInbox.pending.value)
        val target = requireNotNull(draft.pinTask { AssistTaskDraft("task-1", "原任务", "composer-1") })
        val renamed = target.copy(title = "新名称")

        assertTrue(AssistInbox.consumeForTask(draft, renamed))
        assertFalse(AssistInbox.consumeForTask(draft, renamed))
        assertNull(AssistInbox.pending.value)
    }

    @Test
    fun `late encoding from an older capture cannot replace the current preview`() {
        val oldId = AssistInbox.beginCapture()
        publish(AssistSnapshot(visibleText = "当前内容"))

        assertFalse(AssistInbox.publish(oldId, AssistSnapshot(imageBase64 = "old image")))
        assertEquals("当前内容", AssistInbox.pending.value?.snapshot?.visibleText)
    }

    @Test
    fun `failed activity launch for an older capture does not dismiss current preview`() {
        val oldId = AssistInbox.beginCapture()
        val currentId = AssistInbox.beginCapture()
        assertTrue(AssistInbox.publish(currentId, AssistSnapshot(imageBase64 = "image")))

        AssistInbox.dismissCapture(oldId)
        assertEquals(currentId, AssistInbox.pending.value?.id)
        AssistInbox.dismissCapture(currentId)
        assertNull(AssistInbox.pending.value)
    }
}
