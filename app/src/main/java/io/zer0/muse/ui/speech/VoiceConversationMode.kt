@file:Suppress("FunctionNaming", "LongMethod", "LongParameterList", "TooManyFunctions")

package io.zer0.muse.ui.speech

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.speech.tts.Voice
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.zer0.common.Logger
import io.zer0.common.ProcessWriteGate
import io.zer0.muse.R
import io.zer0.muse.asr.ASRState
import io.zer0.muse.asr.AsrConfig
import io.zer0.muse.asr.AsrProviderType
import io.zer0.muse.asr.StreamingAsrCoordinator
import io.zer0.muse.data.MediaConfig
import io.zer0.muse.data.SettingsRepository
import io.zer0.muse.data.SpeechProviderResolver
import io.zer0.muse.data.withResolvedEndpoint
import io.zer0.muse.ui.chat.ChatUiState
import io.zer0.muse.ui.chat.ChatViewModel
import io.zer0.muse.ui.chat.effectiveChatSessionId
import io.zer0.muse.ui.common.feedback.MuseToast
import io.zer0.muse.ui.common.form.MuseCapsuleButton
import io.zer0.muse.ui.common.form.MuseSelectionSheet
import io.zer0.muse.ui.common.form.MuseTactileButton
import io.zer0.muse.ui.common.form.MuseTextField
import io.zer0.muse.ui.common.icons.MuseIcons
import io.zer0.muse.ui.common.safeFraction
import io.zer0.muse.ui.common.state.MuseSpinner
import io.zer0.muse.ui.theme.MuseAlpha
import io.zer0.muse.ui.theme.MuseAnimation
import io.zer0.muse.ui.theme.MuseIconSizes
import io.zer0.muse.ui.theme.MuseMotion
import io.zer0.muse.ui.theme.MusePaddings
import io.zer0.muse.ui.theme.MuseShapes
import io.zer0.muse.ui.theme.MuseSpacing
import io.zer0.muse.ui.theme.bodyLargeStrong
import io.zer0.muse.ui.theme.bodyMediumStrong
import io.zer0.muse.ui.theme.pill
import io.zer0.muse.ui.theme.semiLarge
import io.zer0.muse.util.launchSafely
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import org.koin.compose.koinInject

private class ChatViewModelVoiceConversationBridge(
    private val viewModel: ChatViewModel,
    private val origin: VoiceConversationOrigin,
    stateScope: CoroutineScope,
) : VoiceConversationBridge {
    override val assistantName: StateFlow<String> = viewModel.state
        .map { it.currentAssistant?.name.orEmpty() }
        .stateIn(stateScope, SharingStarted.Eagerly, viewModel.state.value.currentAssistant?.name.orEmpty())

    override val isCurrent: StateFlow<Boolean> = viewModel.state
        .map { voiceConversationMatches(it, origin) }
        .stateIn(stateScope, SharingStarted.Eagerly, isCurrentSession())

    override val isGenerating: StateFlow<Boolean> = viewModel.state
        .map { it.isStreaming }
        .stateIn(stateScope, SharingStarted.Eagerly, viewModel.state.value.isStreaming)

    override val messages = viewModel.messages

    override fun isCurrentSession(): Boolean = voiceConversationMatches(viewModel.state.value, origin)
    override fun isGeneratingReply(): Boolean = viewModel.state.value.isStreaming

    override fun sendVoiceUtterance(text: String): String? = viewModel.sendVoiceTurn(origin, text)

    override fun stopGeneration(replyId: String) {
        if (isCurrentSession()) viewModel.stopVoiceTurn(origin, replyId)
    }
}

internal fun voiceConversationMatches(state: ChatUiState, origin: VoiceConversationOrigin): Boolean =
    !ProcessWriteGate.restoring && ProcessWriteGate.generation == origin.restoreGeneration &&
        effectiveChatSessionId(state) == origin.sessionId && (state.currentAssistant?.id ?: "default") == origin.assistantId

