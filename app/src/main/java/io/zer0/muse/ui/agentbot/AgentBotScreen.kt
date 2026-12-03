@file:Suppress("LongMethod", "CyclomaticComplexMethod")

package io.zer0.muse.ui.agentbot

import io.zer0.muse.ui.common.form.MuseTextAction
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import coil.compose.AsyncImage
import com.kyant.backdrop.backdrops.layerBackdrop
import com.kyant.backdrop.backdrops.rememberLayerBackdrop
import io.github.fletchmckee.liquid.liquefiable
import io.github.fletchmckee.liquid.rememberLiquidState
import io.zer0.ai.core.ProviderConfig
import io.zer0.common.Logger
import io.zer0.muse.R
import io.zer0.muse.automation.tools.DeviceWorkflowCheckpointState
import io.zer0.muse.automation.tools.DeviceWorkflowPause
import io.zer0.muse.automation.tools.DeviceWorkflowRecovery
import io.zer0.muse.automation.ui.WorkflowResolutionDialog
import io.zer0.muse.data.agentbot.AgentBotError
import io.zer0.muse.data.agentbot.AgentBotScopeState
import io.zer0.muse.data.agentbot.AgentBotUiState
import io.zer0.muse.data.agentbot.AgentSuggestion
import io.zer0.muse.data.agentbot.AgentWatcherEngine
import io.zer0.muse.data.agentbot.BotCardKind
import io.zer0.muse.data.agentbot.BotCardStatus
import io.zer0.muse.data.agentbot.ReconnectActionKind
import io.zer0.muse.data.agentbot.ReconnectCardPayload
import io.zer0.muse.data.computenode.ComputeNodeMode
import io.zer0.muse.data.computenode.RemoteComputeNodeEntity
import io.zer0.muse.ui.navigation.LocalNativeChatLinkSource
import io.zer0.muse.ui.navigation.NativeChatLinkSource
import io.zer0.muse.ui.common.feedback.MuseDialog
import io.zer0.muse.ui.common.feedback.MuseToast
import io.zer0.muse.ui.common.form.IosCapsuleButtonVariant
import io.zer0.muse.ui.common.form.MuseBottomSheet
import io.zer0.muse.ui.common.form.MuseCapsuleButton
import io.zer0.muse.ui.common.icons.MuseIcons
import io.zer0.muse.ui.common.settings.ConfirmDeleteDialog
import io.zer0.muse.ui.common.state.MuseIndeterminateProgressBar
import io.zer0.muse.ui.common.surface.MuseListItem
import io.zer0.muse.ui.markdown.MarkdownText
import io.zer0.muse.ui.speech.SpeechInput
import io.zer0.muse.ui.theme.MuseBorderWidth
import io.zer0.muse.ui.theme.MuseButtonSize
import io.zer0.muse.ui.theme.MuseElevation
import io.zer0.muse.ui.theme.MuseIconSizes
import io.zer0.muse.ui.theme.MusePaddings
import io.zer0.muse.ui.theme.MuseShapes
import io.zer0.muse.ui.theme.MuseSpacing
import io.zer0.muse.ui.theme.pill
import io.zer0.muse.util.launchSafely
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import org.koin.core.context.GlobalContext

