package io.zer0.muse.asr

import android.content.Context
import io.zer0.common.Logger
import io.zer0.common.resultOf
import io.zer0.muse.R
import io.zer0.muse.asr.local.LocalModelStoreBridge
import io.zer0.muse.ui.speech.SpeechInput
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** A capture owns its recognizer and draft until it settles or is canceled. */
class StreamingAsrCoordinator(
    private val context: Context,
    private val coroutineScope: CoroutineScope,
    private val configProvider: () -> AsrConfig,
    private val inputProvider: () -> String,
    private val updateInput: ((String) -> String) -> Unit,
    private val onStateChange: (ASRState) -> Unit = {},
    private val controllerFactory: (AsrConfig, Context) -> ASRController? = { cfg, ctx ->
        AsrClientFactory.createController(cfg, ctx)
    },
    private val localModelReadyProvider: () -> Boolean = { LocalModelStoreBridge.isReady() },
    private val systemRecognizerAvailableProvider: () -> Boolean = { SpeechInput.isAvailable(context) },
) {
    private val _state = MutableStateFlow(ASRState())
    val state: StateFlow<ASRState> = _state.asStateFlow()

    private class Capture(
        val controller: ASRController,
        val isCurrent: () -> Boolean,
        val onTranscript: (String) -> Unit,
        val rollback: (() -> Unit)?,
    ) {
        var observeJob: Job? = null
        var deadline: Job? = null
        var onSettled: (() -> Unit)? = null
        var wasRecording = false
        var stopping = false
        var delivered = ""
    }

    private var active: Capture? = null

    private fun publishState(newState: ASRState) {
        _state.value = newState
        onStateChange(newState)
    }

    fun shouldUseApiRecording(): Boolean = configProvider().provider.usesMuseRecorder()

    private fun AsrProviderType.usesMuseRecorder(): Boolean =
        this != AsrProviderType.SYSTEM && this != AsrProviderType.DASHSCOPE_FILE

    fun startStreamingAsr(isCurrent: () -> Boolean = { true }): Boolean =
        startDraftCapture(inputProvider, updateInput, isCurrent)

    internal fun startDraftCapture(
        readDraft: () -> String,
        writeDraft: ((String) -> String) -> Unit,
        isCurrent: () -> Boolean = { true },
    ): Boolean {
        val draft = DraftAmendment(readDraft())
        return startCapture(
            isCurrent = isCurrent,
            onTranscript = { text -> writeDraft { draft.apply(it, text) } },
            rollback = { if (isCurrent()) writeDraft(draft::rollback) },
        )
    }

    fun startVoiceConversationListening(onTranscript: (String) -> Unit): Boolean =
        startCapture(isCurrent = { true }, onTranscript = onTranscript)

    private fun startCapture(
        isCurrent: () -> Boolean,
        onTranscript: (String) -> Unit,
        rollback: (() -> Unit)? = null,
    ): Boolean {
        if (active != null || !isCurrent()) return false
        val config = configProvider()
        if (!config.provider.usesMuseRecorder()) return false
        if (!isAsrInputAvailable(
                provider = config.provider,
                apiKey = config.apiKey,
                localModelReady = localModelReadyProvider(),
                systemRecognizerAvailable = systemRecognizerAvailableProvider(),
            )
        ) {
            val reason = if (config.provider == AsrProviderType.LOCAL_SENSEVOICE) {
                R.string.asr_local_error_model_missing
            } else {
                R.string.asr_missing_api_key_error
            }
            publishState(ASRState(status = ASRStatus.Error, isAvailable = false, errorMessage = context.getString(reason)))
            return false
        }

        val controller = resultOf { controllerFactory(config, context) }.onError { _, error ->
            Logger.w("StreamingAsr", "Could not create the speech recognizer: ${error?.javaClass?.simpleName}")
        }.getOrNull()
        if (controller == null) {
            publishState(ASRState(status = ASRStatus.Error, errorMessage = context.getString(R.string.chat_voice_not_ready)))
            return false
        }

        val capture = Capture(controller, isCurrent, onTranscript, rollback)
        active = capture
        val started = resultOf { controller.start() }.onError { _, error ->
            Logger.w("StreamingAsr", "Could not start speech recognition: ${error?.javaClass?.simpleName}")
        }.getOrNull() != null
        if (!started) {
            finish(capture, ASRState(status = ASRStatus.Error, errorMessage = context.getString(R.string.chat_voice_not_ready)))
            return false
        }

        val initial = controller.state.value
        if (initial.status == ASRStatus.Idle && initial.transcript.isBlank()) {
            publishState(initial.copy(status = ASRStatus.Connecting))
        } else {
            receive(capture, initial)
        }
        if (active !== capture) return initial.status != ASRStatus.Error
        // Process state snapshots on the host dispatcher. The terminal snapshot includes the final transcript.
        capture.observeJob = coroutineScope.launch(start = CoroutineStart.LAZY) {
            controller.state.collect { receive(capture, it) }
        }
        capture.observeJob?.start()
        if (active === capture && state.value.status == ASRStatus.Connecting) armDeadline(capture)
        return true
    }

    private fun receive(capture: Capture, snapshot: ASRState) {
        if (active !== capture) return
        if (!capture.isCurrent()) {
            finish(capture, ASRState())
            return
        }
        val terminal = !snapshot.isRecording &&
            (capture.wasRecording || capture.stopping || snapshot.status == ASRStatus.Error || snapshot.transcript.isNotBlank())
        if (snapshot.transcript.isNotBlank() && snapshot.transcript != capture.delivered) {
            capture.delivered = snapshot.transcript
            capture.onTranscript(snapshot.transcript)
        }
        if (active !== capture) return
        if (terminal) {
            finish(capture, snapshot)
            return
        }
        if (snapshot.status == ASRStatus.Idle) return
        capture.wasRecording = capture.wasRecording || snapshot.isRecording
        if (!capture.stopping && snapshot.status == ASRStatus.Stopping) {
            capture.stopping = true
            armDeadline(capture)
        } else if (!capture.stopping && snapshot.status != ASRStatus.Connecting) {
            capture.deadline?.cancel()
            capture.deadline = null
        }
        publishState(snapshot)
    }

    fun stopVoiceConversationListening() = stopStreamingAsr()

    fun cancelVoiceConversationListening() = dispose()

    fun stopStreamingAsr(onSettled: (() -> Unit)? = null) {
        val capture = active ?: return
        if (capture.onSettled == null) capture.onSettled = onSettled
        if (capture.stopping) return
        capture.stopping = true
        val current = capture.controller.state.value
        if (!current.isRecording) {
            receive(capture, current)
            return
        }
        val stopped = resultOf { capture.controller.stop() }.onError { _, error ->
            Logger.w("StreamingAsr", "Could not stop speech recognition: ${error?.javaClass?.simpleName}")
        }.getOrNull() != null
        if (active !== capture) return
        if (!stopped) {
            finish(capture, errorState(capture, R.string.chat_voice_not_ready))
        } else {
            receive(capture, capture.controller.state.value)
            if (active === capture) armDeadline(capture)
        }
    }

    fun cancelStreamingAsr() {
        val capture = active
        release(capture)
        capture?.rollback?.invoke()
        publishState(ASRState())
    }

    fun dispose() {
        release(active)
        publishState(ASRState())
    }

    private fun armDeadline(capture: Capture) {
        capture.deadline?.cancel()
        capture.deadline = coroutineScope.launch {
            delay(DRAFT_SETTLE_WAIT_MS)
            if (active !== capture) return@launch
            receive(capture, capture.controller.state.value)
            if (active === capture && (capture.stopping || state.value.status == ASRStatus.Connecting)) {
                finish(capture, errorState(capture, R.string.asr_capture_timeout))
            }
        }
    }

    private fun errorState(capture: Capture, message: Int) = capture.controller.state.value.copy(
        status = ASRStatus.Error,
        errorMessage = context.getString(message),
        amplitudes = emptyList(),
    )

    private fun finish(capture: Capture, state: ASRState) {
        if (active !== capture) return
        release(capture)
        publishState(state)
        if (capture.isCurrent()) capture.onSettled?.invoke()
    }

    private fun release(capture: Capture?) {
        active = null
        capture ?: return
        capture.observeJob?.cancel()
        capture.deadline?.cancel()
        resultOf { capture.controller.dispose() }.onError { _, error ->
            Logger.w("StreamingAsr", "Could not dispose speech recognition: ${error?.javaClass?.simpleName}")
        }
    }

    private class DraftAmendment(private val initial: String) {
        private var base = initial
        private var written: String? = null

        fun apply(current: String, transcript: String): String {
            if (written != null && current != written) return current
            if (written == null) base = current
            val next = SpeechInput.appendSegment(base, transcript)
            written = next
            return next
        }

        fun rollback(current: String): String = if (current == written) base else current
    }

    companion object {
        const val DRAFT_SETTLE_WAIT_MS = 20_000L
    }
}