/** 真实录音链路到语音 ASR 端口的适配器。 */
private class AndroidVoiceConversationAsr(
    context: Context,
    scope: CoroutineScope,
    configProvider: () -> AsrConfig,
) : VoiceConversationAsr {
    private val coordinator = StreamingAsrCoordinator(
        context = context,
        coroutineScope = scope,
        configProvider = configProvider,
        inputProvider = { "" },
        updateInput = { _ -> },
    )

    override val state: StateFlow<ASRState> = coordinator.state

    override fun shouldUseApiRecording(): Boolean = coordinator.shouldUseApiRecording()

    override fun startListening(onTranscript: (String) -> Unit): Boolean =
        coordinator.startVoiceConversationListening(onTranscript)

    override fun stopListening() {
        coordinator.stopVoiceConversationListening()
    }

    override fun cancelListening() {
        coordinator.cancelVoiceConversationListening()
    }
}

/** 真实 TTS 管理器到语音 TTS 端口的适配器。 */
private class TtsVoiceConversationTts(
    private val manager: TtsManager,
) : VoiceConversationTts {
    override val playbackState: StateFlow<PlaybackState> = manager.playbackState

    override fun speak(text: String, utteranceId: String): Boolean = manager.speak(text, utteranceId)

    override fun stop(utteranceId: String) = manager.stopUtterance(utteranceId)
}

/**
 * 兼容旧调用的完整语音对话模式。内部转换为通用桥接，页面逻辑只保留一份。
 */
@Composable
internal fun VoiceConversationMode(onClose: () -> Unit, viewModel: ChatViewModel, origin: VoiceConversationOrigin) {
    val scope = rememberCoroutineScope()
    val bridge = remember(viewModel, origin, scope) { ChatViewModelVoiceConversationBridge(viewModel, origin, scope) }
    VoiceConversationMode(onClose = onClose, bridge = bridge)
}

/**
 * 完整语音对话模式(全屏覆盖式)。
 *
 * @param onClose 用户点击关闭按钮(X)时回调
 * @param bridge 会话桥接:负责接收识别文本、暴露生成状态与最新回复
 */
