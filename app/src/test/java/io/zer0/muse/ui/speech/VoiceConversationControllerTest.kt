package io.zer0.muse.ui.speech

import io.zer0.ai.core.MessageRole
import io.zer0.ai.core.UIMessage
import io.zer0.muse.asr.ASRState
import io.zer0.muse.asr.ASRStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class VoiceConversationControllerTest {
    @Test
    fun finishingRecordingKeepsCorrectedFinalTextForExplicitSubmission() = runTest {
        val voice = VoiceFixture(backgroundScope)
        voice.controller.startConversation()
        runCurrent()

        voice.asr.emitPartial("testing one")
        voice.controller.toggleConversation()
        voice.controller.toggleConversation()
        assertEquals(1, voice.asr.stopCount)
        assertTrue(voice.controller.finishing.value)
        voice.asr.finish("texting one")
        runCurrent()

        assertEquals(VoiceConversationState.REVIEW, voice.controller.state.value)
        assertEquals("texting one", voice.controller.transcript.value)
        assertTrue(voice.bridge.sent.isEmpty())
        voice.controller.updateTranscript("edited transcript")
        voice.controller.sendDraft()
        voice.controller.sendDraft()
        assertEquals(listOf("edited transcript"), voice.bridge.sent)
    }

    @Test
    fun providerEndingLeavesDraftAndFailedSendKeepsItEditable() = runTest {
        val voice = VoiceFixture(backgroundScope)
        voice.controller.startConversation()
        runCurrent()
        voice.asr.finish("first words", error = "offline")
        runCurrent()

        assertEquals(VoiceConversationState.REVIEW, voice.controller.state.value)
        assertEquals("offline", voice.controller.hint.value)
        assertTrue(voice.bridge.sent.isEmpty())
        voice.bridge.acceptsSend = false
        voice.controller.sendDraft()
        assertEquals("first words", voice.controller.transcript.value)
        assertEquals("send failed", voice.controller.hint.value)

        voice.controller.toggleConversation()
        runCurrent()
        assertEquals(VoiceConversationState.LISTENING, voice.controller.state.value)
        voice.asr.finish("more words")
        runCurrent()
        assertEquals("first words more words", voice.controller.transcript.value)
        assertTrue(voice.bridge.sent.isEmpty())
    }

    @Test
    fun separateRecordingsPreserveAnIntentionalRepeatedPhrase() = runTest {
        val voice = VoiceFixture(backgroundScope)
        voice.controller.startConversation()
        runCurrent()
        voice.asr.finish("repeat this")
        runCurrent()

        voice.controller.toggleConversation()
        runCurrent()
        voice.asr.finish("repeat this")
        runCurrent()

        assertEquals("repeat this repeat this", voice.controller.transcript.value)
        assertTrue(voice.bridge.sent.isEmpty())
    }

    @Test
    fun repeatedReplyTextIsReadFromItsOwnMessageEvenWithAnUnrelatedReply() = runTest {
        val voice = VoiceFixture(backgroundScope)
        voice.bridge.messages.value = listOf(UIMessage(role = MessageRole.ASSISTANT, content = "Same reply"))
        voice.controller.startConversation()
        runCurrent()
        voice.asr.finish("new question")
        runCurrent()
        voice.controller.sendDraft()
        voice.bridge.messages.value += UIMessage(role = MessageRole.ASSISTANT, content = "Unrelated reply")
        runCurrent()
        assertTrue(voice.tts.spoken.isEmpty())

        voice.bridge.finish("Same reply")
        runCurrent()
        val utterance = "voice-turn-${voice.bridge.reply.id}"
        assertEquals(listOf("Same reply" to utterance), voice.tts.spoken)
        assertEquals(VoiceConversationState.SPEAKING, voice.controller.state.value)
        voice.tts.playbackState.value = PlaybackState(PlaybackStatus.Ended, utteranceId = utterance)
        runCurrent()
        assertEquals(2, voice.asr.startCount)
        assertEquals(VoiceConversationState.LISTENING, voice.controller.state.value)
    }

    @Test
    fun switchingSessionInvalidatesLateAsrAndPreventsSend() = runTest {
        val voice = VoiceFixture(backgroundScope)
        voice.controller.startConversation()
        runCurrent()
        val latePartial = voice.asr.callback
        voice.bridge.isCurrent.value = false
        latePartial?.invoke("text from old session")
        voice.controller.sendDraft()
        runCurrent()

        assertEquals(VoiceConversationState.IDLE, voice.controller.state.value)
        assertEquals("", voice.controller.transcript.value)
        assertTrue(voice.bridge.sent.isEmpty())
        assertEquals(1, voice.asr.cancelCount)
    }

    @Test
    fun backgroundStopsCaptureAndPreservesOnlyTheExistingDraft() = runTest {
        val voice = VoiceFixture(backgroundScope)
        voice.controller.startConversation()
        runCurrent()
        voice.asr.emitPartial("before background")
        val latePartial = voice.asr.callback
        voice.controller.pauseConversation()
        latePartial?.invoke("late replacement")
        runCurrent()

        assertEquals(1, voice.asr.cancelCount)
        assertEquals(VoiceConversationState.REVIEW, voice.controller.state.value)
        assertEquals("before background", voice.controller.transcript.value)
        assertTrue(voice.bridge.sent.isEmpty())
        assertFalse(voice.asr.state.value.isRecording)
    }

    @Test
    fun manualInterruptionStopsOnlyTheSubmittedReply() = runTest {
        val voice = VoiceFixture(backgroundScope)
        voice.controller.startConversation()
        runCurrent()
        voice.asr.finish("question")
        runCurrent()
        voice.controller.sendDraft()
        voice.controller.toggleConversation()
        voice.bridge.finish("late reply")
        runCurrent()

        assertEquals(listOf(voice.bridge.reply.id.toString()), voice.bridge.stopped)
        assertTrue(voice.tts.spoken.isEmpty())
    }

    @Test
    fun unavailablePlaybackKeepsReplyInConversationAndDoesNotReopenMicrophone() = runTest {
        val voice = VoiceFixture(backgroundScope)
        voice.tts.available = false
        voice.controller.startConversation()
        runCurrent()
        voice.asr.finish("question")
        runCurrent()
        voice.controller.sendDraft()
        voice.bridge.finish("readable reply")
        runCurrent()

        assertEquals(VoiceConversationState.IDLE, voice.controller.state.value)
        assertEquals("read failed", voice.controller.hint.value)
        assertEquals("readable reply", voice.controller.aiReply.value)
        assertEquals(1, voice.asr.startCount)
        assertEquals(listOf("question"), voice.bridge.sent)
    }

    private class VoiceFixture(scope: CoroutineScope) {
        val bridge = FakeBridge()
        val asr = FakeAsr()
        val tts = FakeTts()
        val controller = VoiceConversationController(
            bridge, asr, tts, "unavailable", "try again", "send failed", "no reply", "read failed", scope,
        )
    }

    private class FakeBridge : VoiceConversationBridge {
        override val assistantName = MutableStateFlow("Assistant")
        override val isCurrent = MutableStateFlow(true)
        override val isGenerating = MutableStateFlow(false)
        override val messages = MutableStateFlow(emptyList<UIMessage>())
        val reply = UIMessage(role = MessageRole.ASSISTANT, content = "")
        val sent = mutableListOf<String>()
        val stopped = mutableListOf<String>()
        var acceptsSend = true

        override fun isCurrentSession() = isCurrent.value
        override fun isGeneratingReply() = isGenerating.value

        override fun sendVoiceUtterance(text: String): String? {
            if (!acceptsSend) return null
            sent += text
            messages.value += reply
            isGenerating.value = true
            return reply.id.toString()
        }

        override fun stopGeneration(replyId: String) {
            stopped += replyId
        }

        fun finish(text: String) {
            messages.value = messages.value.map { if (it.id == reply.id) it.copy(content = text) else it }
            isGenerating.value = false
        }
    }

    private class FakeAsr : VoiceConversationAsr {
        override val state = MutableStateFlow(ASRState())
        var callback: ((String) -> Unit)? = null
        var startCount = 0
        var stopCount = 0
        var cancelCount = 0

        override fun shouldUseApiRecording() = true

        override fun startListening(onTranscript: (String) -> Unit): Boolean {
            ++startCount
            callback = onTranscript
            state.value = ASRState(status = ASRStatus.Listening)
            return true
        }

        override fun stopListening() {
            ++stopCount
            state.value = state.value.copy(status = ASRStatus.Stopping)
        }

        override fun cancelListening() {
            ++cancelCount
            state.value = ASRState()
        }

        fun emitPartial(text: String) {
            state.value = state.value.copy(transcript = text)
            callback?.invoke(text)
        }

        fun finish(text: String, error: String? = null) {
            val status = if (error == null) ASRStatus.Idle else ASRStatus.Error
            state.value = ASRState(status = status, transcript = text, errorMessage = error)
        }
    }

    private class FakeTts : VoiceConversationTts {
        override val playbackState = MutableStateFlow(PlaybackState())
        val spoken = mutableListOf<Pair<String, String>>()
        var available = true

        override fun speak(text: String, utteranceId: String): Boolean {
            if (!available) return false
            spoken += text to utteranceId
            playbackState.value = PlaybackState(PlaybackStatus.Playing, utteranceId = utteranceId)
            return true
        }

        override fun stop(utteranceId: String) {
            if (playbackState.value.utteranceId == utteranceId) playbackState.value = PlaybackState()
        }
    }
}