/**
 * 沉浸式个人智能体主画布（Messaging-First + Generative UI）。
 *
 * 彻底废弃旧版上下分屏工单看板，回归单一全屏对话流：
 * - 顶部轻浮头像与胶囊名牌 + 右侧工作台按钮；
 * - 有后台任务、待拍板审批或活跃虚拟屏时自动滑出单行灵动状态条；
 * - 消息气泡支持底角压边 Emoji 反应贴纸、内联来源链接与长按快捷菜单；
 * - 任务进度卡、拍板审批卡、后续建议卡、主动简报卡与产物卡均作为对话流一等公民自然穿插；
 * - 底部悬浮药丸输入栏永不因后台任务而阻塞。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun AgentBotScreen(
    viewModel: AgentBotViewModel,
    modifier: Modifier = Modifier,
    assistantName: String = "",
    avatarUri: String? = null,
    modelName: String = "",
    providers: List<ProviderConfig> = emptyList(),
    onOpenModel: (() -> Unit)? = null,
    onOpenProviderSettings: (() -> Unit)? = null,
    onOpenRuntimeInstall: (() -> Unit)? = null,
    onOpenMcpConnections: (() -> Unit)? = null,
    onOpenTask: ((String) -> Unit)? = null,
    onOpenArtifact: ((String) -> Unit)? = null,
    onOpenArtifactCenter: (() -> Unit)? = null,
    onSwitchAssistant: ((String) -> Unit)? = null,
    onOpenGroupChats: (() -> Unit)? = null,
    onOpenCollaboration: (() -> Unit)? = null,
    onOpenAgentInbox: (() -> Unit)? = null,
    topOverlayInset: Dp = MuseSpacing.xxs,
    showFloatingHeader: Boolean = true,
    externalWorkbenchTab: AgentWorkbenchTab? = null,
    onExternalWorkbenchTabConsumed: () -> Unit = {},
) {
    val composer by viewModel.composer.collectAsStateWithLifecycle()
    val transcript by viewModel.transcript.collectAsStateWithLifecycle()
    val busy by viewModel.busy.collectAsStateWithLifecycle()
    val streaming by viewModel.streaming.collectAsStateWithLifecycle()
    val foregroundMcpApproval by viewModel.foregroundMcpApproval.collectAsStateWithLifecycle()
    val scopeState by viewModel.scopeState.collectAsStateWithLifecycle()
    val suggestions by viewModel.suggestions.collectAsStateWithLifecycle()
    val aboutYouProfile by viewModel.aboutYouProfile.collectAsStateWithLifecycle()
    val connectorHealth by viewModel.connectorHealth.collectAsStateWithLifecycle()
    val computeNodes by viewModel.computeNodes.collectAsStateWithLifecycle()
    val computeNodeSnapshots by viewModel.computeNodeSnapshots.collectAsStateWithLifecycle()
    val computeNodeSetup by viewModel.computeNodeSetup.collectAsStateWithLifecycle()
    val computeTerminal by viewModel.computeTerminal.collectAsStateWithLifecycle()
    val computeFiles by viewModel.computeFiles.collectAsStateWithLifecycle()
    val hasOlderTranscript by viewModel.hasOlderTranscript.collectAsStateWithLifecycle()
    val loadingOlderTranscript by viewModel.loadingOlderTranscript.collectAsStateWithLifecycle()
    val taskDetails by viewModel.taskDetails.collectAsStateWithLifecycle()
    val candidatePreview by viewModel.candidatePreview.collectAsStateWithLifecycle()
    val sandboxLogs by viewModel.sandboxLogs.collectAsStateWithLifecycle()
    val activeVirtualDisplays by viewModel.activeVirtualDisplays.collectAsStateWithLifecycle()
    val displaysByRecentActivity = remember(activeVirtualDisplays) {
        activeVirtualDisplays.values.sortedBy { it.updatedAt }
    }
    val activeVirtualDisplay = displaysByRecentActivity.lastOrNull()
    val activeVirtualDisplayByTask = remember(displaysByRecentActivity) { displaysByRecentActivity.associateBy { it.taskId } }
    val remoteBrowser by viewModel.remoteBrowser.collectAsStateWithLifecycle()
    var showRemoteBrowser by rememberSaveable { mutableStateOf(false) }
    val modelRoutes by viewModel.modelRoutes.collectAsStateWithLifecycle()
    val routines by viewModel.routinesFlow.collectAsStateWithLifecycle(initialValue = emptyList())
    val watchers by viewModel.watchersFlow.collectAsStateWithLifecycle(initialValue = emptyList())
    val goals by viewModel.goalsFlow.collectAsStateWithLifecycle(initialValue = emptyList())
    val spaces by viewModel.spacesFlow.collectAsStateWithLifecycle(initialValue = emptyList())
    val refreshingSpaceIds by viewModel.refreshingSpaceIds.collectAsStateWithLifecycle()
    val teachState by viewModel.teachState.collectAsStateWithLifecycle()
    val teachReview by viewModel.teachReview.collectAsStateWithLifecycle()
    val preferenceDraft by viewModel.preferenceDraft.collectAsStateWithLifecycle()
    val replyPreference by viewModel.replyPreference.collectAsStateWithLifecycle()
    val replyPreferenceEditor by viewModel.replyPreferenceEditor.collectAsStateWithLifecycle()
    val chatSkillDraft by viewModel.chatSkillDraft.collectAsStateWithLifecycle()
    val selectedChatSkill by viewModel.selectedChatSkill.collectAsStateWithLifecycle()
    val assistants by viewModel.assistantsFlow.collectAsStateWithLifecycle(initialValue = emptyList())
    val channels by viewModel.channelsFlow.collectAsStateWithLifecycle()
    val squadIdentities by viewModel.squadIdentityBindings.collectAsStateWithLifecycle()
    val artifacts by viewModel.artifactsFlow.collectAsStateWithLifecycle(initialValue = emptyList())
    val chatPreferences by viewModel.chatPreferencesFlow.collectAsStateWithLifecycle(
        initialValue = io.zer0.muse.data.ChatPreferences(),
    )
    val webSearchConfig by viewModel.webSearchConfigFlow.collectAsStateWithLifecycle(
        initialValue = io.zer0.muse.web.WebSearchConfig(),
    )
    val knowledgeDocs by viewModel.knowledgeDocsFlow.collectAsStateWithLifecycle(initialValue = emptyList())
    val deepThinkingEnabled by viewModel.deepThinkingEnabled.collectAsStateWithLifecycle()
    val deepThinkingLevel by viewModel.deepThinkingLevel.collectAsStateWithLifecycle()
    val asrConfig by viewModel.asrConfig.collectAsStateWithLifecycle()
    val asrState by viewModel.asrState.collectAsStateWithLifecycle()
    val taskVoiceDraft by viewModel.taskVoiceDraft.collectAsStateWithLifecycle()
    val taskSteeringSelection by viewModel.taskSteeringSelection.collectAsStateWithLifecycle()
    val localModelReady by io.zer0.muse.asr.local.LocalModelStoreBridge.readyFlow.collectAsStateWithLifecycle()

    val context = LocalContext.current
    val systemRecognizerAvailable = remember(context) { SpeechInput.isAvailable(context) }
    val showMic = io.zer0.muse.asr.isAsrInputAvailable(
        provider = asrConfig.provider,
        apiKey = asrConfig.apiKey,
        localModelReady = localModelReady,
        systemRecognizerAvailable = systemRecognizerAvailable,
    )
    var systemRecording by remember { mutableStateOf(false) }
    var systemSpeechTarget by rememberSaveable { mutableStateOf<String?>(null) }
    var systemSpeechInFlight by rememberSaveable { mutableStateOf(false) }
    val coroutineScope = rememberCoroutineScope()
    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
    val voiceUnavailableText = stringResource(R.string.agent_hub_voice_unavailable)
    val voiceRecordingPrompt = stringResource(R.string.agent_hub_voice_recording)

    val micPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (!granted) {
            MuseToast.show(context.getString(R.string.chat_err_mic_permission))
        }
    }

    val lifecycleOwnerForAsr = LocalLifecycleOwner.current
    androidx.compose.runtime.DisposableEffect(lifecycleOwnerForAsr, viewModel) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) {
                systemRecording = false
                viewModel.disposeAsr()
            }
        }
        lifecycleOwnerForAsr.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwnerForAsr.lifecycle.removeObserver(observer)
            systemRecording = false
            viewModel.disposeAsr()
        }
    }

    val pickVisualMedia = io.zer0.muse.ui.chat.rememberVisualAttachmentPicker(
        maxItems = AgentBotUiState.MAX_PENDING_IMAGES,
        currentRecipient = viewModel::composerRecipient,
        onSelected = { request, uris -> viewModel.addPendingImages(request.recipient, uris, context) },
    )

    val voiceLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val target = systemSpeechTarget
        systemSpeechTarget = null
        systemSpeechInFlight = false
        val spoken = SpeechInput.parseResult(result.resultCode, result.data?.extras)
        if (spoken != null) viewModel.applySystemVoiceDraft(target, spoken)
    }

    val projection = when (val state = scopeState) {
        is AgentBotScopeState.Content -> state.projection
        is AgentBotScopeState.Error -> state.lastContent
        AgentBotScopeState.Empty,
        AgentBotScopeState.Loading,
        -> null
    }
    val scopeError = scopeState is AgentBotScopeState.Error
    val isLoading = scopeState is AgentBotScopeState.Loading

    var deleteTarget by remember { mutableStateOf<AgentBotUiState.PublishedMessage?>(null) }
    var workbenchTab by rememberSaveable { mutableStateOf<AgentWorkbenchTab?>(null) }
    var workbenchPreviewId by rememberSaveable { mutableStateOf<Int?>(null) }
    var showComputeNodeSetup by rememberSaveable { mutableStateOf(false) }
    var sshRepairTarget by remember { mutableStateOf<RemoteComputeNodeEntity?>(null) }
    var showKnowledgePicker by rememberSaveable { mutableStateOf(false) }
    var viewerMedia by remember { mutableStateOf<Pair<List<String>, Int>?>(null) }

    val openComputerForTask: (String) -> Unit = { taskId ->
        val browser = remoteBrowser
        when {
            browser != null && browser.taskId == taskId -> showRemoteBrowser = true
            taskId in activeVirtualDisplayByTask -> {
                workbenchPreviewId = activeVirtualDisplayByTask[taskId]?.displayId
                workbenchTab = AgentWorkbenchTab.FOLLOW_UP
            }
            viewModel.hasOnlineComputeNode() -> {
                showRemoteBrowser = true
                viewModel.openRemoteBrowserForTask(taskId)
            }
            else -> workbenchTab = AgentWorkbenchTab.FOLLOW_UP
        }
    }
    val handleFixReconnect: (ReconnectActionKind?) -> Unit = { action ->
        when (action) {
            ReconnectActionKind.API_KEY -> onOpenProviderSettings?.invoke()
            ReconnectActionKind.RUNTIME -> onOpenRuntimeInstall?.invoke()
            ReconnectActionKind.ACCESSIBILITY -> openAccessibilitySettings(context)
            ReconnectActionKind.CHANNEL -> workbenchTab = AgentWorkbenchTab.SQUAD
            ReconnectActionKind.COMPUTE_NODE -> {
                workbenchTab = AgentWorkbenchTab.SQUAD
                viewModel.refreshComputeNodes()
            }
            null -> viewModel.refreshConnectorHealth()
        }
    }

    LaunchedEffect(externalWorkbenchTab) {
        if (externalWorkbenchTab != null) {
            workbenchTab = externalWorkbenchTab
            onExternalWorkbenchTabConsumed()
        }
    }
    LaunchedEffect(workbenchTab) {
        if (workbenchTab != null) {
            viewModel.refreshConnectorHealth()
            viewModel.refreshComputeNodes()
        }
    }

    val transcriptListState = rememberLazyListState()
    var shouldFollowTranscript by rememberSaveable { mutableStateOf(true) }
    LaunchedEffect(transcriptListState) {
        snapshotFlow {
            val layout = transcriptListState.layoutInfo
            layout.totalItemsCount == 0 ||
                (layout.visibleItemsInfo.lastOrNull()?.index ?: -1) >= layout.totalItemsCount - 2
        }.collect { shouldFollowTranscript = it }
    }

    val lifecycleOwner = LocalLifecycleOwner.current
    LaunchedEffect(lifecycleOwner) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (true) {
                viewModel.tickScheduler()
                viewModel.runTurnOnce()
                delay(3_000)
            }
        }
    }

    LaunchedEffect(transcript.lastOrNull()?.messageId, streaming.active) {
        if (!shouldFollowTranscript || !chatPreferences.autoScrollToBottom) return@LaunchedEffect
        snapshotFlow { transcriptListState.layoutInfo.totalItemsCount }.first { it > 0 }
        val lastIndex = transcriptListState.layoutInfo.totalItemsCount - 1
        if (lastIndex >= 0) {
            transcriptListState.animateScrollToItem(lastIndex)
        }
    }
    LaunchedEffect(streaming.active) {
        if (!streaming.active) return@LaunchedEffect
        var lastScrollUptime = 0L
        snapshotFlow { streaming.text.length }
            .collect { length ->
                if (length <= 0 || !shouldFollowTranscript || !chatPreferences.autoScrollToBottom) return@collect
                val now = android.os.SystemClock.uptimeMillis()
                if (now - lastScrollUptime >= 280L) {
                    val lastIndex = transcriptListState.layoutInfo.totalItemsCount - 1
                    if (lastIndex >= 0) {
                        lastScrollUptime = now
                        transcriptListState.animateScrollToItem(lastIndex)
                    }
                }
            }
    }

    val activeAssistant = assistants.firstOrNull { it.id == composer.botId }
    val resolvedName = assistantName.ifBlank {
        activeAssistant?.name.orEmpty().ifBlank { stringResource(R.string.agent_screen_title) }
    }
    val resolvedAvatar = avatarUri?.takeIf { it.isNotBlank() }
        ?: activeAssistant?.avatarImageUrl?.takeIf { it.isNotBlank() }

    val inProgressTasks = projection?.inProgress.orEmpty()
    val needsActionTasks = projection?.needsAction.orEmpty()
    val recentTasks = projection?.recent.orEmpty()
    val activeStreamTasks = remember(inProgressTasks, needsActionTasks) {
        inProgressTasks + needsActionTasks
    }
    val allTasks = inProgressTasks + needsActionTasks + recentTasks
    val pendingApprovals = projection?.pendingApprovals.orEmpty()
    val candidates = projection?.candidates.orEmpty()
    val annotationsByMsg = projection?.annotationsByMessage.orEmpty()
    val cards = projection?.cards.orEmpty()

    // 仅已完成的历史任务按助手回复消息锚定在历史流中；进行中与待拍板任务统一置于对话流底部（输入栏正上方）。
    val missionAnchorByTaskId = remember(cards) {
        cards.filter { it.kind == BotCardKind.MISSION && it.taskId.isNotBlank() && it.anchorMessageId.isNotBlank() }
            .associate { it.taskId to it.anchorMessageId }
    }
    val tasksByAnchor = remember(recentTasks, transcript, missionAnchorByTaskId) {
        val messageIds = transcript.mapTo(mutableSetOf()) { it.messageId }
        recentTasks
            .mapNotNull { task ->
                val anchor = missionAnchorByTaskId[task.taskId]?.takeIf { it in messageIds }
                if (anchor != null) anchor to task else null
            }
            .groupBy({ it.first }, { it.second })
    }
    val unanchoredRecentTasks = remember(recentTasks, tasksByAnchor) {
        val anchoredIds = tasksByAnchor.values.flatten().mapTo(mutableSetOf()) { it.taskId }
        recentTasks.filterNot { it.taskId in anchoredIds }
    }
    val choiceCardsByAnchor = remember(cards, transcript) {
        val messageIds = transcript.mapTo(mutableSetOf()) { it.messageId }
        cards
            .filter { it.kind == BotCardKind.CHOICE && it.anchorMessageId in messageIds }
            .groupBy { it.anchorMessageId }
    }
    val cueCards = remember(cards) {
        cards.filter { it.kind == BotCardKind.CUE_BRIEFING }
    }
    val reconnectCards = remember(cards) {
        cards.filter { it.kind == BotCardKind.RECONNECT && it.status == BotCardStatus.ACTIVE }
    }
    val watcherConfirmCardsByAnchor = remember(cards, transcript) {
        val messageIds = transcript.mapTo(mutableSetOf()) { it.messageId }
        cards
            .filter {
                it.kind == AgentWatcherEngine.CARD_KIND_WATCHER_CONFIRM &&
                    it.status == BotCardStatus.ACTIVE &&
                    it.anchorMessageId in messageIds
            }
            .groupBy { it.anchorMessageId }
    }
    val unanchoredWatcherConfirmCards = remember(cards, watcherConfirmCardsByAnchor) {
        val anchoredIds = watcherConfirmCardsByAnchor.values.flatten().mapTo(mutableSetOf()) { it.cardId }
        cards.filter {
            it.kind == AgentWatcherEngine.CARD_KIND_WATCHER_CONFIRM &&
                it.status == BotCardStatus.ACTIVE &&
                it.cardId !in anchoredIds
        }
    }
    val unanchoredChoiceCards = remember(cards, choiceCardsByAnchor) {
        val anchoredIds = choiceCardsByAnchor.values.flatten().mapTo(mutableSetOf()) { it.cardId }
        cards.filter { it.kind == BotCardKind.CHOICE && it.cardId !in anchoredIds }
    }

    val activeBadgeCount = inProgressTasks.size + needsActionTasks.size + pendingApprovals.size
    val latestRunningNote = inProgressTasks.firstOrNull()?.note.orEmpty()
        .ifBlank { inProgressTasks.firstOrNull()?.goal.orEmpty() }
    val presenceState = when {
        pendingApprovals.isNotEmpty() -> AgentPresenceState.NEEDS_ATTENTION
        inProgressTasks.isNotEmpty() || needsActionTasks.isNotEmpty() -> AgentPresenceState.WORKING
        else -> AgentPresenceState.IDLE
    }

    val isWelcomeEmpty = transcript.isEmpty() && allTasks.isEmpty() && cueCards.isEmpty() && !streaming.active
    val density = LocalDensity.current
    var topOverlayHeightPx by remember { mutableIntStateOf(0) }
    var bottomOverlayHeightPx by remember { mutableIntStateOf(0) }
    val topOverlayPadding = with(density) { topOverlayHeightPx.toDp() }
    val bottomOverlayPadding = with(density) { bottomOverlayHeightPx.toDp() }
    val copiedToastText = stringResource(R.string.agent_screen_copy)
    val savedRoutineToastText = stringResource(R.string.agent_hub_mission_save_routine)

    // 接入外观设置中的三层聊天背景与液态玻璃效果（背景层与内容层作为兄弟节点，防止采样递归）
    val settingsRepo = remember {
        runCatching {
            org.koin.mp.KoinPlatformTools.defaultContext().getOrNull()
                ?.getOrNull<io.zer0.muse.data.SettingsRepository>()
        }.getOrNull()
    }
    val globalChatBackground by (settingsRepo?.chatBackgroundFlow ?: flowOf(null))
        .collectAsStateWithLifecycle(initialValue = null)
    val darkChatBackground by (settingsRepo?.chatBackgroundDarkFlow ?: flowOf(null))
        .collectAsStateWithLifecycle(initialValue = null)
    val assistantBackgrounds by (settingsRepo?.assistantChatBackgroundFlow ?: flowOf(emptyMap()))
        .collectAsStateWithLifecycle(initialValue = emptyMap())
    val sessionBackgrounds by (settingsRepo?.sessionChatBackgroundFlow ?: flowOf(emptyMap()))
        .collectAsStateWithLifecycle(initialValue = emptyMap())
    val chatGradient by (settingsRepo?.chatGradientFlow ?: flowOf(null))
        .collectAsStateWithLifecycle(initialValue = null)
    val boundSessionId by viewModel.boundSessionId.collectAsStateWithLifecycle()
    var showWorkspaceScope by remember(boundSessionId, composer.botId) { mutableStateOf(false) }
    val isDarkTheme = io.zer0.muse.ui.theme.LocalIsDarkTheme.current
    val effectiveGlobalBackground = if (isDarkTheme && !darkChatBackground.isNullOrBlank()) {
        darkChatBackground
    } else {
        globalChatBackground
    }
    val chatBackground: String? = io.zer0.muse.data.resolveChatBackground(
        sessionId = boundSessionId.takeIf { it.isNotBlank() },
        assistantId = composer.botId.ifBlank { "default" },
        sessionBackgrounds = sessionBackgrounds,
        assistantBackgrounds = assistantBackgrounds,
        globalBackground = effectiveGlobalBackground,
    )
    val glassConfig = io.zer0.muse.ui.theme.LocalLiquidGlass.current
    val glassActive = glassConfig.enabled &&
        io.zer0.muse.ui.theme.isRealGlassSupported() &&
        !io.zer0.muse.ui.theme.LocalInsideBackdropRecorder.current
    val pageLayerBackdrop = if (glassActive && glassConfig.style == io.zer0.muse.ui.theme.GlassStyle.FROST) {
        rememberLayerBackdrop()
    } else {
        null
    }
    val pageWaterState = if (glassActive && glassConfig.style == io.zer0.muse.ui.theme.GlassStyle.WATER) {
        rememberLiquidState()
    } else {
        null
    }
    val backgroundIsDark = when {
        !chatBackground.isNullOrBlank() -> true
        else -> chatGradient?.let { g ->
            val start = Color(g.startColorArgb.toInt())
            val end = Color(g.endColorArgb.toInt())
            (start.luminance() + end.luminance()) / 2f < 0.5f
        } ?: (MaterialTheme.colorScheme.background.luminance() < 0.5f)
    }

    // 全屏叠层画布：背景与对话流共同进入 backdrop 采样层，顶栏与底部输入岛作为兄弟层悬浮其上。
    Box(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .then(if (pageLayerBackdrop != null) Modifier.layerBackdrop(pageLayerBackdrop) else Modifier)
                .then(if (pageWaterState != null) Modifier.liquefiable(pageWaterState) else Modifier),
        ) {
            // 内容层内部隔离 backdrop 采样源，避免滚动流内的流内玻璃胶囊（如 AgentInlineIdentityBar）
            // 反向采样自身所属的 backdrop 导致 HWUI RenderThread 递归崩溃。
            androidx.compose.runtime.CompositionLocalProvider(
                io.zer0.muse.ui.theme.LocalLayerBackdrop provides null,
                io.zer0.muse.ui.theme.LocalWaterGlassState provides null,
                io.zer0.muse.ui.theme.LocalInsideBackdropRecorder provides
                    (
                        pageLayerBackdrop != null || pageWaterState != null ||
                            io.zer0.muse.ui.theme.LocalInsideBackdropRecorder.current
                        ),
            ) {
                if (!chatBackground.isNullOrBlank()) {
                    AsyncImage(
                        model = chatBackground,
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                    )
                } else {
                    chatGradient?.let { gradient ->
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .background(
                                    androidx.compose.ui.graphics.Brush.linearGradient(
                                        colors = listOf(
                                            Color(gradient.startColorArgb.toInt()),
                                            Color(gradient.endColorArgb.toInt()),
                                        ),
                                    ),
                                ),
                        )
                    }
                }

                if (isWelcomeEmpty) {
                    AgentWelcomeCanvas(
                        hasConfiguredModel = modelName.isNotBlank() && providers.any { it.enabled },
                        suggestions = suggestions,
                        onSendSuggestion = viewModel::sendQuickPrompt,
                        onDismissSuggestion = viewModel::dismissSuggestion,
                        onOpenProviderSettings = onOpenProviderSettings,
                        modifier = Modifier
                            .align(Alignment.Center)
                            .padding(
                                top = topOverlayInset + topOverlayPadding,
                                bottom = bottomOverlayPadding,
                            ),
                    )
                } else {
                    LazyColumn(
                        modifier = Modifier.fillMaxSize(),
                        state = transcriptListState,
                        contentPadding = PaddingValues(
                            start = if (chatPreferences.bubbleFullWidth) MuseSpacing.sm else MusePaddings.screen,
                            end = if (chatPreferences.bubbleFullWidth) MuseSpacing.sm else MusePaddings.screen,
                            top = topOverlayInset + topOverlayPadding + MusePaddings.contentGap,
                            bottom = bottomOverlayPadding + MusePaddings.contentGap,
                        ),
                        verticalArrangement = Arrangement.spacedBy(MusePaddings.auxGap),
                    ) {
                        if (hasOlderTranscript) {
                            item(key = "load-older") {
                                Box(
                                    modifier = Modifier.fillMaxWidth(),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    MuseCapsuleButton(
                                        text = stringResource(R.string.agent_screen_load_older),
                                        onClick = viewModel::loadOlderTranscript,
                                        loading = loadingOlderTranscript,
                                        variant = IosCapsuleButtonVariant.Text,
                                        fillWidth = false,
                                        size = MuseButtonSize.Compact,
                                    )
                                }
                            }
                        }

                        // 主动简报 / 建议行动卡
                        items(cueCards, key = { "cue:${it.cardId}" }) { cue ->
                            AgentCueBriefingCard(
                                card = cue,
                                onSelectAction = viewModel::selectChoiceOption,
                                onDismiss = viewModel::dismissCard,
                            )
                        }

                        // 可修复故障（断连 / 权限 / 运行环境 / 云端节点）重连卡
                        items(reconnectCards, key = { "reconnect:${it.cardId}" }) { card ->
                            val payload = remember(card.payloadJson) { ReconnectCardPayload.decode(card.payloadJson) }
                            AgentReconnectCard(
                                card = card,
                                onFix = { handleFixReconnect(payload?.action) },
                                onResume = { viewModel.retryReconnect(card.cardId, card.taskId) },
                                onDismiss = viewModel::dismissCard,
                            )
                        }

                        // 对话气泡 + 锚定动态任务卡 + 锚定后续建议卡
                        items(transcript, key = { it.messageId }) { message ->
                            Column(verticalArrangement = Arrangement.spacedBy(MusePaddings.contentGap)) {
                                val nativeLinkSource = if (message.role == AgentBotUiState.Role.BOT) {
                                    NativeChatLinkSource(message.messageId) { taskId, sessionId ->
                                        val sameSession = viewModel.boundSessionId.value == sessionId
                                        if (sameSession) (onOpenTask ?: viewModel::openTaskDetails)(taskId)
                                        sameSession
                                    }
                                } else {
                                    null
                                }
                                CompositionLocalProvider(LocalNativeChatLinkSource provides nativeLinkSource) {
                                    AgentMessageBubble(
                                        message = message,
                                        reactions = annotationsByMsg[message.messageId].orEmpty(),
                                        chatPreferences = chatPreferences,
                                        onCopy = {
                                            val cleanCopy = io.zer0.muse.transformer.InternalMarkupSanitizer.displayContent(message.text)
                                            clipboard?.setPrimaryClip(ClipData.newPlainText(null, cleanCopy))
                                            MuseToast.show(copiedToastText)
                                        },
                                        onRetry = { viewModel.retryMessage(message.messageId) },
                                        onDelete = { deleteTarget = message },
                                        onReact = { emoji -> viewModel.reactToMessage(message.messageId, emoji) },
                                        onRemoveReaction = viewModel::removeAnnotation,
                                        onQuote = {
                                            viewModel.setQuotedMessage(message)
                                        },
                                        onEdit = {
                                            viewModel.startEditingMessage(message)
                                        },
                                        onSavePreference = { viewModel.beginExplicitPreferenceFromMessage(message.messageId) },
                                        onSaveSkill = { viewModel.beginChatSkill(message.messageId) },
                                        onSaveAsRoutine = {
                                            val title = message.text.lineSequence().firstOrNull().orEmpty().take(24)
                                                .ifBlank { resolvedName }
                                            coroutineScope.launch {
                                                if (viewModel.createRoutine(title = title, goalPrompt = message.text)) {
                                                    MuseToast.show(savedRoutineToastText)
                                                } else {
                                                    MuseToast.show(context.getString(R.string.common_save_failed))
                                                }
                                            }
                                        },
                                        onOpenMediaViewer = { images, index ->
                                            viewerMedia = images to index
                                        },
                                    )
                                }

                                if (chatPreferences.agentShowPlanCards) {
                                    tasksByAnchor[message.messageId].orEmpty().forEach { taskRow ->
                                        AgentLiveMissionCard(
                                            row = taskRow,
                                            onOpenDetails = onOpenTask ?: viewModel::openTaskDetails,
                                            onOpenComputer = { openComputerForTask(taskRow.taskId) },
                                            onSteer = viewModel::steerTask,
                                            onOpenSteeringQueue = viewModel::openTaskSteeringQueue,
                                            onVoiceSteer = viewModel::openTaskVoiceDraft,
                                            onSaveAsRoutine = { taskId -> viewModel.saveTaskAsRoutine(taskId) },
                                            onContinue = viewModel::continueTask,
                                            onRetry = viewModel::retryTask,
                                            onCancel = viewModel::cancelTask,
                                            activeVirtualDisplay = activeVirtualDisplayByTask[taskRow.taskId],
                                            onOpenVirtualDisplay = { workbenchTab = AgentWorkbenchTab.FOLLOW_UP },
                                            remoteBrowser = remoteBrowser?.takeIf { it.taskId == taskRow.taskId },
                                            onOpenRemoteBrowser = { showRemoteBrowser = true },
                                        )
                                    }
                                }

                                choiceCardsByAnchor[message.messageId].orEmpty().forEach { choice ->
                                    AgentChoiceCard(
                                        card = choice,
                                        onSelectOption = viewModel::selectChoiceOption,
                                    )
                                }

                                watcherConfirmCardsByAnchor[message.messageId].orEmpty().forEach { card ->
                                    AgentWatcherConfirmCard(
                                        card = card,
                                        onSelectOption = viewModel::selectChoiceOption,
                                        onDismiss = viewModel::dismissCard,
                                    )
                                }
                            }
                        }

                        // 未绑定具体回复消息的近期已完成任务（按设置开关决定是否在对话流展示）
                        if (chatPreferences.agentShowPlanCards) {
                            items(unanchoredRecentTasks, key = { "recent-task:${it.taskId}" }) { taskRow ->
                                AgentLiveMissionCard(
                                    row = taskRow,
                                    onOpenDetails = onOpenTask ?: viewModel::openTaskDetails,
                                    onOpenComputer = { openComputerForTask(taskRow.taskId) },
                                    onSteer = viewModel::steerTask,
                                    onOpenSteeringQueue = viewModel::openTaskSteeringQueue,
                                    onVoiceSteer = viewModel::openTaskVoiceDraft,
                                    onSaveAsRoutine = { taskId -> viewModel.saveTaskAsRoutine(taskId) },
                                    onContinue = viewModel::continueTask,
                                    onRetry = viewModel::retryTask,
                                    onCancel = viewModel::cancelTask,
                                    activeVirtualDisplay = activeVirtualDisplayByTask[taskRow.taskId],
                                    onOpenVirtualDisplay = { workbenchTab = AgentWorkbenchTab.FOLLOW_UP },
                                    remoteBrowser = remoteBrowser?.takeIf { it.taskId == taskRow.taskId },
                                    onOpenRemoteBrowser = { showRemoteBrowser = true },
                                )
                            }

                            // 进行中与待处理任务：统一置于对话流底部（输入栏上方）
                            items(activeStreamTasks, key = { "active-task:${it.taskId}" }) { taskRow ->
                                AgentLiveMissionCard(
                                    row = taskRow,
                                    onOpenDetails = onOpenTask ?: viewModel::openTaskDetails,
                                    onOpenComputer = { openComputerForTask(taskRow.taskId) },
                                    onSteer = viewModel::steerTask,
                                    onOpenSteeringQueue = viewModel::openTaskSteeringQueue,
                                    onVoiceSteer = viewModel::openTaskVoiceDraft,
                                    onSaveAsRoutine = { taskId -> viewModel.saveTaskAsRoutine(taskId) },
                                    onContinue = viewModel::continueTask,
                                    onRetry = viewModel::retryTask,
                                    onCancel = viewModel::cancelTask,
                                    activeVirtualDisplay = activeVirtualDisplayByTask[taskRow.taskId],
                                    onOpenVirtualDisplay = { workbenchTab = AgentWorkbenchTab.FOLLOW_UP },
                                    remoteBrowser = remoteBrowser?.takeIf { it.taskId == taskRow.taskId },
                                    onOpenRemoteBrowser = { showRemoteBrowser = true },
                                )
                            }
                        }

                        // 流内原生审批拍板卡
                        foregroundMcpApproval?.let { request ->
                            item(key = "foreground-mcp-approval:${request.requestId}") {
                                AgentForegroundMcpApprovalCard(
                                    request = request,
                                    onApprove = { viewModel.decideForegroundMcpApproval(request.requestId, true) },
                                    onDeny = { viewModel.decideForegroundMcpApproval(request.requestId, false) },
                                )
                            }
                        }
                        items(pendingApprovals, key = { "approval:${it.approvalId}" }) { approval ->
                            AgentInlineApprovalCard(
                                row = approval,
                                onApprove = { row ->
                                    viewModel.approve(row.approvalId, row.argumentsHash, row.resourceVersion)
                                },
                                onDeny = { row -> viewModel.deny(row.approvalId) },
                                onOpenTask = onOpenTask ?: viewModel::openTaskDetails,
                            )
                        }

                        // 流内待审阅工作区变更交付卡
                        items(candidates, key = { "candidate:${it.stagedId}" }) { candidate ->
                            AgentArtifactDeliveryCard(
                                candidate = candidate,
                                onOpen = onOpenArtifact ?: viewModel::openCandidatePreview,
                                onDiscard = viewModel::discardCandidate,
                            )
                        }

                        // 未锚定的后续建议卡
                        items(unanchoredChoiceCards, key = { "choice:${it.cardId}" }) { choice ->
                            AgentChoiceCard(
                                card = choice,
                                onSelectOption = viewModel::selectChoiceOption,
                            )
                        }

                        // 未锚定的新跟进确认卡
                        items(unanchoredWatcherConfirmCards, key = { "watcher-confirm:${it.cardId}" }) { card ->
                            AgentWatcherConfirmCard(
                                card = card,
                                onSelectOption = viewModel::selectChoiceOption,
                                onDismiss = viewModel::dismissCard,
                            )
                        }

                        // 实时原生流式回复气泡
                        if (streaming.active) {
                            item(key = "streaming-bubble") {
                                AgentStreamingBubble(
                                    streaming = streaming,
                                    chatPreferences = chatPreferences,
                                )
                            }
                        }
                    }
                }
            }
        }

        androidx.compose.runtime.CompositionLocalProvider(
            io.zer0.muse.ui.theme.LocalLayerBackdrop provides
                (pageLayerBackdrop ?: io.zer0.muse.ui.theme.LocalLayerBackdrop.current),
            io.zer0.muse.ui.theme.LocalWaterGlassState provides
                (pageWaterState ?: io.zer0.muse.ui.theme.LocalWaterGlassState.current),
            io.zer0.muse.ui.theme.LocalGlassIsBackgroundDark provides backgroundIsDark,
        ) {
            Box(modifier = Modifier.fillMaxSize()) {
                // 上滑历史时浮现的回到底部悬浮圆按钮（与普通对话一致居中对齐，避让底部悬浮输入岛）
                androidx.compose.animation.AnimatedVisibility(
                    visible = !shouldFollowTranscript && transcript.isNotEmpty(),
                    enter = fadeIn() + scaleIn(),
                    exit = fadeOut() + scaleOut(),
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(
                            bottom = bottomOverlayPadding + MusePaddings.contentGap,
                        ),
                ) {
                    Surface(
                        onClick = {
                            shouldFollowTranscript = true
                            coroutineScope.launch {
                                val last = transcriptListState.layoutInfo.totalItemsCount - 1
                                if (last >= 0) transcriptListState.animateScrollToItem(last)
                            }
                        },
                        shape = CircleShape,
                        color = MaterialTheme.colorScheme.surface,
                        shadowElevation = MuseElevation.high,
                        border = BorderStroke(
                            width = MuseBorderWidth.hairline,
                            color = MaterialTheme.colorScheme.outlineVariant,
                        ),
                        modifier = Modifier.size(MuseIconSizes.topBarSolid),
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                imageVector = MuseIcons.arrowDown,
                                contentDescription = stringResource(R.string.agent_hub_scroll_bottom_cd),
                                tint = MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.size(MuseIconSizes.iconSmall),
                            )
                        }
                    }
                }

                // 顶部透明悬浮层：常驻紧凑居中圆形头像压边名牌（紧贴 3 Tab 下方），两侧完全镂空
                Column(
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .fillMaxWidth()
                        .onSizeChanged { topOverlayHeightPx = it.height }
                        .padding(top = (topOverlayInset - MusePaddings.contentGap).coerceAtLeast(0.dp)),
                ) {
                    if (showFloatingHeader) {
                        AgentFloatingHeader(
                            assistantName = resolvedName,
                            assistant = activeAssistant,
                            avatarUri = resolvedAvatar,
                            activeBadgeCount = activeBadgeCount,
                            hasPendingApproval = pendingApprovals.isNotEmpty(),
                            onOpenIdentitySwitch = { workbenchTab = AgentWorkbenchTab.SQUAD },
                            onOpenWorkbench = { workbenchTab = AgentWorkbenchTab.FOLLOW_UP },
                            showWorkbenchButton = topOverlayInset == 0.dp,
                            presenceState = presenceState,
                        )
                    }

                    if (isLoading) {
                        MuseIndeterminateProgressBar(modifier = Modifier.fillMaxWidth())
                    }
                    if (scopeError) {
                        ScopeErrorRow(onRetry = viewModel::retryScope)
                    }
                }

                // 底部透明悬浮层：待拍板/进行中状态胶囊置顶于输入栏正上方 + 药丸输入岛
                Column(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .onSizeChanged { bottomOverlayHeightPx = it.height },
                ) {
                    if (!isWelcomeEmpty && suggestions.isNotEmpty()) {
                        AgentSuggestionStrip(
                            suggestions = suggestions,
                            onSendSuggestion = viewModel::sendQuickPrompt,
                            onDismissSuggestion = viewModel::dismissSuggestion,
                        )
                    }
                    AgentLiveActivityStrip(
                        runningCount = inProgressTasks.size,
                        approvalCount = pendingApprovals.size,
                        latestRunningNote = latestRunningNote,
                        activeVirtualDisplay = activeVirtualDisplay,
                        onClick = { workbenchTab = AgentWorkbenchTab.FOLLOW_UP },
                    )

                    AgentFloatingComposer(
                        composer = composer,
                        busy = busy,
                        isStreaming = streaming.active,
                        errorText = busy.error?.let { agentErrorLabel(it) },
                        enterToSend = chatPreferences.enterToSend,
                        showExpandButton = chatPreferences.showExpandButton,
                        isWebSearchEnabled = webSearchConfig.enabled,
                        isDeepThinkingEnabled = deepThinkingEnabled,
                        deepThinkingLevel = deepThinkingLevel,
                        isRecording = asrState.isRecording || systemRecording,
                        asrStatus = asrState.status,
                        asrErrorMessage = asrState.errorMessage,
                        recordingAmplitudes = asrState.amplitudes,
                        showMic = showMic,
                        onTextChange = viewModel::onComposerTextChange,
                        onClearQuote = { viewModel.setQuotedMessage(null) },
                        onCancelEdit = viewModel::cancelEditingMessage,
                        onToggleWebSearch = viewModel::toggleWebSearch,
                        onToggleDeepThinking = viewModel::toggleDeepThinking,
                        onCycleDeepThinkingLevel = viewModel::cycleDeepThinkingLevel,
                        onOpenKnowledgePicker = { showKnowledgePicker = true },
                        replyPreference = replyPreference?.value,
                        onOpenReplyPreference = viewModel::openReplyPreferenceEditor,
                        onClearReplyPreference = viewModel::clearReplyPreference,
                        selectedSkillName = selectedChatSkill?.value?.name,
                        onClearSelectedSkill = viewModel::clearSelectedChatSkill,
                        onOpenWorkspaceScope = if (boundSessionId.isNotBlank()) ({ showWorkspaceScope = true }) else null,
                        onPreviewPendingImage = { index ->
                            val images = composer.pendingImages.map { "data:image/jpeg;base64,$it" }
                            if (images.isNotEmpty()) viewerMedia = images to index
                        },
                        onSend = viewModel::send,
                        onStopReply = viewModel::stopReply,
                        onPickImages = { pickVisualMedia(false, false) },
                        onPickGalleryImage = { uri -> viewModel.addPendingImage(uri, context) },
                        onRemoveImage = viewModel::removePendingImage,
                        onStartRecording = startRecording@{
                            if (systemSpeechInFlight) return@startRecording false
                            if (viewModel.shouldUseApiRecording()) {
                                val hasMic = androidx.core.content.ContextCompat.checkSelfPermission(
                                    context,
                                    android.Manifest.permission.RECORD_AUDIO,
                                ) == android.content.pm.PackageManager.PERMISSION_GRANTED
                                if (hasMic) {
                                    val ok = viewModel.startStreamingAsr()
                                    if (!ok) {
                                        val err = viewModel.asrState.value.errorMessage
                                            ?.takeIf { it.isNotBlank() }
                                            ?: voiceUnavailableText
                                        MuseToast.show(err)
                                    }
                                    ok
                                } else {
                                    micPermissionLauncher.launchSafely(
                                        android.Manifest.permission.RECORD_AUDIO,
                                        context,
                                    )
                                    MuseToast.show(context.getString(R.string.chat_err_mic_permission))
                                    false
                                }
                            } else if (SpeechInput.isAvailable(context)) {
                                systemSpeechTarget = viewModel.composerRecipient() ?: return@startRecording false
                                systemRecording = true
                                true
                            } else {
                                MuseToast.show(voiceUnavailableText)
                                false
                            }
                        },
                        onStopRecording = {
                            if (!systemRecording) {
                                viewModel.stopStreamingAsr()
                            } else {
                                systemRecording = false
                                val target = systemSpeechTarget
                                if (!systemSpeechInFlight && target != null && target == viewModel.composerRecipient()) {
                                    systemSpeechInFlight = voiceLauncher.launchSafely(
                                        SpeechInput.createIntent(voiceRecordingPrompt),
                                        context,
                                        voiceUnavailableText,
                                    )
                                    if (!systemSpeechInFlight) systemSpeechTarget = null
                                } else {
                                    systemSpeechTarget = null
                                }
                            }
                        },
                        onCancelRecording = {
                            if (!systemRecording) {
                                viewModel.cancelStreamingAsr()
                            } else {
                                systemRecording = false
                                systemSpeechTarget = null
                            }
                        },
                        onOpenWorkbench = { workbenchTab = AgentWorkbenchTab.FOLLOW_UP },
                        onStartTeach = {
                            viewModel.startTeachRecording()
                            workbenchTab = AgentWorkbenchTab.ROUTINES
                        },
                        onOpenModel = onOpenModel,
                        onOpenProviderSettings = onOpenProviderSettings,
                        onOpenRuntimeInstall = onOpenRuntimeInstall,
                    )
                }
            }
        }
        SpacesEdgeDock(
            cards = spaces,
            refreshingIds = refreshingSpaceIds,
            onRefresh = viewModel::refreshSpaceNow,
            onCardAction = viewModel::handleSpaceCardAction,
            onOpenSpacesTab = { workbenchTab = AgentWorkbenchTab.SPACES },
            modifier = Modifier.align(Alignment.CenterEnd),
        )
    }

    viewerMedia?.let { (images, initialIndex) ->
        io.zer0.muse.ui.common.media.FullScreenMediaViewer(
            images = images,
            initialIndex = initialIndex,
            onDismiss = { viewerMedia = null },
        )
    }

    if (showKnowledgePicker) {
        val visibleDocs = remember(knowledgeDocs) { knowledgeDocs.filterNot { it.isInternal } }
        MuseDialog(
            onDismissRequest = { showKnowledgePicker = false },
            title = stringResource(R.string.chat_knowledge_dialog_title),
            content = {
                Column(modifier = Modifier.fillMaxWidth()) {
                    if (visibleDocs.isEmpty()) {
                        Text(
                            text = stringResource(R.string.chat_knowledge_empty),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(vertical = MusePaddings.largeGap),
                        )
                    } else {
                        visibleDocs.forEach { doc ->
                            MuseListItem(
                                headlineContent = { Text(doc.title, style = MaterialTheme.typography.bodyLarge) },
                                supportingContent = {
                                    Text(
                                        stringResource(R.string.chat_knowledge_doc_meta, doc.fileType, doc.content.length),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.outline,
                                    )
                                },
                                onClick = {
                                    val mention = "@${doc.title} "
                                    val current = composer.text
                                    viewModel.onComposerTextChange(if (current.isBlank()) mention else "$current\n$mention")
                                    showKnowledgePicker = false
                                },
                            )
                        }
                    }
                }
            },
            onConfirm = null,
            dismissText = stringResource(R.string.common_close),
            onDismiss = { showKnowledgePicker = false },
        )
    }

    // 四域智能体工作台 BottomSheet
    workbenchTab?.let { initialTab ->
        AgentWorkbenchSheet(
            initialTab = initialTab,
            currentBotId = composer.botId.ifBlank { AgentBotViewModel.DEFAULT_BOT_ID },
            projection = projection,
            sandboxLogs = sandboxLogs,
            activeVirtualDisplays = displaysByRecentActivity.asReversed(),
            initialPreviewDisplayId = workbenchPreviewId,
            modelRoutes = modelRoutes,
            providers = providers,
            routines = routines,
            teachState = teachState,
            assistants = assistants,
            channels = channels,
            squadIdentities = squadIdentities,
            artifacts = artifacts,
            watchers = watchers,
            goals = goals,
            aboutYouProfile = aboutYouProfile,
            connectorHealth = connectorHealth,
            computeNodes = computeNodes,
            computeNodeSnapshots = computeNodeSnapshots,
            onDeleteMemoryFact = viewModel::deleteMemoryFact,
            onTogglePinMemoryFact = viewModel::togglePinMemoryFact,
            onCorrectFactInChat = viewModel::correctFactInChat,
            onFixConnector = { key ->
                when (key) {
                    "proot" -> onOpenRuntimeInstall?.invoke()
                    "mcp" -> onOpenMcpConnections?.invoke()
                    else -> viewModel.refreshConnectorHealth()
                }
            },
            onOpenComputeNodeSetup = {
                workbenchTab = null
                showComputeNodeSetup = true
            },
            onRefreshComputeNode = viewModel::refreshComputeNode,
            onInstallComputeBrowserPack = { nodeId ->
                workbenchTab = null
                showComputeNodeSetup = true
                viewModel.installBrowserPack(nodeId)
            },
            onRepairComputeNode = { nodeId ->
                workbenchTab = null
                val node = computeNodes.firstOrNull { it.nodeId == nodeId }
                if (node != null && ComputeNodeMode.fromWire(node.connectionMode) == ComputeNodeMode.SSH_TUNNEL) {
                    sshRepairTarget = node
                    showComputeNodeSetup = true
                } else {
                    viewModel.repairComputeNode(nodeId)
                }
            },
            onDeleteComputeNode = viewModel::deleteComputeNode,
            onOpenComputeTerminal = { nodeId ->
                workbenchTab = null
                viewModel.openComputeTerminal(nodeId)
            },
            onOpenComputeFiles = { nodeId ->
                workbenchTab = null
                viewModel.openComputeFiles(nodeId)
            },
            onOpenComputeBrowser = { nodeId ->
                workbenchTab = null
                showRemoteBrowser = true
                viewModel.openRemoteBrowser(nodeId)
            },
            onDismiss = {
                workbenchPreviewId = null
                workbenchTab = null
            },
            onOpenTask = onOpenTask ?: viewModel::openTaskDetails,
            onSteerTask = viewModel::steerTask,
            onOpenSteeringQueue = viewModel::openTaskSteeringQueue,
            onVoiceSteerTask = viewModel::openTaskVoiceDraft,
            onSaveTaskAsRoutine = { taskId -> viewModel.saveTaskAsRoutine(taskId) },
            onContinueTask = viewModel::continueTask,
            onRetryTask = viewModel::retryTask,
            onCancelTask = viewModel::cancelTask,
            onApprove = { row ->
                viewModel.approve(row.approvalId, row.argumentsHash, row.resourceVersion)
            },
            onDeny = { row -> viewModel.deny(row.approvalId) },
            onClearSandboxLogs = viewModel::clearSandboxLogs,
            onSetModelRoute = viewModel::setModelRoute,
            onClearModelRoute = viewModel::clearModelRoute,
            onCreateRoutine = viewModel::createRoutine,
            onRunRoutine = viewModel::runRoutineNow,
            onToggleRoutine = viewModel::toggleRoutine,
            onDeleteRoutine = viewModel::deleteRoutine,
            onStartTeach = viewModel::startTeachRecording,
            onUpdateTeachTitle = viewModel::updateTeachTitle,
            onAddTeachStep = { action -> viewModel.recordTeachStep(action) },
            onFinishTeach = viewModel::finishTeachRecording,
            onCancelTeach = viewModel::cancelTeachRecording,
            onSwitchAssistant = { assistantId ->
                onSwitchAssistant?.invoke(assistantId) ?: viewModel.bind(assistantId, "")
            },
            onToggleChannelForBot = viewModel::toggleChannelForBot,
            onRefreshChannels = viewModel::refreshChannels,
            onOpenGroupChats = onOpenGroupChats,
            onOpenCollaboration = onOpenCollaboration,
            onOpenAgentInbox = onOpenAgentInbox,
            onOpenCandidate = onOpenArtifact ?: viewModel::openCandidatePreview,
            onDiscardCandidate = viewModel::discardCandidate,
            onCheckWatcherNow = viewModel::checkWatcherNow,
            onPauseWatcher = viewModel::pauseWatcher,
            onResumeWatcher = viewModel::resumeWatcher,
            onEndWatcher = viewModel::endWatcher,
            onToggleGoalMilestone = viewModel::toggleGoalMilestone,
            onRefineGoalInChat = { goalId, title -> viewModel.refineEntityInChat("goal", goalId, title) },
            onFixReconnect = handleFixReconnect,
            onResumeReconnect = viewModel::retryReconnect,
            onDismissCard = viewModel::dismissCard,
            onOpenArtifactCenter = onOpenArtifactCenter,
        )
    }

    teachReview?.let { review ->
        TeachSkillReviewDialog(
            review = review,
            onDismiss = viewModel::dismissTeachReview,
            onSave = viewModel::saveTeachReview,
        )
    }

    preferenceDraft?.let { draft ->
        ExplicitPreferenceDialog(
            draft = draft,
            onDismiss = viewModel::dismissExplicitPreference,
            onSave = viewModel::saveExplicitPreference,
        )
    }
    replyPreferenceEditor?.let { editor ->
        ReplyPreferenceDialog(
            editor = editor,
            onDismiss = viewModel::dismissReplyPreferenceEditor,
            onAttach = viewModel::attachReplyPreference,
        )
    }
    chatSkillDraft?.let { draft ->
        ChatSkillEditorDialog(draft, onDismiss = viewModel::dismissChatSkill, onSave = viewModel::saveChatSkill)
    }
    if (showWorkspaceScope && boundSessionId.isNotBlank()) {
        io.zer0.muse.ui.workspace.SessionWorkspaceScopeDialog(boundSessionId, onDismiss = { showWorkspaceScope = false })
    }

    if (showComputeNodeSetup) {
        ComputeNodeSetupSheet(
            state = computeNodeSetup,
            nodes = computeNodes,
            onDismiss = {
                showComputeNodeSetup = false
                sshRepairTarget = null
                viewModel.clearComputeNodeSetupState()
            },
            onStartSsh = viewModel::startSshBootstrap,
            onStartPairing = viewModel::startPairing,
            onDeleteNode = viewModel::deleteComputeNode,
            repairTarget = sshRepairTarget,
            onRepairSsh = viewModel::repairComputeNode,
        )
    }

    if (computeTerminal.nodeId.isNotBlank()) {
        ComputeNodeTerminalSheet(
            state = computeTerminal,
            onDismiss = viewModel::closeComputeTerminal,
            onRun = viewModel::runRemoteCommand,
            onClear = viewModel::clearComputeTerminal,
        )
    }

    if (computeFiles.nodeId.isNotBlank()) {
        ComputeNodeFilesSheet(
            state = computeFiles,
            onDismiss = viewModel::closeComputeFiles,
            onOpenDirectory = viewModel::loadRemoteDirectory,
            onPreview = viewModel::previewRemoteFile,
            onClosePreview = viewModel::closeRemoteFilePreview,
        )
    }

    if (showRemoteBrowser) {
        remoteBrowser?.let { browser ->
            MuseBottomSheet(
                onDismissRequest = {
                    showRemoteBrowser = false
                    viewModel.closeRemoteBrowser()
                },
                maxHeightFraction = 0.92f,
                securePolicy = SecureFlagPolicy.SecureOn,
            ) {
                RemoteBrowserLivePanel(
                    state = browser,
                    onTap = viewModel::tapRemoteBrowser,
                    onType = viewModel::typeRemoteBrowserText,
                    onTakeoverChange = viewModel::setRemoteBrowserTakeover,
                    onOpenPrivate = viewModel::openPrivateRemoteBrowser,
                    onSaveProfile = viewModel::saveRemoteBrowserProfile,
                    onForgetProfile = viewModel::forgetRemoteBrowserProfile,
                    onClose = {
                        showRemoteBrowser = false
                        viewModel.closeRemoteBrowser()
                    },
                )
            }
        }
    }

    deleteTarget?.let { message ->
        ConfirmDeleteDialog(
            title = stringResource(R.string.chat_delete_message),
            itemName = stringResource(R.string.agent_screen_transcript),
            onConfirm = {
                deleteTarget = null
                viewModel.deleteMessage(message.messageId)
            },
            onDismiss = { deleteTarget = null },
        )
    }

    taskVoiceDraft?.let { draft ->
        TaskVoiceDraftDialog(draft, asrState, asrConfig.provider, viewModel)
    }
    taskSteeringSelection?.let { selection ->
        TaskSteeringQueueDialog(selection, viewModel)
    }

    taskDetails?.let { details ->
        val needsDecision = details.status == io.zer0.muse.data.agentbot.BotTaskStatus.NEEDS_USER
        val workflowId = details.deviceWorkflowId.takeIf { needsDecision }.orEmpty()
        val recovery = remember(workflowId) {
            if (workflowId.isBlank()) null else GlobalContext.getOrNull()?.getOrNull<DeviceWorkflowRecovery>()
        }
        val workflowState = key(workflowId) {
            val states = remember(recovery, workflowId) {
                recovery?.observeCheckpoint(workflowId) ?: flowOf(DeviceWorkflowCheckpointState.Unavailable)
            }
            states.collectAsStateWithLifecycle(initialValue = null).value
        }
        var selectedPause by remember(workflowId) { mutableStateOf<DeviceWorkflowPause?>(null) }
        var decisionDraft by remember(details.taskId, details.decisionRunId, details.taskRevision) { mutableStateOf("") }
        MuseDialog(
            onDismissRequest = viewModel::closeTaskDetails,
            title = stringResource(R.string.agent_screen_task_details),
            content = {
                // MuseDialog 外层已提供 verticalScroll，此处不重复嵌套。
                Column(
                    verticalArrangement = Arrangement.spacedBy(MusePaddings.contentGap),
                ) {
                    Text(details.goal, style = MaterialTheme.typography.bodyMedium)
                    Text(agentStatusLabel(details.status), style = MaterialTheme.typography.labelMedium)
                    if (details.acceptanceCriteria.isNotBlank()) {
                        Text(stringResource(R.string.agent_screen_acceptance), style = MaterialTheme.typography.titleSmall)
                        Text(details.acceptanceCriteria, style = MaterialTheme.typography.bodySmall)
                    }
                    if (details.summary.isNotBlank()) {
                        Text(stringResource(R.string.agent_screen_review_summary), style = MaterialTheme.typography.titleSmall)
                        MarkdownText(text = details.summary, style = MaterialTheme.typography.bodySmall)
                    }
                    details.findings.forEach { finding ->
                        Text(
                            text = "${stringResource(R.string.agent_screen_unverified)}: $finding",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    details.sideEffects.forEach { effect ->
                        Text(
                            text = "${stringResource(R.string.agent_screen_side_effects)}: $effect",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    details.candidateRefs.forEach { candidate ->
                        Text(candidate, style = MaterialTheme.typography.bodySmall)
                    }
                    if (workflowId.isNotBlank()) {
                        when (workflowState) {
                            is DeviceWorkflowCheckpointState.Pending -> MuseTextAction(text = stringResource(R.string.workflow_recovery_review_step), onClick = { selectedPause = workflowState.pause })
                            DeviceWorkflowCheckpointState.Ready -> Text(stringResource(R.string.workflow_recovery_task_ready))
                            DeviceWorkflowCheckpointState.Unavailable -> Text(stringResource(R.string.workflow_recovery_task_unavailable))
                            DeviceWorkflowCheckpointState.Busy, null -> Text(stringResource(R.string.workflow_recovery_task_checking))
                        }
                    } else if (needsDecision) {
                        io.zer0.muse.ui.common.form.MuseTextField(
                            value = decisionDraft,
                            onValueChange = { decisionDraft = it },
                            placeholder = {
                                Text(stringResource(R.string.agent_task_decision_input_hint))
                            },
                            maxLines = 4,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    AgentTaskHistory(details, viewModel::openTaskOutput)
                }
            },
            confirmText = when {
                workflowId.isNotBlank() -> stringResource(R.string.workflow_recovery_continue)
                needsDecision -> stringResource(R.string.agent_task_decision_continue)
                else -> stringResource(R.string.common_close)
            },
            confirmEnabled = workflowId.isBlank() || workflowState == DeviceWorkflowCheckpointState.Ready,
            onConfirm = {
                if (needsDecision) {
                    viewModel.resolveNeedsDecision(details.taskId, decisionDraft, details.decisionRunId, details.taskRevision)
                } else {
                    viewModel.closeTaskDetails()
                }
            },
            dismissText = if (needsDecision) stringResource(R.string.common_close) else null,
            onDismiss = if (needsDecision) viewModel::closeTaskDetails else null,
        )
        val pause = selectedPause
        if (pause != null && recovery != null) {
            WorkflowResolutionDialog(pause, recovery, inTaskDetails = true, onClose = { selectedPause = null })
        }
    }

    candidatePreview?.let { preview ->
        val context = LocalContext.current
        val (mode, lang) = remember(preview.targetRef, preview.workspaceOutput) {
            val inferred = io.zer0.muse.ui.artifact.inferRenderModeFromFileName(preview.targetRef)
            if (preview.workspaceOutput && inferred.first == io.zer0.muse.ui.artifact.ArtifactRenderMode.RichWeb) {
                io.zer0.muse.ui.artifact.ArtifactRenderMode.PlainText to null
            } else {
                inferred
            }
        }
        val stateLine = if (preview.workspaceOutput) stringResource(R.string.agent_history_file_current) else stringResource(
            R.string.agent_screen_candidate_review_state,
            preview.taskRevision,
            candidateStateLabel(preview.verificationState),
        )
        val banner = if (preview.truncated) {
            "$stateLine · ${stringResource(R.string.agent_screen_candidate_preview_truncated)}"
        } else {
            stateLine
        }
        if (preview.generatedFileTitle != null) {
            AgentGeneratedFilePreview(preview, stateLine, viewModel::closeCandidatePreview)
        } else if (mode == io.zer0.muse.ui.artifact.ArtifactRenderMode.RichWeb) {
            androidx.compose.ui.window.Dialog(
                onDismissRequest = viewModel::closeCandidatePreview,
                properties = androidx.compose.ui.window.DialogProperties(
                    usePlatformDefaultWidth = false,
                    decorFitsSystemWindows = false,
                ),
            ) {
                io.zer0.muse.ui.common.surface.MuseDialogWindowEffect(forceFullScreen = true)
                io.zer0.muse.ui.screen.HtmlPreviewScreen(
                    html = preview.content,
                    language = lang ?: "html",
                    title = preview.targetRef,
                    onBack = viewModel::closeCandidatePreview,
                )
            }
        } else {
            io.zer0.muse.ui.artifact.FullScreenDocumentReader(
                title = preview.targetRef,
                subtitle = stringResource(R.string.agent_screen_artifact_preview),
                content = preview.content,
                mode = mode,
                language = lang,
                bannerNote = banner,
                onDismiss = viewModel::closeCandidatePreview,
                onCopy = { copied ->
                    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    clipboard.setPrimaryClip(ClipData.newPlainText(preview.targetRef, copied))
                    MuseToast.show(context.getString(R.string.chat_copied_toast))
                },
                onShare = {
                    val shareIntent = Intent(Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        putExtra(Intent.EXTRA_SUBJECT, preview.targetRef)
                        putExtra(Intent.EXTRA_TEXT, preview.content)
                    }
                    io.zer0.muse.util.ShareIntentHelper.startChooserSafely(
                        context = context,
                        shareIntent = shareIntent,
                        chooserTitle = context.getString(R.string.artifact_share_chooser),
                    )
                },
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AgentWelcomeCanvas(
    hasConfiguredModel: Boolean,
    suggestions: List<AgentSuggestion>,
    onSendSuggestion: (String) -> Unit,
    onDismissSuggestion: (String) -> Unit,
    onOpenProviderSettings: (() -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val promptMorning = stringResource(R.string.agent_welcome_prompt_morning_brief)
    val promptRemind = stringResource(R.string.agent_welcome_prompt_remind)
    val promptNotif = stringResource(R.string.agent_welcome_prompt_notifications)
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = MusePaddings.largeGap),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(MusePaddings.contentGap),
    ) {
        if (!hasConfiguredModel && onOpenProviderSettings != null) {
            MuseCapsuleButton(
                text = stringResource(R.string.agent_screen_provider_settings),
                onClick = onOpenProviderSettings,
                leadingIcon = MuseIcons.sliders,
                fillWidth = false,
                size = MuseButtonSize.Compact,
            )
        }
        if (suggestions.isNotEmpty()) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(
                    MusePaddings.contentGap,
                    Alignment.CenterHorizontally,
                ),
                verticalArrangement = Arrangement.spacedBy(MusePaddings.contentGap),
            ) {
                suggestions.forEach { suggestion ->
                    val title = suggestionTitle(suggestion)
                    val prompt = suggestionPrompt(suggestion)
                    AgentSuggestionPill(
                        title = title,
                        onClick = { onSendSuggestion(prompt) },
                        onDismiss = { onDismissSuggestion(suggestion.id) },
                    )
                }
            }
        } else {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(
                    MusePaddings.contentGap,
                    Alignment.CenterHorizontally,
                ),
                verticalArrangement = Arrangement.spacedBy(MusePaddings.contentGap),
            ) {
                listOf(promptRemind, promptMorning, promptNotif).forEach { prompt ->
                    MuseCapsuleButton(
                        text = prompt,
                        onClick = { onSendSuggestion(prompt) },
                        variant = IosCapsuleButtonVariant.Secondary,
                        fillWidth = false,
                        size = MuseButtonSize.Compact,
                    )
                }
            }
        }
    }
}

@Composable
private fun AgentSuggestionStrip(
    suggestions: List<AgentSuggestion>,
    onSendSuggestion: (String) -> Unit,
    onDismissSuggestion: (String) -> Unit,
) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = MusePaddings.inputIslandHorizontal, vertical = MusePaddings.tightGap),
        verticalArrangement = Arrangement.spacedBy(MusePaddings.contentGap),
    ) {
        Surface(
            shape = MuseShapes.pill,
            color = MaterialTheme.colorScheme.surfaceVariant,
            modifier = Modifier
                .clip(MuseShapes.pill)
                .clickable { expanded = !expanded },
        ) {
            Row(
                modifier = Modifier.padding(
                    horizontal = MusePaddings.contentGap,
                    vertical = MusePaddings.contentGap,
                ),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(MusePaddings.contentGap),
            ) {
                Icon(
                    imageVector = MuseIcons.sparkle,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(MuseIconSizes.iconTiny),
                )
                Text(
                    text = stringResource(R.string.agent_suggestion_strip_title),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    text = suggestions.size.toString(),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                )
                Icon(
                    imageVector = MuseIcons.chevronRight,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(MuseIconSizes.iconTiny),
                )
            }
        }
        AnimatedVisibility(visible = expanded, enter = fadeIn(), exit = fadeOut()) {
            LazyRow(
                horizontalArrangement = Arrangement.spacedBy(MusePaddings.sectionGap),
                contentPadding = PaddingValues(horizontal = MusePaddings.tightGap),
            ) {
                items(suggestions, key = { it.id }) { suggestion ->
                    val prompt = suggestionPrompt(suggestion)
                    AgentSuggestionPill(
                        title = suggestionTitle(suggestion),
                        onClick = { onSendSuggestion(prompt) },
                        onDismiss = { onDismissSuggestion(suggestion.id) },
                    )
                }
            }
        }
    }
}

@Composable
private fun AgentSuggestionPill(title: String, onClick: () -> Unit, onDismiss: () -> Unit) {
    val dismissCd = stringResource(R.string.agent_suggestion_dismiss_cd)
    Surface(
        shape = MuseShapes.pill,
        color = MaterialTheme.colorScheme.surfaceVariant,
        modifier = Modifier.clip(MuseShapes.pill).clickable(onClick = onClick),
    ) {
        Row(
            modifier = Modifier.padding(
                start = MusePaddings.contentGap,
                end = MusePaddings.contentGap,
                top = MusePaddings.contentGap,
                bottom = MusePaddings.contentGap,
            ),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(MusePaddings.contentGap),
        ) {
            Icon(
                imageVector = MuseIcons.sparkle,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(MuseIconSizes.iconTiny),
            )
            Text(
                text = title,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.widthIn(max = MusePaddings.maxInlineWidth),
            )
            Box(
                modifier = Modifier
                    .size(MuseIconSizes.touchTarget)
                    .clickable(onClick = onDismiss)
                    .semantics { contentDescription = dismissCd },
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = MuseIcons.x,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(MuseIconSizes.iconTiny),
                )
            }
        }
    }
}

@Composable
private fun suggestionTitle(suggestion: AgentSuggestion): String =
    suggestion.titleText ?: suggestion.titleCount?.let { stringResource(suggestion.titleRes, it) }
        ?: stringResource(suggestion.titleRes)

@Composable
private fun suggestionPrompt(suggestion: AgentSuggestion): String =
    suggestion.promptText ?: suggestion.promptCount?.let { stringResource(suggestion.promptRes, it) }
        ?: stringResource(suggestion.promptRes)

@Composable
private fun ScopeErrorRow(onRetry: () -> Unit) {
    Surface(
        color = MaterialTheme.colorScheme.errorContainer,
        contentColor = MaterialTheme.colorScheme.onErrorContainer,
        shape = MaterialTheme.shapes.medium,
        modifier = Modifier.padding(horizontal = MusePaddings.screen),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(MusePaddings.cardInner),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(MusePaddings.contentGap),
        ) {
            Text(
                text = stringResource(R.string.agent_screen_load_failed),
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.bodySmall,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            MuseCapsuleButton(
                text = stringResource(R.string.agent_screen_retry_load),
                onClick = onRetry,
                variant = IosCapsuleButtonVariant.Text,
                fillWidth = false,
                size = MuseButtonSize.Compact,
            )
        }
    }
}

@Composable
private fun agentErrorLabel(error: AgentBotError): String = when (error) {
    AgentBotError.NO_SESSION -> stringResource(R.string.agent_bot_error_no_session)
    AgentBotError.BINDING_UNREADABLE -> stringResource(R.string.agent_bot_error_binding_unreadable)
    AgentBotError.SAVE_FAILED -> stringResource(R.string.agent_bot_error_save_failed)
    AgentBotError.RATE_LIMITED -> stringResource(R.string.err_chat_rate_limited)
    AgentBotError.PROVIDER_FAILED -> stringResource(R.string.agent_bot_error_provider_failed)
    AgentBotError.ALREADY_DECIDED -> stringResource(R.string.agent_bot_error_already_decided)
    AgentBotError.APPROVAL_EXPIRED -> stringResource(R.string.agent_bot_error_approval_expired)
    AgentBotError.APPROVAL_STALE -> stringResource(R.string.agent_bot_error_approval_stale)
    AgentBotError.MISSING_BOT_SAY -> stringResource(R.string.agent_bot_error_missing_say)
    AgentBotError.PROVIDER_TOOL_BLIND -> stringResource(R.string.agent_bot_error_tool_blind)
    AgentBotError.ATTACHMENT_FAILED -> stringResource(R.string.agent_screen_attachment_failed)
    AgentBotError.ATTACHMENT_LIMIT ->
        stringResource(R.string.agent_screen_attachment_limit, AgentBotUiState.MAX_PENDING_IMAGES)
    AgentBotError.HISTORY_LOAD_FAILED -> stringResource(R.string.agent_screen_history_load_failed)
    AgentBotError.TASK_HISTORY_READ_FAILED -> stringResource(R.string.agent_history_read_failed)
    AgentBotError.TASK_OUTPUT_UNAVAILABLE -> stringResource(R.string.agent_history_output_unavailable)
    AgentBotError.CANDIDATE_UNAVAILABLE -> stringResource(R.string.agent_history_candidate_unavailable)
    AgentBotError.SELECTED_SKILL_UNAVAILABLE -> stringResource(R.string.agent_chat_skill_unavailable)
}

@Composable
private fun candidateStateLabel(state: String): String = when (state) {
    io.zer0.muse.data.agentbot.VerificationState.PROPOSED -> stringResource(R.string.agent_screen_candidate_proposed)
    io.zer0.muse.data.agentbot.VerificationState.VERIFIED -> stringResource(R.string.agent_screen_candidate_verified)
    io.zer0.muse.data.agentbot.VerificationState.CONFLICTED -> stringResource(R.string.agent_screen_candidate_conflicted)
    io.zer0.muse.data.agentbot.VerificationState.APPLIED_PENDING_COMMIT ->
        stringResource(R.string.agent_screen_candidate_applied_pending)
    else -> stringResource(R.string.agent_screen_candidate_verified)
}

private fun openAccessibilitySettings(context: Context) {
    runCatching {
        context.startActivity(
            Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
    }.onFailure { error ->
        Logger.w("AgentBotScreen", "无法打开无障碍设置: ${error.message}", error)
    }
}