@Composable
private fun VoiceConversationMode(onClose: () -> Unit, bridge: VoiceConversationBridge) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val scope = rememberCoroutineScope()
    val settingsRepository: SettingsRepository = koinInject()
    val ttsManager: TtsManager = koinInject()

    val asrConfig by settingsRepository.asrConfigFlow.collectAsStateWithLifecycle(initialValue = AsrConfig())
    val providers by settingsRepository.providersFlow.collectAsStateWithLifecycle(initialValue = emptyList())
    val mediaConfig by settingsRepository.mediaConfigFlow.collectAsStateWithLifecycle(initialValue = MediaConfig())
    val resolvedAsrConfig = remember(asrConfig, providers) {
        asrConfig.withResolvedEndpoint(SpeechProviderResolver.resolveAsr(asrConfig, providers))
    }
    val configState = rememberUpdatedState(resolvedAsrConfig)
    val recognitionMode = stringResource(
        when (resolvedAsrConfig.provider) {
            AsrProviderType.SYSTEM, AsrProviderType.DASHSCOPE_FILE -> R.string.voice_conversation_recognition_setup
            AsrProviderType.LOCAL_SENSEVOICE -> R.string.voice_conversation_recognition_local
            AsrProviderType.DASHSCOPE, AsrProviderType.STEP, AsrProviderType.OPENAI_WHISPER,
            AsrProviderType.OPENAI_REALTIME, AsrProviderType.AGNES -> R.string.voice_conversation_recognition_cloud
        },
    )
    val asr = remember(context, scope) {
        AndroidVoiceConversationAsr(context, scope) { configState.value }
    }
    val tts = remember(ttsManager) { TtsVoiceConversationTts(ttsManager) }
    val unavailableMessage = stringResource(R.string.err_chat_voice_no_asr)
    val retryHint = stringResource(R.string.voice_conversation_retry_hint)
    val sendFailed = stringResource(R.string.voice_conversation_send_failed)
    val replyFailed = stringResource(R.string.voice_conversation_reply_failed)
    val playbackFailed = stringResource(R.string.voice_conversation_playback_failed)
    val controller = remember(bridge, asr, tts, unavailableMessage, retryHint, sendFailed, replyFailed, playbackFailed) {
        VoiceConversationController(
            bridge = bridge,
            asr = asr,
            tts = tts,
            unavailableMessage = unavailableMessage,
            retryHint = retryHint,
            sendFailedHint = sendFailed,
            replyFailedHint = replyFailed,
            playbackFailedHint = playbackFailed,
            scope = scope,
        )
    }

    val conversationState by controller.state.collectAsStateWithLifecycle()
    val transcript by controller.transcript.collectAsStateWithLifecycle()
    val aiReply by controller.aiReply.collectAsStateWithLifecycle()
    val hint by controller.hint.collectAsStateWithLifecycle()
    val finishing by controller.finishing.collectAsStateWithLifecycle()
    val isCurrent by bridge.isCurrent.collectAsStateWithLifecycle()
    val asrState by controller.asrState.collectAsStateWithLifecycle()
    val playbackState by controller.playbackState.collectAsStateWithLifecycle()
    val assistantName by bridge.assistantName.collectAsStateWithLifecycle()
    val fallbackAssistantName = stringResource(R.string.agent_screen_title)
    val voiceModeHint = stringResource(R.string.agent_hub_voice_mode_hint)

    val isRecording = conversationState == VoiceConversationState.LISTENING && asrState.isRecording

    var showVoicePicker by remember { mutableStateOf(false) }

    val micPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) {
            if (lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) controller.startConversation()
        } else {
            MuseToast.show(context.getString(R.string.chat_err_mic_permission))
        }
    }

    val handleMainButton: () -> Unit = {
        val starting = conversationState == VoiceConversationState.IDLE || conversationState == VoiceConversationState.REVIEW
        if (starting && asr.shouldUseApiRecording() && ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.RECORD_AUDIO,
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            micPermissionLauncher.launchSafely(Manifest.permission.RECORD_AUDIO, context)
        } else {
            controller.toggleConversation()
        }
    }

    val handleClose: () -> Unit = {
        controller.stopConversation()
        onClose()
    }

    BackHandler(onBack = handleClose)
    LaunchedEffect(isCurrent) {
        if (!isCurrent) handleClose()
    }
    DisposableEffect(controller, lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) controller.pauseConversation()
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            controller.stopConversation()
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .pointerInput(Unit) {
                awaitPointerEventScope {
                    while (true) awaitPointerEvent()
                }
            }
            .background(MaterialTheme.colorScheme.scrim.copy(alpha = MuseAlpha.titleMuted)),
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
                .imePadding(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = MusePaddings.screen, vertical = MusePaddings.contentGap),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = assistantName.ifBlank { fallbackAssistantName },
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = voiceModeHint,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onPrimary.copy(alpha = MuseAlpha.disabledContent),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                MuseTactileButton(
                    icon = MuseIcons.x,
                    onClick = handleClose,
                    contentDescription = stringResource(R.string.voice_conversation_close_cd),
                    tint = MaterialTheme.colorScheme.onPrimary,
                    size = MuseIconSizes.touchTarget,
                    iconSize = MuseIconSizes.icon,
                )
            }

            if (conversationState != VoiceConversationState.REVIEW) {
                VoiceConversationMainButton(
                    state = conversationState,
                    isRecording = isRecording,
                    finishing = finishing,
                    onClick = handleMainButton,
                    modifier = Modifier.padding(vertical = MusePaddings.sectionGap),
                )
            }

            VoiceConversationStatusPanel(
                state = conversationState,
                transcript = transcript,
                aiReply = aiReply,
                hint = hint,
                recognitionMode = recognitionMode,
                finishing = finishing,
                onTranscriptChange = controller::updateTranscript,
                onRecordMore = handleMainButton,
                onSend = controller::sendDraft,
                amplitudes = asrState.amplitudes,
                playback = playbackState,
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .padding(horizontal = MusePaddings.screen),
            )

            Surface(
                color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = MuseAlpha.statusTint),
                shape = MuseShapes.pill,
                modifier = Modifier
                    .padding(bottom = MusePaddings.sectionGap)
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                    ) { showVoicePicker = true },
            ) {
                Row(
                    modifier = Modifier.padding(
                        horizontal = MuseSpacing.xl,
                        vertical = MuseSpacing.md,
                    ),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(MusePaddings.contentGap),
                ) {
                    Icon(
                        imageVector = MuseIcons.microphone,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onPrimaryContainer,
                        modifier = Modifier.size(MuseIconSizes.iconMedium),
                    )
                    Text(
                        text = stringResource(R.string.voice_conversation_change_voice),
                        style = MaterialTheme.typography.bodyMediumStrong,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                    )
                }
            }
        }
    }

    if (showVoicePicker) {
        MuseSelectionSheet(
            title = stringResource(R.string.voice_conversation_pick_voice_title),
            onDismissRequest = { showVoicePicker = false },
        ) {
            VoicePickerContent(
                voices = ttsManager.getAvailableVoices(),
                currentVoiceName = mediaConfig.ttsVoiceName,
                onSelect = { name ->
                    val newConfig = mediaConfig.copy(ttsVoiceName = name)
                    ttsManager.applyConfig(newConfig)
                    scope.launch {
                        runCatching { settingsRepository.saveMediaConfig(newConfig) }
                            .onFailure { Logger.w("VoiceConversation", "保存语音选择失败: ${it.message}", it) }
                    }
                    showVoicePicker = false
                },
            )
        }
    }
}

