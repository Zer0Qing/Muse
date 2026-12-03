package io.zer0.muse.ui.speech

import io.zer0.ai.core.MessageRole
import io.zer0.muse.asr.ASRState
import io.zer0.muse.asr.ASRStatus
import io.zer0.muse.asr.StreamingAsrCoordinator
import io.zer0.muse.ui.chat.adaptiveSpeakingWatchdogMs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

enum class VoiceConversationState { IDLE, LISTENING, REVIEW, THINKING, SPEAKING }

internal interface VoiceConversationAsr {
    val state: StateFlow<ASRState>
    fun shouldUseApiRecording(): Boolean
    fun startListening(onTranscript: (String) -> Unit): Boolean
    fun stopListening()
    fun cancelListening()
}

internal interface VoiceConversationTts {
    val playbackState: StateFlow<PlaybackState>
    fun speak(text: String, utteranceId: String): Boolean
    fun stop(utteranceId: String)
}

@Suppress("TooManyFunctions")
internal class VoiceConversationController(
    private val bridge: VoiceConversationBridge,
    private val asr: VoiceConversationAsr,
    private val tts: VoiceConversationTts,
    private val unavailableMessage: String,
    private val retryHint: String,
    private val sendFailedHint: String,
    private val replyFailedHint: String,
    private val playbackFailedHint: String,
    private val scope: CoroutineScope,
) {
    private val _state = MutableStateFlow(VoiceConversationState.IDLE)
    val state = _state.asStateFlow()
    private val _transcript = MutableStateFlow("")
    val transcript = _transcript.asStateFlow()
    private val _aiReply = MutableStateFlow("")
    val aiReply = _aiReply.asStateFlow()
    private val _hint = MutableStateFlow<String?>(null)
    val hint = _hint.asStateFlow()
    private val _finishing = MutableStateFlow(false)
    val finishing = _finishing.asStateFlow()
    val asrState = asr.state
    val playbackState = tts.playbackState

    private var observeJob: Job? = null
    private var deadline: Job? = null
    private var captureGeneration = 0L
    private var baseDraft = ""
    private var segmentText = ""
    private var sawRecording = false
    private var replyId: String? = null
    private var spokenUtteranceId: String? = null
    private var heardOwnPlayback = false

    fun startConversation(): Boolean {
        if (_state.value != VoiceConversationState.IDLE && _state.value != VoiceConversationState.REVIEW) return false
        if (!bridge.isCurrentSession() || bridge.isGeneratingReply()) return false
        if (!asr.shouldUseApiRecording()) {
            _hint.value = unavailableMessage
            return false
        }
        if (playbackState.value.status == PlaybackStatus.Playing) return false

        baseDraft = _transcript.value
        segmentText = ""
        sawRecording = false
        _finishing.value = false
        _hint.value = null
        _aiReply.value = ""
        _state.value = VoiceConversationState.LISTENING
        val generation = ++captureGeneration
        val started = asr.startListening { incoming ->
            scope.launch {
                if (generation == captureGeneration && bridge.isCurrentSession()) {
                    saveSegment(incoming)
                }
            }
        }
        if (!started) {
            finishCapture(asrState.value.errorMessage ?: retryHint)
            return false
        }
        armCaptureDeadline()
        observe()
        return true
    }

    fun toggleConversation() {
        when (_state.value) {
            VoiceConversationState.IDLE, VoiceConversationState.REVIEW -> startConversation()
            VoiceConversationState.LISTENING -> finishListening()
            VoiceConversationState.THINKING, VoiceConversationState.SPEAKING -> interruptConversation()
        }
    }

    fun updateTranscript(value: String) {
        if (_state.value == VoiceConversationState.REVIEW) _transcript.value = value
    }

    fun sendDraft() {
        if (_state.value != VoiceConversationState.REVIEW || !bridge.isCurrentSession()) return
        val text = _transcript.value.trim()
        if (text.isEmpty()) return
        val reply = bridge.sendVoiceUtterance(text)
        if (reply == null) {
            _hint.value = sendFailedHint
            return
        }
        replyId = reply
        _transcript.value = ""
        _hint.value = null
        _state.value = VoiceConversationState.THINKING
        observe()
    }

    fun pauseConversation() {
        if (_state.value == VoiceConversationState.LISTENING) {
            finishCapture()
            return
        }
        if (_state.value == VoiceConversationState.THINKING || _state.value == VoiceConversationState.SPEAKING) {
            interruptConversation(stopGeneration = false)
        }
    }

    fun stopConversation() {
        interruptConversation(stopGeneration = false)
        observeJob?.cancel()
        observeJob = null
        _transcript.value = ""
    }

    private fun interruptConversation(stopGeneration: Boolean = true) {
        deadline?.cancel()
        val activeReply = replyId
        replyId = null
        val utterance = spokenUtteranceId
        spokenUtteranceId = null
        val wasListening = _state.value == VoiceConversationState.LISTENING
        _state.value = VoiceConversationState.IDLE
        _finishing.value = false
        _aiReply.value = ""
        _hint.value = null
        if (wasListening) {
            captureGeneration++
            asr.cancelListening()
        }
        utterance?.let(tts::stop)
        if (stopGeneration && bridge.isCurrentSession()) activeReply?.let(bridge::stopGeneration)
    }

    private fun finishListening() {
        if (_finishing.value) return
        if (!asrState.value.isRecording) {
            finishCapture()
            return
        }
        _finishing.value = true
        asr.stopListening()
        armCaptureDeadline()
    }

    private fun saveSegment(incoming: String) {
        if (incoming.isNotBlank()) segmentText = incoming
        _transcript.value = SpeechInput.appendSegment(baseDraft, segmentText)
    }

    private fun finishCapture(error: String? = null) {
        captureGeneration++
        deadline?.cancel()
        saveSegment(asrState.value.transcript)
        val hasText = _transcript.value.isNotBlank()
        _state.value = if (hasText) VoiceConversationState.REVIEW else VoiceConversationState.IDLE
        _finishing.value = false
        _hint.value = error ?: retryHint.takeUnless { hasText }
        baseDraft = ""
        segmentText = ""
        asr.cancelListening()
    }

    private fun armCaptureDeadline() {
        deadline?.cancel()
        deadline = scope.launch {
            delay(StreamingAsrCoordinator.DRAFT_SETTLE_WAIT_MS)
            if (_state.value == VoiceConversationState.LISTENING && (!sawRecording || _finishing.value)) {
                finishCapture()
            }
        }
    }

    private fun observe() {
        if (observeJob?.isActive == true) return
        observeJob = scope.launch {
            combine(asrState, bridge.isCurrent, bridge.isGenerating, bridge.messages, playbackState) { _, _, _, _, _ -> Unit }
                .collect {
                    if (!bridge.isCurrentSession()) {
                        stopConversation()
                        return@collect
                    }
                    when (_state.value) {
                        VoiceConversationState.IDLE, VoiceConversationState.REVIEW -> Unit
                        VoiceConversationState.LISTENING -> handleListening(asrState.value)
                        VoiceConversationState.THINKING -> handleThinking()
                        VoiceConversationState.SPEAKING -> handleSpeaking(playbackState.value)
                    }
                }
        }
    }

    private fun handleListening(asrSnapshot: ASRState) {
        if (asrSnapshot.isRecording) {
            sawRecording = true
            saveSegment(asrSnapshot.transcript)
        } else if (sawRecording || _finishing.value || asrSnapshot.status == ASRStatus.Error || asrSnapshot.transcript.isNotBlank()) {
            finishCapture(asrSnapshot.errorMessage)
        }
    }

    private fun handleThinking() {
        if (bridge.isGeneratingReply()) return
        val expected = replyId ?: return
        val reply = bridge.messages.value.firstOrNull { it.role == MessageRole.ASSISTANT && it.id.toString() == expected }
            ?.content.orEmpty().trim()
        replyId = null
        if (reply.isBlank()) {
            _state.value = VoiceConversationState.IDLE
            _hint.value = replyFailedHint
            return
        }

        _aiReply.value = reply
        val utterance = "voice-turn-$expected"
        if (!tts.speak(reply, utterance)) {
            finishPlayback(playbackFailedHint)
            return
        }
        spokenUtteranceId = utterance
        heardOwnPlayback = false
        _state.value = VoiceConversationState.SPEAKING
        deadline = scope.launch {
            val timeout = adaptiveSpeakingWatchdogMs(reply.length)
            delay(timeout)
            if (playbackState.value.utteranceId == utterance && playbackState.value.status == PlaybackStatus.Playing) {
                delay(timeout)
            }
            if (spokenUtteranceId == utterance) {
                tts.stop(utterance)
                finishPlayback(playbackFailedHint)
            }
        }
    }

    private fun handleSpeaking(playback: PlaybackState) {
        if (playback.utteranceId == spokenUtteranceId) {
            when (playback.status) {
                PlaybackStatus.Playing, PlaybackStatus.Paused -> heardOwnPlayback = true
                PlaybackStatus.Ended -> {
                    finishPlayback()
                    startConversation()
                }
                PlaybackStatus.Idle -> finishPlayback(playbackFailedHint)
            }
        } else if (heardOwnPlayback) {
            finishPlayback(playbackFailedHint)
        }
    }

    private fun finishPlayback(error: String? = null) {
        deadline?.cancel()
        spokenUtteranceId = null
        _state.value = VoiceConversationState.IDLE
        _hint.value = error
    }
}
