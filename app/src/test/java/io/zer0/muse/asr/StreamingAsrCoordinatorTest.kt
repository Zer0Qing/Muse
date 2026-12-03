package io.zer0.muse.asr

import android.content.Context
import io.mockk.every
import io.mockk.mockk
import io.zer0.muse.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class StreamingAsrCoordinatorTest {

    private class FakeAsrController(private val startStatus: ASRStatus = ASRStatus.Listening) : ASRController {
        val _state = MutableStateFlow(ASRState())
        override val state: StateFlow<ASRState> = _state
        var stopCount = 0
        var disposeCount = 0

        override fun start(onTranscriptChange: ((String) -> Unit)?) {
            _state.value = ASRState(status = startStatus, isAvailable = true)
        }

        override fun stop() {
            stopCount++
            _state.value = _state.value.copy(status = ASRStatus.Stopping)
        }

        override fun dispose() {
            disposeCount++
            _state.value = ASRState(status = ASRStatus.Idle, isAvailable = true)
        }

        fun emitTranscript(text: String) {
            _state.value = _state.value.copy(transcript = text)
        }

        fun finishIdle(text: String = _state.value.transcript) {
            _state.value = _state.value.copy(status = ASRStatus.Idle, transcript = text)
        }

        fun fail(msg: String) {
            _state.value = _state.value.copy(status = ASRStatus.Error, errorMessage = msg)
        }
    }

    /**
     * 协调器内部的等待协程必须用 Unconfined 派发：它要能在外部的
     * [FakeAsrController.finishIdle] 一发射状态时就同步恢复，
     * 否则断言只能观察到「等待协程从未被唤醒」，测不出自动发送逻辑本身。
     */
    private fun TestScope.unconfinedScope(): CoroutineScope = CoroutineScope(UnconfinedTestDispatcher(testScheduler))

    private fun mockContext(): Context {
        val ctx = mockk<Context>(relaxed = true)
        every { ctx.getString(R.string.asr_local_error_model_missing) } returns "LOCAL_MODEL_MISSING"
        every { ctx.getString(R.string.asr_missing_api_key_error) } returns "API_KEY_MISSING"
        every { ctx.getString(R.string.asr_capture_timeout) } returns "CAPTURE_TIMEOUT"
        return ctx
    }

    @Test
    fun `shouldUseApiRecording is true for LOCAL_SENSEVOICE and cloud providers, false for SYSTEM`() = runTest {
        var cfg = AsrConfig(provider = AsrProviderType.LOCAL_SENSEVOICE)
        val coord = StreamingAsrCoordinator(
            context = mockContext(),
            coroutineScope = unconfinedScope(),
            configProvider = { cfg },
            inputProvider = { "" },
            updateInput = {},
        )
        assertTrue(coord.shouldUseApiRecording())

        cfg = AsrConfig(provider = AsrProviderType.OPENAI_WHISPER, apiKey = "sk-test")
        assertTrue(coord.shouldUseApiRecording())

        cfg = AsrConfig(provider = AsrProviderType.SYSTEM)
        assertFalse(coord.shouldUseApiRecording())

        cfg = AsrConfig(provider = AsrProviderType.DASHSCOPE_FILE)
        assertFalse(coord.shouldUseApiRecording())
    }

    @Test
    fun `startStreamingAsr publishes local model missing error when SenseVoice not ready`() = runTest {
        val coord = StreamingAsrCoordinator(
            context = mockContext(),
            coroutineScope = unconfinedScope(),
            configProvider = { AsrConfig(provider = AsrProviderType.LOCAL_SENSEVOICE) },
            inputProvider = { "" },
            updateInput = {},
            localModelReadyProvider = { false },
            systemRecognizerAvailableProvider = { false },
        )

        assertFalse(coord.startStreamingAsr())
        assertEquals(ASRStatus.Error, coord.state.value.status)
        assertEquals("LOCAL_MODEL_MISSING", coord.state.value.errorMessage)
    }

    @Test
    fun `local SenseVoice finalizes editable text after controller settles Idle`() = runTest {
        val fake = FakeAsrController()
        var input = "hello"
        var settled = 0
        val coord = StreamingAsrCoordinator(
            context = mockContext(),
            coroutineScope = unconfinedScope(),
            configProvider = { AsrConfig(provider = AsrProviderType.LOCAL_SENSEVOICE) },
            inputProvider = { input },
            updateInput = { transform -> input = transform(input) },
            controllerFactory = { _, _ -> fake },
            localModelReadyProvider = { true },
            systemRecognizerAvailableProvider = { false },
        )

        assertTrue(coord.startStreamingAsr())
        assertEquals(ASRStatus.Listening, coord.state.value.status)

        fake.emitTranscript("world")
        assertEquals("hello world", input)
        fake.emitTranscript("world again")
        assertEquals("hello world again", input)

        coord.stopStreamingAsr { settled++ }
        assertEquals(1, fake.stopCount)
        assertEquals(0, settled)

        fake.finishIdle("world again today")
        assertEquals(1, settled)
        assertEquals("hello world again today", input)
        assertEquals(1, fake.disposeCount)
    }

    @Test
    fun `cancelStreamingAsr restores pre-recording input and blocks stale callbacks`() = runTest {
        val fake = FakeAsrController()
        var input = "draft"
        var settled = 0
        val coord = StreamingAsrCoordinator(
            context = mockContext(),
            coroutineScope = unconfinedScope(),
            configProvider = { AsrConfig(provider = AsrProviderType.LOCAL_SENSEVOICE) },
            inputProvider = { input },
            updateInput = { transform -> input = transform(input) },
            controllerFactory = { _, _ -> fake },
            localModelReadyProvider = { true },
            systemRecognizerAvailableProvider = { false },
        )

        assertTrue(coord.startStreamingAsr())
        fake.emitTranscript("partial voice")
        assertEquals("draft partial voice", input)

        coord.stopStreamingAsr { settled++ }
        coord.cancelStreamingAsr()
        assertEquals("draft", input)
        assertEquals(1, fake.disposeCount)

        // 取消后迟到的回调与状态跳变都必须被 generation 令牌挡掉。
        fake.emitTranscript("late ghost text")
        assertEquals("draft", input)
        fake.finishIdle()
        assertEquals(0, settled)
    }

    @Test
    fun `microphone error lets the caller retain its draft`() = runTest {
        val fake = FakeAsrController()
        var input = "text"
        var settled = 0
        val coord = StreamingAsrCoordinator(
            context = mockContext(),
            coroutineScope = unconfinedScope(),
            configProvider = { AsrConfig(provider = AsrProviderType.OPENAI_WHISPER, apiKey = "sk-1") },
            inputProvider = { input },
            updateInput = { transform -> input = transform(input) },
            controllerFactory = { _, _ -> fake },
            localModelReadyProvider = { false },
            systemRecognizerAvailableProvider = { false },
        )

        assertTrue(coord.startStreamingAsr())
        fake.emitTranscript("partial")
        coord.stopStreamingAsr { settled++ }
        fake.fail("network error")
        assertEquals(1, settled)
        assertEquals("text partial", input)
    }

    @Test
    fun `task recording stays isolated while finalizing and cannot overwrite another draft`() = runTest {
        val fake = FakeAsrController()
        var composer = "Conversation draft"
        var task = "Task draft"
        val nextCapture = FakeAsrController()
        val recognizers = ArrayDeque(listOf(fake, nextCapture))
        val coord = StreamingAsrCoordinator(
            context = mockContext(),
            coroutineScope = unconfinedScope(),
            configProvider = { AsrConfig(provider = AsrProviderType.LOCAL_SENSEVOICE) },
            inputProvider = { composer },
            updateInput = { update -> composer = update(composer) },
            controllerFactory = { _, _ -> recognizers.removeFirst() },
            localModelReadyProvider = { true },
        )
        assertTrue(coord.startDraftCapture({ task }, { update -> task = update(task) }))
        fake.emitTranscript("Partial")
        assertEquals("Task draft Partial", task)
        assertEquals("Conversation draft", composer)
        assertFalse(coord.startStreamingAsr())
        coord.stopStreamingAsr()
        fake.emitTranscript("Final text")
        fake.finishIdle()
        assertEquals("Task draft Final text", task)

        assertTrue(coord.startStreamingAsr())
        fake.emitTranscript("Late from another task")
        assertEquals("Task draft Final text", task)
        assertEquals("Conversation draft", composer)
        nextCapture.emitTranscript("New text")
        assertEquals("Conversation draft New text", composer)
        coord.dispose()
    }

    @Test
    fun `canceling task recording restores only the task draft`() = runTest {
        var composer = "Conversation draft"
        var task = "Task draft"
        val fake = FakeAsrController()
        val coord = StreamingAsrCoordinator(
            context = mockContext(),
            coroutineScope = unconfinedScope(),
            configProvider = { AsrConfig(provider = AsrProviderType.LOCAL_SENSEVOICE) },
            inputProvider = { composer },
            updateInput = { update -> composer = update(composer) },
            controllerFactory = { _, _ -> fake },
            localModelReadyProvider = { true },
        )
        assertTrue(coord.startDraftCapture({ task }, { update -> task = update(task) }))
        fake.emitTranscript("Partial")
        coord.cancelStreamingAsr()
        fake.emitTranscript("Late transcript")
        assertEquals("Task draft", task)
        assertEquals("Conversation draft", composer)
    }

    @Test
    fun `a stop without a caller callback times out and preserves the captured draft`() = runTest {
        val fake = FakeAsrController()
        var input = "draft"
        val coord = StreamingAsrCoordinator(
            context = mockContext(),
            coroutineScope = unconfinedScope(),
            configProvider = { AsrConfig(provider = AsrProviderType.LOCAL_SENSEVOICE) },
            inputProvider = { input },
            updateInput = { transform -> input = transform(input) },
            controllerFactory = { _, _ -> fake },
            localModelReadyProvider = { true },
        )
        assertTrue(coord.startStreamingAsr())
        fake.emitTranscript("partial")
        coord.stopStreamingAsr()
        coord.stopStreamingAsr()
        advanceTimeBy(StreamingAsrCoordinator.DRAFT_SETTLE_WAIT_MS)
        runCurrent()

        assertEquals(ASRStatus.Error, coord.state.value.status)
        assertEquals("CAPTURE_TIMEOUT", coord.state.value.errorMessage)
        assertEquals(1, fake.stopCount)
        assertEquals(1, fake.disposeCount)
        fake.finishIdle("too late")
        assertEquals("draft partial", input)
    }

    @Test
    fun `a recognizer stuck connecting is released even before the user stops`() = runTest {
        val fake = FakeAsrController(ASRStatus.Connecting)
        val coord = StreamingAsrCoordinator(
            context = mockContext(),
            coroutineScope = unconfinedScope(),
            configProvider = { AsrConfig(provider = AsrProviderType.LOCAL_SENSEVOICE) },
            inputProvider = { "" },
            updateInput = {},
            controllerFactory = { _, _ -> fake },
            localModelReadyProvider = { true },
        )
        assertTrue(coord.startStreamingAsr())
        assertEquals(ASRStatus.Connecting, coord.state.value.status)
        advanceTimeBy(StreamingAsrCoordinator.DRAFT_SETTLE_WAIT_MS)
        runCurrent()

        assertEquals("CAPTURE_TIMEOUT", coord.state.value.errorMessage)
        assertEquals(1, fake.disposeCount)
    }

    @Test
    fun `an invalidated owner or an explicit text edit is preserved`() = runTest {
        val old = FakeAsrController()
        val next = FakeAsrController()
        val recognizers = ArrayDeque(listOf(old, next))
        var current = true
        var input = "before"
        val coord = StreamingAsrCoordinator(
            context = mockContext(),
            coroutineScope = unconfinedScope(),
            configProvider = { AsrConfig(provider = AsrProviderType.LOCAL_SENSEVOICE) },
            inputProvider = { input },
            updateInput = { update -> input = update(input) },
            controllerFactory = { _, _ -> recognizers.removeFirst() },
            localModelReadyProvider = { true },
        )
        assertTrue(coord.startStreamingAsr { current })
        current = false
        input = "another conversation"
        old.emitTranscript("older draft text")
        assertEquals("another conversation", input)
        assertEquals(1, old.disposeCount)

        current = true
        assertTrue(coord.startStreamingAsr { current })
        next.emitTranscript("partial")
        input = "explicit user edit"
        next.emitTranscript("replacement text")
        coord.cancelStreamingAsr()
        assertEquals("explicit user edit", input)
    }
}