/**
 * 语音对话主按钮(大圆形,根据模式状态 + 实际录音状态切换图标与动画)。
 */
@Composable
private fun VoiceConversationMainButton(
    state: VoiceConversationState,
    isRecording: Boolean,
    finishing: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val primary = MaterialTheme.colorScheme.primary
    val onPrimary = MaterialTheme.colorScheme.onPrimary
    val error = MaterialTheme.colorScheme.error
    val mainButtonSize = MuseSpacing.xxxl * 5f
    val mainIconSize = MuseIconSizes.iconEmpty + MuseSpacing.sm

    val pulseScale = if (state == VoiceConversationState.LISTENING && isRecording && !MuseMotion.isReducedMotion()) {
        val transition = rememberInfiniteTransition(label = "voiceMainPulse")
        val animatedScale by transition.animateFloat(
            initialValue = 1f,
            targetValue = 1.1f,
            animationSpec = infiniteRepeatable(
                animation = MuseMotion.tween(MuseAnimation.LOOP_SLOW_MS, easing = FastOutSlowInEasing),
                repeatMode = RepeatMode.Reverse,
            ),
            label = "voiceMainPulseScale",
        )
        animatedScale
    } else {
        1f
    }

    val mainButtonInteraction = remember { MutableInteractionSource() }
    val isMainPressed by mainButtonInteraction.collectIsPressedAsState()
    val pressScale by animateFloatAsState(
        targetValue = if (isMainPressed) 0.96f else 1f,
        animationSpec = MuseMotion.tween(MuseAnimation.FAST_MS),
        label = "voiceMainPress",
    )

    val buttonColor = when {
        state == VoiceConversationState.LISTENING && isRecording -> error
        else -> primary
    }

    val stateCd = if (finishing) stringResource(R.string.voice_conversation_finishing) else stateAccessibilityLabel(state, isRecording)
    Column(
        modifier = modifier,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            modifier = Modifier
                .size(mainButtonSize)
                .scale(pulseScale * pressScale)
                .clip(CircleShape)
                .background(buttonColor)
                .clickable(
                    enabled = !finishing,
                    interactionSource = mainButtonInteraction,
                    indication = null,
                    onClick = onClick,
                )
                .semantics { contentDescription = stateCd },
            contentAlignment = Alignment.Center,
        ) {
            when (state) {
                VoiceConversationState.IDLE, VoiceConversationState.REVIEW -> Icon(
                    imageVector = MuseIcons.microphone,
                    contentDescription = null,
                    tint = onPrimary,
                    modifier = Modifier.size(mainIconSize),
                )
                VoiceConversationState.LISTENING -> Icon(
                    imageVector = if (isRecording) MuseIcons.stop else MuseIcons.microphone,
                    contentDescription = null,
                    tint = onPrimary,
                    modifier = Modifier.size(mainIconSize),
                )
                VoiceConversationState.THINKING -> MuseSpinner(
                    size = mainIconSize,
                    strokeWidth = MuseSpacing.xs,
                    color = onPrimary,
                )
                VoiceConversationState.SPEAKING -> Icon(
                    imageVector = MuseIcons.volume,
                    contentDescription = null,
                    tint = onPrimary,
                    modifier = Modifier.size(mainIconSize),
                )
            }
        }
        Spacer(Modifier.height(MusePaddings.contentGap))
        Text(
            text = if (finishing) stringResource(R.string.voice_conversation_finishing) else stateStatusLabel(state, isRecording),
            style = MaterialTheme.typography.titleMedium,
            color = onPrimary,
            textAlign = TextAlign.Center,
        )
    }
}

/**
 * 状态面板:IDLE 显示提示、LISTENING 显示转写、THINKING 显示加载、SPEAKING 显示 AI 回复与进度。
 */
@Composable
private fun VoiceConversationStatusPanel(
    state: VoiceConversationState,
    transcript: String,
    aiReply: String,
    hint: String?,
    recognitionMode: String,
    finishing: Boolean,
    onTranscriptChange: (String) -> Unit,
    onRecordMore: () -> Unit,
    onSend: () -> Unit,
    amplitudes: List<Float>,
    playback: PlaybackState,
    modifier: Modifier = Modifier,
) {
    val onPrimary = MaterialTheme.colorScheme.onPrimary
    val onPrimaryMedium = onPrimary.copy(alpha = MuseAlpha.disabledContent)

    Box(
        modifier = modifier,
        contentAlignment = Alignment.Center,
    ) {
        when (state) {
            VoiceConversationState.IDLE -> {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    if (!hint.isNullOrBlank()) {
                        Text(
                            text = hint,
                            style = MaterialTheme.typography.bodySmall,
                            color = onPrimaryMedium,
                            textAlign = TextAlign.Center,
                        )
                        Spacer(Modifier.height(MusePaddings.contentGap))
                    }
                    Text(
                        text = stringResource(R.string.voice_conversation_idle_hint),
                        style = MaterialTheme.typography.bodyLarge,
                        color = onPrimaryMedium,
                        textAlign = TextAlign.Center,
                    )
                    Spacer(Modifier.height(MusePaddings.contentGap))
                    Text(
                        text = recognitionMode,
                        style = MaterialTheme.typography.bodySmall,
                        color = onPrimaryMedium,
                        textAlign = TextAlign.Center,
                    )
                    Spacer(Modifier.height(MusePaddings.contentGap))
                    Text(
                        text = stringResource(R.string.voice_conversation_idle_tap_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = onPrimaryMedium,
                        textAlign = TextAlign.Center,
                    )
                }
            }
            VoiceConversationState.LISTENING -> {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    if (!hint.isNullOrBlank()) {
                        Text(
                            text = hint,
                            style = MaterialTheme.typography.bodyLarge,
                            color = onPrimary,
                            textAlign = TextAlign.Center,
                        )
                        Spacer(Modifier.height(MusePaddings.contentGap))
                    }
                    Text(
                        text = stringResource(R.string.voice_conversation_listening),
                        style = MaterialTheme.typography.labelLarge,
                        color = onPrimaryMedium,
                    )
                    if (!finishing) {
                        Spacer(Modifier.height(MusePaddings.contentGap))
                        Text(
                            text = stringResource(R.string.voice_conversation_listening_finish_hint),
                            style = MaterialTheme.typography.bodySmall,
                            color = onPrimaryMedium,
                            textAlign = TextAlign.Center,
                        )
                    }
                    Spacer(Modifier.height(MusePaddings.contentGap))
                    if (amplitudes.isNotEmpty()) {
                        ListeningWaveform(amplitudes = amplitudes)
                        Spacer(Modifier.height(MusePaddings.contentGap))
                    }
                    if (transcript.isNotBlank()) {
                        Surface(
                            color = MaterialTheme.colorScheme.surface.copy(alpha = MuseAlpha.statusTint),
                            shape = MuseShapes.semiLarge,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                text = transcript,
                                style = MaterialTheme.typography.bodyLarge,
                                color = onPrimary,
                                modifier = Modifier.padding(MusePaddings.cardInner),
                                textAlign = TextAlign.Center,
                                maxLines = 6,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
            VoiceConversationState.REVIEW -> {
                Column(verticalArrangement = Arrangement.spacedBy(MusePaddings.contentGap)) {
                    MuseTextField(
                        value = transcript,
                        onValueChange = onTranscriptChange,
                        label = { Text(stringResource(R.string.voice_conversation_transcript)) },
                        maxLines = 5,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (hint != null) {
                        Text(hint, style = MaterialTheme.typography.bodySmall, color = onPrimary)
                    }
                    Text(recognitionMode, style = MaterialTheme.typography.bodySmall, color = onPrimaryMedium)
                    Row(horizontalArrangement = Arrangement.spacedBy(MusePaddings.contentGap)) {
                        MuseCapsuleButton(
                            text = stringResource(R.string.voice_conversation_record_more),
                            onClick = onRecordMore,
                            fillWidth = false,
                        )
                        MuseCapsuleButton(
                            text = stringResource(R.string.action_send),
                            onClick = onSend,
                            enabled = transcript.isNotBlank(),
                            fillWidth = false,
                        )
                    }
                }
            }
            VoiceConversationState.THINKING -> {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    MuseSpinner(
                        size = MuseIconSizes.stopButton,
                        strokeWidth = MuseIconSizes.progressStroke,
                        color = onPrimary,
                    )
                    Spacer(Modifier.height(MusePaddings.contentGap))
                    Text(
                        text = stringResource(R.string.voice_conversation_thinking),
                        style = MaterialTheme.typography.bodyLarge,
                        color = onPrimaryMedium,
                        textAlign = TextAlign.Center,
                    )
                }
            }
            VoiceConversationState.SPEAKING -> {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(
                        text = stringResource(R.string.voice_conversation_speaking),
                        style = MaterialTheme.typography.labelLarge,
                        color = onPrimaryMedium,
                    )
                    Spacer(Modifier.height(MusePaddings.contentGap))
                    if (aiReply.isNotBlank()) {
                        Surface(
                            color = MaterialTheme.colorScheme.surface.copy(alpha = MuseAlpha.statusTint),
                            shape = MuseShapes.semiLarge,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                text = aiReply,
                                style = MaterialTheme.typography.bodyMedium,
                                color = onPrimary,
                                modifier = Modifier.padding(MusePaddings.cardInner),
                                textAlign = TextAlign.Start,
                                maxLines = 12,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    if (playback.totalChunks > 0) {
                        Spacer(Modifier.height(MusePaddings.contentGap))
                        val progress = if (playback.durationMs > 0) {
                            (playback.positionMs.toFloat() / playback.durationMs).coerceIn(0f, 1f)
                        } else {
                            0f
                        }
                        val progressLabel = if (playback.totalChunks > 1) {
                            "${playback.currentChunkIndex + 1}/${playback.totalChunks}"
                        } else {
                            "${(progress * 100).toInt()}%"
                        }
                        Text(
                            text = progressLabel,
                            style = MaterialTheme.typography.labelSmall,
                            color = onPrimaryMedium,
                        )
                    }
                }
            }
        }
    }
}

/** LISTENING 状态下的波形动画(把最近振幅历史渲染成竖条)。 */
@Composable
private fun ListeningWaveform(amplitudes: List<Float>) {
    val onPrimary = MaterialTheme.colorScheme.onPrimary
    Row(
        modifier = Modifier.height(MuseSpacing.xxl + MuseSpacing.xs),
        horizontalArrangement = Arrangement.spacedBy(MuseSpacing.xxs),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        amplitudes.forEach { amp ->
            val fraction = amp.safeFraction(min = 0.05f, fallback = 0.05f)
            val animatedHeight by animateFloatAsState(
                targetValue = fraction,
                animationSpec = MuseMotion.tween(MuseAnimation.FAST_MS),
                label = "voiceWave",
            )
            Box(
                modifier = Modifier
                    .width(MuseIconSizes.waveformBarWidth)
                    .fillMaxHeight(animatedHeight)
                    .clip(CircleShape)
                    .background(onPrimary.copy(alpha = MuseAlpha.titleMuted)),
            )
        }
    }
}

/** 切换语音 Bottom Sheet 内容:列出系统 TTS 可用声音,点击即切换。 */
@Composable
private fun VoicePickerContent(voices: List<Voice>, currentVoiceName: String, onSelect: (String) -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(bottom = MusePaddings.sectionGap),
    ) {
        if (voices.isEmpty()) {
            Text(
                text = stringResource(R.string.voice_conversation_no_voices),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(vertical = MusePaddings.sectionGap),
            )
        } else {
            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = MusePaddings.maxToolSheetListHeight),
            ) {
                items(voices, key = { it.name }) { voice ->
                    val isSelected = voice.name == currentVoiceName
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onSelect(voice.name) }
                            .padding(vertical = MusePaddings.contentGap),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = voice.name,
                                style = if (isSelected) {
                                    MaterialTheme.typography.bodyLargeStrong
                                } else {
                                    MaterialTheme.typography.bodyLarge
                                },
                                color = if (isSelected) {
                                    MaterialTheme.colorScheme.primary
                                } else {
                                    MaterialTheme.colorScheme.onSurface
                                },
                            )
                            Text(
                                text = voice.locale?.displayName.orEmpty(),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        if (isSelected) {
                            Icon(
                                imageVector = MuseIcons.check,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(MuseIconSizes.iconSmall),
                            )
                        }
                    }
                }
            }
        }
    }
}

/** 主按钮无障碍标签(随录音状态变:录音中 = 结束并发送,未录音 = 开始录音)。 */
@Composable
private fun stateAccessibilityLabel(state: VoiceConversationState, isRecording: Boolean): String = when (state) {
    VoiceConversationState.IDLE -> stringResource(R.string.voice_conversation_cd_idle)
    VoiceConversationState.LISTENING -> if (isRecording) {
        stringResource(R.string.voice_conversation_cd_listening)
    } else {
        stringResource(R.string.voice_conversation_cd_listening_waiting)
    }
    VoiceConversationState.REVIEW -> stringResource(R.string.voice_conversation_record_more)
    VoiceConversationState.THINKING -> stringResource(R.string.voice_conversation_cd_thinking)
    VoiceConversationState.SPEAKING -> stringResource(R.string.voice_conversation_cd_speaking)
}

/** 主按钮下方状态文本。 */
@Composable
private fun stateStatusLabel(state: VoiceConversationState, isRecording: Boolean): String = when (state) {
    VoiceConversationState.IDLE -> stringResource(R.string.voice_conversation_state_idle)
    VoiceConversationState.LISTENING -> if (isRecording) {
        stringResource(R.string.voice_conversation_state_listening)
    } else {
        stringResource(R.string.voice_conversation_state_listening_idle)
    }
    VoiceConversationState.REVIEW -> stringResource(R.string.voice_conversation_transcript)
    VoiceConversationState.THINKING -> stringResource(R.string.voice_conversation_state_thinking)
    VoiceConversationState.SPEAKING -> stringResource(R.string.voice_conversation_state_speaking)
}
