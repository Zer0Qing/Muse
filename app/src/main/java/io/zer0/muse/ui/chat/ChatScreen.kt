package io.zer0.muse.ui.chat

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.view.KeyEvent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.Crossfade
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil.compose.AsyncImage
import com.kyant.backdrop.backdrops.layerBackdrop
import io.github.fletchmckee.liquid.liquefiable
import io.zer0.ai.core.MessageRole
import io.zer0.ai.core.UIMessage
import io.zer0.common.Logger
import io.zer0.common.resultOf
import io.zer0.muse.R
import io.zer0.muse.data.SettingsRepository
import io.zer0.muse.data.artifact.ArtifactEntity
import io.zer0.muse.data.assistant.AssistantRepository
import io.zer0.muse.data.knowledge.KnowledgeDocDao
import io.zer0.muse.data.session.MessageMarkers
import io.zer0.muse.mcp.McpRegistry
import io.zer0.muse.mcp.McpServerConfig
import io.zer0.muse.perf.ChatMessageWindow
import io.zer0.muse.perf.MessagePaginator
import io.zer0.muse.runtime.RuntimeId
import io.zer0.muse.runtime.RuntimeInstallCardStore
import io.zer0.muse.runtime.RuntimeInstallService
import io.zer0.muse.runtime.RuntimeInstallStatus
import io.zer0.muse.runtime.RuntimeInstaller
import io.zer0.muse.runtime.RuntimeMissing
import io.zer0.muse.runtime.RuntimeState
import io.zer0.muse.transformer.InternalMarkupSanitizer
import io.zer0.muse.ui.chat.render.ChatRenderContinuationRow
import io.zer0.muse.ui.chat.render.ChatRenderLogGate
import io.zer0.muse.ui.chat.render.ChatRenderRowIndex
import io.zer0.muse.ui.common.ManualCompressionPhase
import io.zer0.muse.ui.common.MuseFloatingActionItem
import io.zer0.muse.ui.common.MuseFloatingActionMenu
import io.zer0.muse.ui.common.RegionErrorBoundary
import io.zer0.muse.ui.common.animation.SendFlight
import io.zer0.muse.ui.common.animation.SendFlightWindow
import io.zer0.muse.ui.common.animation.computeSendFlight
import io.zer0.muse.ui.common.animation.museSharedElement
import io.zer0.muse.ui.common.feedback.MuseDialog
import io.zer0.muse.ui.common.feedback.MuseToast
import io.zer0.muse.ui.common.form.IosCapsuleButtonVariant
import io.zer0.muse.ui.common.form.MuseActionSheetRow
import io.zer0.muse.ui.common.form.MuseCapsuleButton
import io.zer0.muse.ui.common.form.MuseChip
import io.zer0.muse.ui.common.form.MuseTextField
import io.zer0.muse.ui.common.icons.MuseIcons
import io.zer0.muse.ui.common.media.DesktopShortcuts
import io.zer0.muse.ui.common.media.WindowWidthClass
import io.zer0.muse.ui.common.media.rememberDesktopShortcutsEnabled
import io.zer0.muse.ui.common.media.rememberWindowWidthClass
import io.zer0.muse.ui.common.navigation.ChatTopBarScrim
import io.zer0.muse.ui.common.navigation.MuseTopBarIconButton
import io.zer0.muse.ui.common.state.MuseLoadingState
import io.zer0.muse.ui.common.state.MuseSpinner
import io.zer0.muse.ui.common.surface.MusePageScaffold
import io.zer0.muse.ui.common.surface.museBottomBarInsets
import io.zer0.muse.ui.common.surface.museSafeTopInsetPadding
import io.zer0.muse.ui.markdown.CardAction
import io.zer0.muse.ui.screen.HtmlPreviewScreen
import io.zer0.muse.ui.settings.McpContentBrowser
import io.zer0.muse.ui.settings.McpContentBrowserKind
import io.zer0.muse.ui.settings.MoodSkinOverlay
import io.zer0.muse.ui.speech.SpeechInput
import io.zer0.muse.ui.speech.TtsControllerWidget
import io.zer0.muse.ui.speech.VoiceConversationMode
import io.zer0.muse.ui.speech.VoiceConversationOrigin
import io.zer0.muse.ui.speech.VoiceMessageStore
import io.zer0.muse.ui.speech.VoicePlaybackController
import io.zer0.muse.ui.theme.MuseAnimation
import io.zer0.muse.ui.theme.MuseIconSizes
import io.zer0.muse.ui.theme.MuseMotion
import io.zer0.muse.ui.theme.MusePaddings
import io.zer0.muse.ui.theme.MuseShapes
import io.zer0.muse.ui.theme.MuseSpacing
import io.zer0.muse.util.ShareIntentHelper
import io.zer0.muse.util.launchSafely
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.sample
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.koin.compose.koinInject

/** P6-B3: 翻译支持的目标语言列表(常用语言,中文名便于 LLM 理解)。 */
internal val TranslationLanguages =
    listOf(
        "Chinese", "English", "Japanese", "Korean", "French", "German", "Spanish", "Russian", "Arabic", "Portuguese",
    )

/** Phase 8.10: 音量键滚动单次位移(px),M21。 */
private const val VOLUME_SCROLL_DISTANCE_PX = 200f

/** v2.x: 贴底滚动步长 — 自动跟随/回到底部时按步进循环滚到列表末端(末端自动截断,永不反向)。 */
private const val SNAP_SCROLL_STEP_PX = 8_000f
private val REGEX_HTML_NEWLINE_ENTITY = Regex("(?i)&(?:#10|#xA);")
private val REGEX_HTML_BR = Regex("(?i)<br\\s*/?>")
private val REGEX_WHITESPACE = Regex("\\s+")

private suspend fun androidx.compose.foundation.lazy.LazyListState.snapToAbsoluteBottom() {
    val lastIndex = (layoutInfo.totalItemsCount - 1).coerceAtLeast(0)
    if (lastIndex > 0) {
        scrollToItem(index = lastIndex, scrollOffset = Int.MAX_VALUE / 2)
    }
    var guard = 0
    while (canScrollForward && guard < 8) {
        scrollBy(SNAP_SCROLL_STEP_PX)
        guard++
    }
}

@Composable
private fun ChatInputScope(viewModel: ChatViewModel, content: @Composable (currentInput: String) -> Unit) {
    val currentInput by remember(viewModel) {
        viewModel.state.map { it.input }.distinctUntilChanged()
    }.collectAsStateWithLifecycle(initialValue = viewModel.state.value.input)
    content(currentInput)
}

/** v1.79 (M-S12): 消息分组时间间隔(5 分钟),超过此间隔显示头像和时间戳。 */
private const val MESSAGE_GROUP_INTERVAL_MS = 5 * 60 * 1000L

/**
 * 相册批量选择上限。
 *
 * 直接引用待发送图片上限（[io.zer0.muse.ui.chat.ImageGenCoordinator.MAX_PENDING_IMAGES]），
 * 两边保持同一个真源：用户在系统选择器里能选到的数量，就是实际能发出去的数量，
 * 不会出现“选了 10 张只进了 4 张”的困惑。
 */

/**
 * 只让真正有内容或有业务载荷的消息进入聊天列表。
 *
 * 流式等待阶段由独立的 ThinkingBubble 表示，空 assistant 占位不能继续作为
 * 普通气泡渲染；否则全局 isStreaming=true 时，历史空壳也会被画成细长白框。
 */
/** v2.5.0: 非正文载荷是否足以渲染（工具/思考/图片/产物/引用等）。 */
private fun UIMessage.hasRenderablePayload(showToolCallDetails: Boolean): Boolean {
    // toolCalls 是发给模型的内部协议，不代表用户可见内容；真正的工具 UI
    // 由 toolCallInfo / taskCard 承载。
    // v2.5.0 fix: toolCallInfo 受「显示工具调用过程」开关门控 —— 此前过滤层
    // 无条件把含 toolCallInfo 的消息算作可渲染，而 MessageBubble 内部却在
    // 开关关闭时提前 return，产生零尺寸 item；连续工具轮每条叠一份
    // messageGap，在思考块之间叠出大段幽灵空白（用户实测截图）。
    // 开关关闭时“仅工具载荷”的消息直接不进渲染列表。
    // v2.6.7 fix（卡片审计）: show_card 的产物是「卡片本身」，不是「工具调用过程」，
    // 因此必须在开关关闭时仍然可见。旧实现的豁免只写在气泡层
    // （MessageBubble.isShowCardMessage），而列表层先把它滤掉了 —— 豁免写在了
    // 到不了的地方，开关一关卡片彻底消失。
    val isShowCardMessage = toolCallInfo?.toolName == SHOW_CARD_TOOL_NAME
    val toolPayloadVisible = (showToolCallDetails && toolCallInfo != null) || isShowCardMessage
    return toolPayloadVisible ||
        reasoning?.isNotBlank() == true ||
        imageUrls.isNotEmpty() ||
        imageBase64List.isNotEmpty() ||
        !videoFileUri.isNullOrBlank() ||
        artifactIds.isNotEmpty() ||
        citationUrls.isNotEmpty() ||
        ragCitations.isNotEmpty() ||
        attachments.isNotEmpty() ||
        !mood.isNullOrBlank() ||
        !reflection.isNullOrBlank()
}

@Suppress("ReturnCount")
internal fun isRenderableChatMessage(message: UIMessage, showToolCallDetails: Boolean = true): Boolean {
    if (message.role == MessageRole.SYSTEM) return false
    // v2.6.0（用户反馈）: TOOL 结果消息（knowledge_search 检索出的文档全文等）
    // 跟随「显示工具调用过程」开关 —— 关闭时不再以正文气泡出现在前端。
    // 工具结果本来是回填给模型的协议载荷，此前 content 非空恒渲染，
    // 用户关掉工具显示后仍看到大段检索文本，观感割裂。
    if (message.role == MessageRole.TOOL) return showToolCallDetails
    // 中断/截断记号在清洗层被摘掉后正文可能变成空串（只剩「这条被中断过」这一件事），
    // 但界面会按当前语言把那句话画出来——所以"剥完为空"不等于"没有内容"（走查 §十六）。
    val hasVisibleContent = message.content.isNotBlank() &&
        (
            message.role == MessageRole.USER ||
                InternalMarkupSanitizer.displayContent(message.content).isNotBlank() ||
                MessageMarkers.isInterrupted(message.content) ||
                MessageMarkers.isTruncated(message.content, legacyMarker = "")
            )
    return hasVisibleContent || message.hasRenderablePayload(showToolCallDetails)
}

/** 图片作品条提示词最多展示多少字，超出截断。 */
private const val IMAGE_GEN_PROMPT_CHARS = 60

/** 生成图片的工具名。图片作品条靠它向前找最近一次调用的参数。 */
private const val IMAGE_GEN_TOOL = "generate_image"

/**
 * 每条消息「向前最近一次 generate_image 的提示词」，供图片作品条展示。
 *
 * 旧实现在每个可见 item 里各自向前扫一遍（`take(index + 1).asReversed()`）：
 * 列表合计 O(n²)，而且同一份工具参数在每次刷新里会被重新解析 JSON。
 * 这里正向扫一遍：扫到哪条，就把「截至这条为止最近一次提示词」记给它，
 * 每条消息只解析一次自己带的参数。语义与逐条向前扫完全一致 ——
 * 最近一次调用的提示词为空时结果就是 null，不会继续往前追溯。
 *
 * @param parsePrompt 参数 JSON → 提示词；默认真实解析，调用方可注入计数实现以验证解析次数
 * @return 消息 id（字符串形式，与列表 key 同一空间）→ 提示词（已截断）
 */
internal fun imageGenPromptsByMessage(
    messages: List<UIMessage>,
    parsePrompt: (String) -> String? = ::promptOfImageGenCall,
): Map<String, String?> {
    val prompts = HashMap<String, String?>(messages.size)
    var latest: String? = null
    var sawCall = false
    for (message in messages) {
        val args =
            message.toolCalls?.firstOrNull { it.name == IMAGE_GEN_TOOL }?.arguments
                ?: message.toolCallInfo?.takeIf { it.toolName == IMAGE_GEN_TOOL }?.arguments
        if (args != null) {
            sawCall = true
            latest = parsePrompt(args)?.takeIf { it.isNotBlank() }?.let { prompt ->
                if (prompt.length > IMAGE_GEN_PROMPT_CHARS) prompt.take(IMAGE_GEN_PROMPT_CHARS) + "…" else prompt
            }
        }
        prompts[message.id.toString()] = if (sawCall) latest else null
    }
    return prompts
}

/** 从 generate_image 的参数 JSON 里取 prompt；解析失败当作「没有提示词」。 */
private fun promptOfImageGenCall(args: String): String? = runCatching { org.json.JSONObject(args).optString("prompt") }.getOrNull()

private data class ChatRuntimeInstallSnapshot(
    val messageId: String?,
    val state: RuntimeState,
    val progress: RuntimeInstaller.Progress?,
    val error: String?,
    val revision: String,
    val missing: Boolean,
)

private class ChatRuntimeInstallFlags(
    private val seen: () -> Boolean,
    private val markSeenAction: () -> Unit,
    private val autoContinued: () -> Boolean,
    private val markAutoContinuedAction: () -> Unit,
) {
    fun markSeen() {
        markSeenAction()
    }

    fun wasSeen(): Boolean = seen()

    fun markAutoContinued() {
        markAutoContinuedAction()
    }

    fun wasAutoContinued(): Boolean = autoContinued()
}

@Composable
private fun ChatRuntimeInstallEffects(
    context: Context,
    viewModel: ChatViewModel,
    snapshot: ChatRuntimeInstallSnapshot,
    flags: ChatRuntimeInstallFlags,
) {
    LaunchedEffect(snapshot.progress) {
        if (snapshot.progress != null) flags.markSeen()
    }
    LaunchedEffect(snapshot.messageId, snapshot.progress, snapshot.state, snapshot.error) {
        val messageId = snapshot.messageId ?: return@LaunchedEffect
        if (snapshot.state is RuntimeState.Ready) {
            RuntimeInstallCardStore.clear(context, messageId)
        } else {
            RuntimeInstallCardStore.record(
                context = context,
                messageId = messageId,
                runtimeId = RuntimeId.UBUNTU_NODE,
                version = snapshot.revision,
                progress = snapshot.progress,
                error = snapshot.error,
                ready = false,
            )
        }
    }
    LaunchedEffect(snapshot.state, snapshot.missing) {
        if (flags.wasSeen() &&
            snapshot.state is RuntimeState.Ready &&
            !flags.wasAutoContinued() &&
            snapshot.missing
        ) {
            flags.markAutoContinued()
            viewModel.sendFromCard(context.getString(R.string.runtime_ready_continue_prompt))
        }
    }
}

/**
 * Phase 8.10: 拦截音量键上/下键事件,转为滚动操作。
 * - VOLUME_UP → direction = -1(向上滚)
 * - VOLUME_DOWN → direction = +1(向下滚)
 * 返回 true 表示事件已消费,系统不再调音量调节。
 *
 * 通过 [androidx.compose.ui.input.key.KeyEvent.nativeKeyEvent] 拿到底层
 * [android.view.KeyEvent],访问 keyCode/action(Compose 包装层 type/key 属性
 * 在不同版本可用性不一致,nativeKeyEvent 稳定可靠)。
 */
private fun Modifier.onVolumeKeyEvent(onScroll: (Float) -> Unit): Modifier = this.onKeyEvent { event ->
    val native = event.nativeKeyEvent
    if (native.action != KeyEvent.ACTION_DOWN) return@onKeyEvent false
    val direction =
        when (native.keyCode) {
            KeyEvent.KEYCODE_VOLUME_UP -> -1f
            KeyEvent.KEYCODE_VOLUME_DOWN -> 1f
            else -> return@onKeyEvent false
        }
    onScroll(direction)
    true
}

/**
 * 聊天页 — 顶部 Tab 导航化,移除 Drawer 架构。
 *
 * ChatScreen 作为 HomeScreen 的 Tab 1 内容嵌入,不再需要 Drawer。
 * 保留所有核心聊天功能:
 *  - 模型切换、设置入口
 *  - 音量键滚动、MessageBubble、InputBar
 *  - 错误显示、滚动到底按钮、自动滚动
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun ChatScreen(
    onOpenAssistants: () -> Unit = {},
    /**
     * 打开供应商设置页。
     *
     * 不给默认值:空 lambda 会让"漏传"静默通过编译,然后在用户点「去设置」时
     * 毫无反应 —— 这正是首页与 Agent Tab 上曾经的样子。必填参数把这类漏接
     * 提前到编译期。
     */
    onOpenProviderSettings: () -> Unit,
    onOpenMcpSettings: ((String?) -> Unit)? = null,
    /** v0.27: 从任务列表 push 进入时传入返回回调;为 null 时(Tab 模式)不显示返回按钮。 */
    onBack: (() -> Unit)? = null,
    /**
     * v1.24: Agent Tab 模式 — 隐藏自带 TopAppBar,由 HomeScreen 统一提供三点菜单。
     *
     * v2.6.7（P0-3）: 仅为向后兼容保留。新代码请改用 [surface]，
     * 本参数会在内部转换为 [ChatSurface.AGENT] / [ChatSurface.FULL]。
     */
    isAgentMode: Boolean = false,
    /**
     * v2.6.7（P0-3）: 聊天页形态。
     *
     * 把"页面外壳"抽成单一枚举，取代继续叠加 Boolean 开关的做法：
     * 小手机内嵌形态（[ChatSurface.MINI_PHONE]）需要微信风格顶栏与
     * "返回到小手机"的导航，而不是回到主 App 会话列表。
     *
     * 不改生成链路、工具装配、权限判定——那些由会话自身属性决定。
     */
    surface: ChatSurface? = null,
    viewModel: ChatViewModel = koinInject(),
    /**
     * HTML/SVG 代码块全屏预览回调。
     * 由 [MessageBubble] 内 HTML/SVG 代码块右上角"预览"按钮触发,
     * 参数为完整 HTML 源码(SVG 已包装为完整 HTML)。
     * MainActivity 的 NavGraph 中注入导航逻辑,跳转到 [HtmlPreviewScreen]。
     */
    onHtmlPreview: (String) -> Unit = {},
    /** 加号菜单 → 技能入口。 */
    onOpenSkills: () -> Unit = {},
    /** 打开工作区到指定相对目录（对话顶栏「更多 → 工作区」用）。 */
    onOpenWorkspace: (String?) -> Unit = {},
    /** B0-07: 打开提示词模板管理页。 */
    onOpenPromptTemplateManager: () -> Unit = {},
    /** M4: 打开统一生图与生视频创作台。 */
    onOpenMediaStudio: (() -> Unit)? = null,
    /** C4: 双栏嵌入模式(宽屏任务 tab 右栏)时传入栏级布局修饰符。 */
    modifier: Modifier = Modifier,
) {
    // v2.6.7（P0-3）: 形态解析。优先用 [surface]；未传时退回旧的 [isAgentMode]。
    // 旧分支（isAgentMode 的十几处读取）统一改读这里的局部变量，
    // 避免"参数 Boolean + 新枚举"两个真相源同时生效。
    val resolvedSurface =
        surface ?: if (isAgentMode) ChatSurface.AGENT else ChatSurface.FULL
    val isAgentMode: Boolean = resolvedSurface == ChatSurface.AGENT
    val isMiniPhoneSurface: Boolean = resolvedSurface.isMiniPhone

    val state by remember(viewModel) {
        viewModel.state.distinctUntilChanged { old, new -> old.equalsExcludingInput(new) }
    }.collectAsStateWithLifecycle(initialValue = viewModel.state.value)
    val conversationTree by viewModel.conversationTree.collectAsStateWithLifecycle()
    // B2-01: 消息列表独立 collect,输入框等高频 state 变化不再带动整个消息列表重组。
    val messages by viewModel.messages.collectAsStateWithLifecycle()
    val voiceMessageStore: VoiceMessageStore = koinInject()
    val voicePlaybackController: VoicePlaybackController = koinInject()
    // M4a：工具返回 runtime_missing 时在本轮会话里挂出安装卡。卡片按消息 id 落库，
    // 用户选过的「以后再说」要活过进程重启；只扫描最近 30 条，避免远古消息反复触发。
    val runtimeAppContext = LocalContext.current
    val runtimeMissingMessageId = remember(messages) {
        messages.takeLast(30).lastOrNull { RuntimeMissing.isRuntimeMissingPayload(it.content) }?.id?.toString()
    }
    val runtimeMissing = runtimeMissingMessageId != null
    var runtimeBannerDismissed by remember { mutableStateOf(false) }
    val runtimeCardScope = rememberCoroutineScope()

    // M4c：只在本次安装从“进行中”走到“就绪”时自动续跑一次，避免历史上已装好
    // 的设备打开旧会话时又发一条无意义的“请继续”。
    val runtimeState by RuntimeInstallStatus.state.collectAsStateWithLifecycle()
    val runtimeProgress by RuntimeInstallStatus.progress.collectAsStateWithLifecycle()
    val runtimeError by RuntimeInstallStatus.lastError.collectAsStateWithLifecycle()
    val runtimeRevision by RuntimeInstallStatus.revision.collectAsStateWithLifecycle()
    var runtimeInstallSeen by rememberSaveable { mutableStateOf(false) }
    var runtimeAutoContinued by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(runtimeMissingMessageId) {
        runtimeBannerDismissed = runtimeMissingMessageId?.let {
            RuntimeInstallCardStore.isDismissed(runtimeAppContext, it)
        } ?: false
    }
    ChatRuntimeInstallEffects(
        context = runtimeAppContext,
        viewModel = viewModel,
        snapshot = ChatRuntimeInstallSnapshot(
            messageId = runtimeMissingMessageId,
            state = runtimeState,
            progress = runtimeProgress,
            error = runtimeError,
            revision = runtimeRevision,
            missing = runtimeMissing,
        ),
        flags = ChatRuntimeInstallFlags(
            seen = { runtimeInstallSeen },
            markSeenAction = { runtimeInstallSeen = true },
            autoContinued = { runtimeAutoContinued },
            markAutoContinuedAction = { runtimeAutoContinued = true },
        ),
    )

    // 发送飞行：只在会话的第一条消息用。两端矩形都取 window 坐标，
    // 因为幽灵层画在独立窗口里（见 SendFlightWindow）。
    val inputWindowBoundsRef = remember { androidx.compose.ui.node.Ref<Rect>().apply { value = Rect.Zero } }
    // 底部整块（审批卡 / 待发条 / 待办条 / 过程扁条 / 输入栏）的实际高度。
    // 滚到底部按钮靠它定位：这些条会随运行状态出现或消失，写死偏移必然撞上。
    var bottomBarHeightPx by remember { mutableIntStateOf(0) }
    val listWindowBoundsRef = remember { androidx.compose.ui.node.Ref<Rect>().apply { value = Rect.Zero } }
    var sendFlight by remember { mutableStateOf<SendFlight?>(null) }
    val isStreaming = state.isStreaming
    val isWaitingFirstToken = state.isWaitingFirstToken
    val visionProgress = state.visionProgress
    // P2-13: 桌面端快捷键总开关(Expanded 窗口 + 物理键盘)
    val desktopShortcutsEnabled = rememberDesktopShortcutsEnabled()
    // P2-1: 大屏(Expanded)下消息列表居中限宽 720dp
    val widthClass = rememberWindowWidthClass()
    // Phase 3 3E: 定时消息横幅
    val pendingMessageManager: io.zer0.muse.data.schedule.PendingMessageManager = koinInject()
    val pendingMessages by pendingMessageManager.pendingMessagesFlow.collectAsStateWithLifecycle(initialValue = emptyList())
    val pendingScope = rememberCoroutineScope()
    // v1.45: 用 ViewModel 中缓存的滚动位置初始化 LazyListState,切页/后台后恢复位置
    // v2.2.1: Agent 模式用独立缓存恢复用户离开前的位置;普通会话维持原行为
    val agentCachedIndex = state.agentListFirstVisibleItemIndex.takeIf { it >= 0 }
    val listState =
        rememberLazyListState(
            initialFirstVisibleItemIndex =
            if (state.isAgentMode && agentCachedIndex != null) {
                agentCachedIndex
            } else {
                state.listFirstVisibleItemIndex
            },
            initialFirstVisibleItemScrollOffset =
            if (state.isAgentMode && agentCachedIndex != null) {
                state.agentListFirstVisibleItemScrollOffset
            } else {
                state.listFirstVisibleItemScrollOffset
            },
        )
    // v1.45: 滚动位置变化时同步缓存到 ViewModel
    // 滚动中只读列表状态；停止后再持久化一次位置。滚动过程中写全局
    // ChatUiState 会让整个 ChatScreen 重组，并与列表测量形成反馈环。
    LaunchedEffect(listState) {
        snapshotFlow { listState.firstVisibleItemIndex to listState.firstVisibleItemScrollOffset }
            .distinctUntilChanged()
            .filter { !listState.isScrollInProgress }
            .collect { (index, offset) ->
                viewModel.onListScrollPositionChanged(index, offset)
            }
    }
    // v2.6.7 fix（卡片审计）: 卡片回传处理器收敛到一处。
    // 旧实现只在 MessageBubble 调用点内联定义，而分组操作卡（ToolRunCard，
    // 连续 >=2 个工具调用时出现）根本没拿到桥 —— 于是同一张 show_card
    // 单独出现能点、被分组后就不能点，且无任何提示。
    val handleCardAction: (String, CardAction) -> Unit =
        remember(viewModel) {
            { messageId: String, action: CardAction ->
                when (action) {
                    is CardAction.Send -> viewModel.sendFromCard(action.text, action.cardId, action.data)
                    is CardAction.Save -> viewModel.saveCardAsArtifact(
                        messageId = messageId,
                        language = action.language,
                        content = action.content,
                    )
                    is CardAction.Favorite -> viewModel.favoriteCard(
                        cardId = action.cardId ?: messageId,
                        language = action.language,
                        content = action.content,
                    )
                }
            }
        }
    val context = LocalContext.current
    // v2.6.2: 预解析常用提示文案 —— 深度嵌套的回调 lambda 里用 context.getString
    // 会触发 lint LocalContextGetResourceValueCall（应在组合期用 stringResource）。
    val copiedToastText = androidx.compose.ui.res.stringResource(R.string.chat_copied_toast)
    val backgroundSavedText = androidx.compose.ui.res.stringResource(R.string.chat_background_saved)
    val backgroundSaveFailedText = androidx.compose.ui.res.stringResource(R.string.chat_background_save_failed)
    val backgroundClearedText = androidx.compose.ui.res.stringResource(R.string.chat_background_cleared)
    val forwardNoSessionText = androidx.compose.ui.res.stringResource(R.string.chat_forward_no_session)
    // chat_forward_done 带参数，无法预先展开；在组合期用 resources 构造一个取词函数，
    // 避免在回调 lambda 里直接访问 LocalContext 取资源值（lint 会拦）。
    // v2.6.3 修复: 必须用无参 stringResource —— 带参会在组合期立即 String.format,
    // 把 "%1$s" 字面量填进去,导致下方 .replace("%1\$s", title) 永远替换不到,
    // toast 只能显示「已转发到「%1$s」」。与设置页表情包崩溃同源。
    val forwardDoneFormat = androidx.compose.ui.res.stringResource(R.string.chat_forward_done)
    // Phase 8.5 修复: 用于在 IO 线程读 clipboard(原实现在主线程同步读 primaryClip,
    // 是一次跨进程 IPC,Android 10+ 后台访问受限时可能 ANR)
    val ioScope = rememberCoroutineScope()
    // ── A1: 会话内查找 — 状态 / 命中计算 / 跳转 ──
    // 就地查找条开关、查询词、当前命中在命中列表中的索引(切换会话时随 rememberSaveable 重置)
    var showInChatSearch by rememberSaveable { mutableStateOf(false) }
    var inChatQuery by rememberSaveable { mutableStateOf("") }
    var currentMatchIndex by rememberSaveable { mutableStateOf(0) }
    // P1-1: 实时语音对话全屏模式开关(语音对话状态机接线到聊天页)
    var showVoiceConversation by remember { mutableStateOf(false) }
    var voiceConversationOrigin by remember { mutableStateOf<VoiceConversationOrigin?>(null) }
    // v2.x: 委员会 — 从对话召唤临时群聊讨论(结论经 DeferredResultStore 回灌本条会话)
    var showCommitteeDialog by remember { mutableStateOf(false) }
    // 命中列表:当前会话已加载消息中,内容含查询词(忽略大小写)的消息 id;空查询或未开启查找时返回空。
    // 仅覆盖已加载消息(OBSERVE_LIMIT 内),更早历史需先上滑加载更多。
    // A1 门禁:没开会话内查找就不做这轮全量扫描 —— messages 在流式期间每个 flush 都是新列表实例,
    // 少了这个门禁,displayContent+contains 的全表扫描会随刷新反复执行。showInChatSearch 同时作为 key,
    // 开启查找后立即重算命中,关闭时清空命中(此时查找条本身也不再展示)。
    val findMatches =
        remember(messages, inChatQuery, showInChatSearch) {
            val q = inChatQuery.trim()
            if (!showInChatSearch || q.isEmpty()) {
                emptyList()
            } else {
                messages.filter {
                    val text = InternalMarkupSanitizer.displayContent(it.content)
                    text.isNotBlank() && text.contains(q, ignoreCase = true)
                }
                    .map { it.id.toString() }
            }
        }

    // 跳转:复用 v2.x setTargetMessage 管线(滚动定位 + 文本高亮 + 2.5s 窗口);
    // 负索引/越界取模回绕,支持上一条/下一条循环跳转。
    fun jumpToMatch(index: Int) {
        if (findMatches.isEmpty()) return
        val size = findMatches.size
        val safe = ((index % size) + size) % size
        currentMatchIndex = safe
        viewModel.setTargetMessage(findMatches[safe], inChatQuery.trim())
    }
    // 查询词变化(或流式期间命中数变化)时自动跳到第一条命中;空查询清空高亮状态
    LaunchedEffect(inChatQuery, findMatches.size) {
        if (!showInChatSearch) return@LaunchedEffect
        if (findMatches.isEmpty()) {
            viewModel.setTargetMessage(null, null)
        } else {
            currentMatchIndex = 0
            viewModel.setTargetMessage(findMatches[0], inChatQuery.trim())
        }
    }
    // 阶段 5: 模型切换底部面板展开状态
    val sheetState = remember { ChatSheetState() }
    // F-2: 跨会话转发目标文本(null=未在转发弹窗状态)
    var forwardText by remember { mutableStateOf<String?>(null) }
    val knowledgeDao: KnowledgeDocDao = koinInject()
    val knowledgeDocs by knowledgeDao.observeAllUser().collectAsStateWithLifecycle(initialValue = emptyList())
    // v1.95: 注入 SettingsRepository 用于读取/保存 ASR 提示状态
    val settings: SettingsRepository = koinInject()
    val mcpRegistry: McpRegistry = koinInject()
    val mcpAssistantRepository: AssistantRepository = koinInject()
    val mcpServers by mcpRegistry.servers.collectAsStateWithLifecycle()
    val boundMcpIds = remember(state.currentAssistant) {
        state.currentAssistant?.let(mcpAssistantRepository::parseMcpServerIds).orEmpty()
    }
    val boundMcpServers = remember(mcpServers, boundMcpIds) {
        mcpServers.filter { it.enabled && it.id in boundMcpIds }
    }
    var showMcpSources by remember(state.currentSessionId) { mutableStateOf(false) }
    var mcpSource by remember(state.currentSessionId) { mutableStateOf<Pair<McpServerConfig, McpContentBrowserKind>?>(null) }
    if (showMcpSources) {
        MuseDialog(
            title = stringResource(R.string.mcp_chat_sources),
            onDismissRequest = { showMcpSources = false },
            content = {
                Column(verticalArrangement = Arrangement.spacedBy(MuseSpacing.sm)) {
                    boundMcpServers.forEach { server ->
                        Text(server.name, style = MaterialTheme.typography.titleSmall)
                        MuseActionSheetRow(text = stringResource(R.string.mcp_resource_browser)) {
                            showMcpSources = false
                            mcpSource = server to McpContentBrowserKind.RESOURCES
                        }
                        MuseActionSheetRow(text = stringResource(R.string.mcp_prompt_browser)) {
                            showMcpSources = false
                            mcpSource = server to McpContentBrowserKind.PROMPTS
                        }
                    }
                }
            },
            confirmText = stringResource(R.string.common_close),
            onConfirm = { showMcpSources = false },
        )
    }
    mcpSource?.let { (server, kind) ->
        McpContentBrowser(
            server = server,
            kind = kind,
            registry = mcpRegistry,
            onDismiss = { mcpSource = null },
            onDraft = { text ->
                val previousInput = viewModel.state.value.input
                viewModel.updateInput(listOf(previousInput, text).filter(String::isNotBlank).joinToString("\n\n"))
                mcpSource = null
            },
        )
    }
    val accountState by settings.accountStateFlow.collectAsStateWithLifecycle(initialValue = io.zer0.muse.data.AccountState())
    // Phase 4: 当前选中的气泡皮肤;未选中/皮肤非法时为 null,MessageBubble 保持既有外观。
    // 插件皮肤来自已安装 ui-skin 插件(每次读取重新校验),插件禁用/卸载后 store 自动回退内置 default。
    val pluginSkinSource: io.zer0.muse.ui.theme.PluginSkinSource = koinInject()
    val bubbleSkinStore =
        remember(context, pluginSkinSource) {
            io.zer0.muse.ui.theme.BubbleSkinStore(context, pluginSkinSource)
        }
    val bubbleSkin by bubbleSkinStore.selectedSkinFlow.collectAsStateWithLifecycle(initialValue = null)
    // 本地离线语音模型是否就绪：输入栏「发送键 ↔ 语音键」的唯一开关。
    // 模型下载完成/删除时由 asr 包推 StateFlow，不在这里轮询文件系统。
    val localModelReady by io.zer0.muse.asr.local.LocalModelStoreBridge.readyFlow
        .collectAsStateWithLifecycle()
    // 系统语音识别器是否存在：只在 SYSTEM 引擎下影响麦克风是否出现。
    // remember 住结果即可 —— 装/卸语音服务需要重启应用才会变，没必要每帧探测。
    val systemRecognizerAvailable = remember { io.zer0.muse.ui.speech.SpeechInput.isAvailable(context) }
    val proactiveSessionPreferences: io.zer0.muse.proactive.ProactiveSessionPreferenceRepository = koinInject()
    val effectiveSessionId = effectiveChatSessionId(state)
    var proactiveSessionMuted by remember(effectiveSessionId) { mutableStateOf(false) }
    LaunchedEffect(effectiveSessionId) {
        proactiveSessionMuted =
            effectiveSessionId?.let {
                runCatching { proactiveSessionPreferences.isMuted(it) }.getOrDefault(false)
            } ?: false
    }
    val proactiveTogglePresentation =
        io.zer0.muse.ui.chat.ProactiveSessionMutePresentation.of(
            muted = proactiveSessionMuted,
            hasSession = effectiveSessionId != null,
        )
    // 会话级浏览器注册表：UI 只观察已实际创建的 session manager，避免新会话
    // 在 Compose 期间产生副作用并在标题栏显示“未启动”入口。
    val browserRegistry: io.zer0.muse.tools.BrowserManagerRegistry = koinInject()
    val activeBrowserSessions by browserRegistry.activeSessionIds.collectAsStateWithLifecycle()
    // Agent 使用 agentSessionId，普通聊天使用 currentSessionId，避免会话串页。
    val browserSessionId = if (isAgentMode) state.agentSessionId else state.currentSessionId
    val currentBrowserManager =
        remember(browserSessionId, activeBrowserSessions) {
            browserSessionId?.let(browserRegistry::getIfActive)
        }
    // v1.0.75 fix (用户反馈): Markdown 格式工具条整条移除,不再有富文本开关

    // v1.0.4 (P3-4): 性能模式 — 通过 MessagePaginator 对 messages 做内存级分页,
    // LazyColumn 只渲染最近 N 条,上滑到顶时扩展下一页(纯本地内存分页);
    // 全部展开后再上滑才触发 DB loadMoreHistory。
    // 关闭时 visibleMessages == messages,行为与原有逻辑完全一致。
    val performanceMode = state.chatPreferences.performanceMode
    // 分页和数量提示只统计真正可渲染的消息，空 assistant / 内部协议壳不应占用配额。
    var paginatorPageCount by rememberSaveable { mutableStateOf(1) }
    // B7-03: 会话内未读状态
    // 切换会话 / 关闭性能模式时重置分页计数
    LaunchedEffect(effectiveChatSessionId(state)) {
        paginatorPageCount = 1
    }
    LaunchedEffect(performanceMode) {
        if (!performanceMode) paginatorPageCount = 1
    }
    var savedPaginatorScrollOffset by remember { mutableStateOf(0) }
    // v2.x: 上下文分隔线的展开状态（默认收起 —— 压缩后应当看起来像"从新上下文继续"）。
    // 按会话记忆：切换会话后回到默认收起，而不是沿用上一个会话的展开状态。
    var contextDividerExpanded by remember(state.currentSessionId, state.agentSessionId) {
        mutableStateOf(false)
    }
    // v2.x: 流式输出时 messages 一秒会变很多次,同一对 (hidden, total) 重复打了几十行。
    // 这条日志本身有用(诊断「某些消息为什么不显示」),所以只去重、不删。
    val chatRenderLogGate = remember { ChatRenderLogGate() }
    val chatWindow = remember(
        messages,
        paginatorPageCount,
        performanceMode,
        isAgentMode,
        state.isAgentMode,
        state.isSwitchingSession,
        state.contextCheckpointBoundaryId,
        contextDividerExpanded,
        state.chatPreferences.showToolCallDetails,
    ) {
        if (isAgentMode && !state.isAgentMode && !state.isSwitchingSession) {
            io.zer0.muse.perf.ChatMessageWindowResult(
                visible = emptyList(),
                allRenderableCount = 0,
                projectedRenderableCount = 0,
                byId = emptyMap(),
            )
        } else {
            ChatMessageWindow.project(
                messages = messages,
                pageSize =
                if (performanceMode) {
                    MessagePaginator.DEFAULT_PAGE_SIZE * paginatorPageCount
                } else {
                    Int.MAX_VALUE
                },
                isRenderable = { message ->
                    isRenderableChatMessage(message, state.chatPreferences.showToolCallDetails)
                },
                boundaryMessageId = state.contextCheckpointBoundaryId,
                includeBeforeBoundary = contextDividerExpanded,
            )
        }
    }
    val visibleMessages = chatWindow.visible
    val latestVisibleMessages by rememberUpdatedState(visibleMessages)
    val playNextUnplayedVoice: (String) -> Unit =
        remember(voiceMessageStore, voicePlaybackController) {
            fun advanceFrom(finishedMsgId: String) {
                val currentMsgs = latestVisibleMessages
                val startIdx = currentMsgs.indexOfFirst { it.id.toString() == finishedMsgId }
                if (startIdx < 0) return
                val played = voicePlaybackController.state.playedUris
                currentMsgs
                    .drop(startIdx + 1)
                    .asSequence()
                    .filter { it.role != MessageRole.USER }
                    .mapNotNull { candidate ->
                        val nextUri = candidate.voiceUri?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                        if (nextUri in played) return@mapNotNull null
                        val nextFile = voiceMessageStore.resolve(nextUri) ?: return@mapNotNull null
                        Triple(candidate.id.toString(), nextUri, nextFile)
                    }
                    .firstOrNull()
                    ?.let { (nextId, nextUri, nextFile) ->
                        voicePlaybackController.toggle(nextUri, nextFile) {
                            advanceFrom(nextId)
                        }
                    }
            }
            ::advanceFrom
        }
    val renderableMessageCount = chatWindow.allRenderableCount
    val projectedRenderableCount = chatWindow.projectedRenderableCount
    val hiddenShells = messages.size - renderableMessageCount
    if (chatRenderLogGate.shouldLog(hiddenShells, messages.size)) {
        Logger.d(
            "ChatRender",
            "hidden non-renderable messages=$hiddenShells, total=${messages.size}, " +
                "session=${state.currentSessionId ?: state.agentSessionId ?: "none"}",
        )
    }

    // v1.0.74 fix (前端审计 1.1): 消息区在 LazyColumn 的起始全局索引。
    // 消息前后有条件插入的额外 item(agent_mode_hint/load_more/shimmer/subagent_task_list 等),
    // v2.x: 上下文分隔线的锚点消息 id —— 只在收起状态下可见列表的第一条上画线。
    // 展开时老消息全部显示，线就不再需要（用户已经能看到原文）。
    val boundaryIdForRender: String? =
        state.contextCheckpointBoundaryId?.takeIf { !contextDividerExpanded }
    // 所有"消息局部索引 ↔ 全局索引"换算必须加这个偏移,否则 isAtBottom/滚动定位全错位。
    val messageStartIndex =
        run {
            var idx = 0
            val showAgentHint =
                !state.weakToolHint.isNullOrEmpty() || !state.agentModeHint.isNullOrEmpty()
            if (showAgentHint) idx++
            if (state.isLoadingMore) idx++
            idx
        }

    // 操作组聚合(渲染层):把连续的工具调用消息合成一组。
    // 组首条渲染 ToolRunCard,组内其余条不渲染 —— 消息索引不变,滚动定位/搜索高亮无需调整。
    val showToolCallDetails = state.chatPreferences.showToolCallDetails
    // 产物去重:任务卡(挂在助手消息上)已经把每步的产物画出来了,
    // 对应的独立工具展示消息若再画一次,用户就会看到同一张卡上下各一份。
    // 这里预计算「产物已由父消息任务卡渲染」的工具消息 id。
    //
    // v2.6.8: 交付物(show_card)不在去重范围内 —— 卡片是用户要的东西本身,
    // 应当作为一等内联卡留在消息流里;任务卡的步骤只留一行「已生成卡片」引用。
    // 否则用户必须展开执行计划才能看见自己刚生成的卡(真机反馈的直接来源)。
    val cardRenderedByTaskCard by remember(visibleMessages, state.taskCards) {
        derivedStateOf {
            val covered = toolMessageIdsCoveredByTaskCards(
                messages = visibleMessages,
                taskCardOwnerIds = state.taskCards.keys,
            )
            if (covered.isEmpty()) return@derivedStateOf emptySet()
            covered - inlineDeliverableMessageIds(visibleMessages)
        }
    }
    val groupedRuns by remember(visibleMessages, state.taskCards, showToolCallDetails, isStreaming, state.chatPreferences.showReasoning) {
        derivedStateOf {
            if (!showToolCallDetails) return@derivedStateOf emptyMap()
            val liveStreamingLastId = if (isStreaming) visibleMessages.lastOrNull()?.id else null
            // 过程消息 = 没有最终正文、且带工具或思考内容的助手侧消息。
            //
            // v2.6.8: 交付物(show_card)永不入组 —— 组卡默认折叠，
            // 把卡片收进去等于又让它藏起来，与“不展开就能看到”相反。
            // 正在流式思考中的最新纯思考助手消息保留在 MessageBubble 内，避免正文首字到达时
            // 从 ToolRunCard 切到 MessageBubble 导致卡片闪跳与计时归零。
            io.zer0.muse.ui.chat.ChatDisplayGrouper.group(
                messages = visibleMessages,
                isGroupable = { msg ->
                    !isInlineDeliverableTool(msg.toolCallInfo?.toolName) &&
                        !(liveStreamingLastId != null && msg.id == liveStreamingLastId && msg.toolCallInfo == null) &&
                        // 「纯过程」= 没有最终正文。用净化后的可见文本判断，与渲染口径一致。
                        io.zer0.muse.transformer.InternalMarkupSanitizer
                            .displayContent(msg.content)
                            .isBlank() &&
                        (msg.toolCallInfo != null || (state.chatPreferences.showReasoning && !msg.reasoning.isNullOrBlank()))
                },
                // 挂任务卡的那条消息：不进组（任务卡要自己渲染），也不截断分组。
                // 否则一轮回复会被劈成「思考 / 工具 / 执行计划」几块卡。
                isTransparent = { msg -> state.taskCards[msg.id.toString()] != null },
            ).filterIsInstance<io.zer0.muse.ui.chat.ChatDisplayItem.Grouped>()
                .flatMap { run -> run.msgs.map { it.id.toString() to run } }
                .toMap()
        }
    }

    // v0.48: 派生状态 — isAtBottom 判断列表是否在底部(用户没往上滚)
    // v1.52: 收紧阈值 — 仅当最后一项的底部在视口内才算"在底部",
    //        避免"部分可见=在底部"导致流式增量把用户拉回底部。
    // v1.0.4 (P3-4): 性能模式下用 visibleMessages(实际渲染列表)判断,而非 messages。
    val truncatedMarker = stringResource(R.string.err_reply_truncated)
    val renderRows =
        remember(
            visibleMessages,
            isStreaming,
            state.chatPreferences.showToolCallDetails,
            state.chatPreferences,
            state.taskCards,
            state.selectionMode,
            state.isTranslating,
            state.translatingMessageId,
            state.tokenEstimateEnabled,
            truncatedMarker,
        ) {
            val lastVisibleMessageId = visibleMessages.lastOrNull()?.id
            visibleMessages.flatMapIndexed { messageIndex, message ->
                val hasRichContent =
                    message.toolCallInfo != null ||
                        !message.toolCalls.isNullOrEmpty() ||
                        state.taskCards[message.id.toString()] != null
                ChatMessageRenderRows.project(
                    message = message,
                    isStreaming = isStreaming,
                    hasRichContent = hasRichContent,
                    messageIndex = messageIndex,
                    isLastMessage = message.id == lastVisibleMessageId,
                    allowSplitting = !state.selectionMode,
                    hasRenderableFooter =
                    !ChatMessageRenderRows.needsFooterDecision(
                        message = message,
                        isStreaming = isStreaming,
                        hasRichContent = hasRichContent,
                    ) ||
                        ChatMessageRenderRows.hasRenderableFooter(
                            ChatMessageRenderRows.FooterFacts(
                                message = message,
                                isStreaming = isStreaming,
                                isTranslating =
                                state.isTranslating &&
                                    state.translatingMessageId == message.id,
                                isLastAssistant =
                                message.id == lastVisibleMessageId &&
                                    message.role == MessageRole.ASSISTANT,
                                chatPreferences = state.chatPreferences,
                                showsModelName = state.chatPreferences.showModelName,
                                showsTokenStats =
                                message.id == lastVisibleMessageId &&
                                    state.tokenEstimateEnabled,
                                branchCount = message.variantCount,
                                canContinue =
                                message.id == lastVisibleMessageId &&
                                    (
                                        MessageMarkers.isInterrupted(message.content) ||
                                            MessageMarkers.isTruncated(message.content, truncatedMarker)
                                        ),
                            ),
                        ),
                )
            }
        }
    val isAtBottom by remember(
        visibleMessages.size,
        visibleMessages.lastOrNull()?.id,
        messageStartIndex,
        renderRows.size,
    ) {
        derivedStateOf {
            if (visibleMessages.isEmpty()) return@derivedStateOf true
            // v2.4.5 fix: 不能再前滚即视为已在底部。消息区尾部会插入 shimmer(思考/工具
            // 执行)/图片视频占位/子代理任务卡等尾随项,旧判定要求"最后可见项恰好是最后
            // 一条消息",这些项一出现就恒为 false —— 明明已在底部却判定没到底,进而把
            // userScrolledUp 锁死、停止自动跟随(用户反馈:每次回复都要手动滑到底)。
            if (!listState.canScrollForward) return@derivedStateOf true
            val lastVisible = listState.layoutInfo.visibleItemsInfo.lastOrNull() ?: return@derivedStateOf false
            val viewportEnd = listState.layoutInfo.viewportEndOffset
            // 最后可见项到达/越过消息区末条(容纳尾随项),且其底部在视口底部附近。
            // v1.0.74 fix (前端审计 1.1): 原实现 lastVisible.index == visibleMessages.lastIndex
            // 用全局索引比局部索引,agent_hint/load_more 等额外 item 存在时恒 false。
            lastVisible.index >= messageStartIndex + renderRows.lastIndex &&
                (lastVisible.offset + lastVisible.size) <= viewportEnd + 150
        }
    }

    // v1.53-A1: 上滑加载更多历史消息 — 到达列表顶部(firstVisibleItemIndex==0)且满足条件时触发。
    // 触发后 ViewModel 设置 lastHistoryLoadCount,下面的 LaunchedEffect 据此调整滚动位置,
    // 跳过新插入的条数,使 firstVisibleItemIndex 变为 lastHistoryLoadCount(>0),
    // 从而避免在顶部重复触发(用户需再次主动上滑才继续加载)。
    var savedScrollOffset by remember { mutableStateOf(0) }
    val loadMoreTrigger by remember(
        state.hasMoreHistory,
        state.isLoadingMore,
        state.isStreaming,
        messages.isNotEmpty(),
        performanceMode,
        visibleMessages.size,
        renderableMessageCount,
    ) {
        derivedStateOf {
            state.hasMoreHistory &&
                !state.isLoadingMore &&
                !state.isStreaming &&
                messages.isNotEmpty() &&
                listState.firstVisibleItemIndex == 0 &&
                // v1.0.4 (P3-4): 性能模式下仅当 visibleMessages 已覆盖全部 messages 时才触发 DB 加载,
                // 否则由 paginatorLoadMoreTrigger 先扩展内存分页
                (!performanceMode || visibleMessages.size >= projectedRenderableCount)
        }
    }
    LaunchedEffect(loadMoreTrigger) {
        if (loadMoreTrigger) {
            // 记录当前 offset,加载完成后跳到新位置时保持视觉位置
            savedScrollOffset = listState.firstVisibleItemScrollOffset
            viewModel.loadMoreHistory()
        }
    }
    // B7-03: 到底自动标记已读
    LaunchedEffect(isAtBottom, messages.lastOrNull()?.id) {
        if (isAtBottom) viewModel.markSessionRead()
    }
    // v1.0.4 (P3-4): 性能模式内存分页触发 — 到达顶部且 messages 还有未渲染的更早消息时,
    // 扩展 paginatorPageCount(纯本地内存分页,不查 DB)。扩展后通过 scrollToItem 保持视觉位置不跳。
    val paginatorLoadMoreTrigger by remember(
        performanceMode,
        projectedRenderableCount,
        visibleMessages.size,
        state.isStreaming,
    ) {
        derivedStateOf {
            performanceMode &&
                projectedRenderableCount > visibleMessages.size &&
                !state.isStreaming &&
                listState.firstVisibleItemIndex == 0
        }
    }
    LaunchedEffect(paginatorLoadMoreTrigger) {
        if (paginatorLoadMoreTrigger) {
            // 记录当前 offset,加载后跳到新位置保持视觉位置
            savedPaginatorScrollOffset = listState.firstVisibleItemScrollOffset
            val previousSize = visibleMessages.size
            paginatorPageCount++
            // 等待 visibleMessages 重新计算并增长(produceState 异步更新)
            withTimeoutOrNull(1000L) {
                snapshotFlow { visibleMessages.size }
                    .filter { it > previousSize }
                    .first()
            }
            // 加载完成后跳到新位置(原来在顶部的消息现在在 addedCount 位置)
            val addedCount = visibleMessages.size - previousSize
            if (addedCount > 0) {
                // v1.0.74 fix (前端审计 1.1): 加消息区起始偏移,agent_hint/load_more 存在时定位不错位
                val rowOffset =
                    ChatRenderRowIndex.firstRowForMessage(renderRows, addedCount)
                listState.scrollToItem(messageStartIndex + rowOffset, savedPaginatorScrollOffset)
            }
            savedPaginatorScrollOffset = 0
        }
    }
    // v1.53-A1: 加载完成后调整滚动位置,保持视觉位置不跳动
    // (原来在顶部的消息现在在 lastHistoryLoadCount 位置)
    // v1.0.4 (P3-4): 性能模式下,DB 加载更多后同步扩展 paginatorPageCount,
    // 让 visibleMessages 包含新加载的旧消息(否则 visibleMessages 仍是最新 N 条,看不到新加载的更老消息)。
    LaunchedEffect(state.lastHistoryLoadCount) {
        if (state.lastHistoryLoadCount > 0) {
            if (performanceMode) {
                paginatorPageCount++
                // 等待 visibleMessages 重新计算并覆盖全部 messages
                val targetSize = renderableMessageCount
                withTimeoutOrNull(1000L) {
                    snapshotFlow { visibleMessages.size }
                        .filter { it >= targetSize }
                        .first()
                }
            }
            // v1.0.74 fix (前端审计 1.1): 加消息区起始偏移,agent_hint/load_more 存在时定位不错位
            val messageOffset = state.lastHistoryLoadCount
            val rowOffset =
                ChatRenderRowIndex.firstRowForMessage(renderRows, messageOffset)
            listState.scrollToItem(messageStartIndex + rowOffset, savedScrollOffset)
            viewModel.clearHistoryLoadCount()
            savedScrollOffset = 0
        }
    }
    // v2.6.7: 去掉“草稿已恢复”toast 与输入栏「草稿」标签。
    // 用户的原话是：不要任何提示，也不要做特意的回复，把内容持久化就行。
    // 输入框里有字就当字摆着 —— 那本来就是用户自己打的，没必要提醒他。

    // v2.x: 从搜索结果点击消息跳转 — 滚动到目标消息并短暂高亮。
    //
    // 触发条件:state.targetMessageId 非空(由 SearchScreen onOpenMessage →
    // MainActivity switchSession + setTargetMessage 设置)。
    //
    // 流程:
    //  1. 等 visibleMessages 包含目标消息(超时 5s,覆盖 switchSession 异步加载)
    //     — switchSession 协程完成时 currentSessionId 变化,本 LaunchedEffect 重新触发(旧协程取消)
    //  2. 性能模式下若 messages 含目标消息但 visibleMessages 未覆盖,临时扩展 paginatorPageCount
    //  3. scrollToItem 到对应索引(瞬时,无动画,避免长会话动画卡顿)
    //  4. 延迟 2.5s 后调 clearHighlightedMessage 停止高亮
    //  5. 调 consumeTargetMessage 清空 targetMessageId,避免重复触发
    //
    // 限制:若目标消息在更早的历史中(超出 OBSERVE_LIMIT=200 条),需用户手动上滑加载更多,
    //       本 LaunchedEffect 会超时放弃滚动定位(仅清空 targetMessageId,不触发高亮)。
    //
    // 高亮实现:MessageBubble 的 highlightText 参数,见下方 itemsIndexed 内的调用。
    LaunchedEffect(state.targetMessageId, effectiveChatSessionId(state)) {
        val targetId = state.targetMessageId ?: return@LaunchedEffect
        if (targetId.isBlank()) return@LaunchedEffect

        // 性能模式下:若 messages 已含目标消息,临时扩展 paginatorPageCount
        // 让 visibleMessages 覆盖全部 messages(跳转场景需看到目标消息)
        if (performanceMode && messages.any { it.id.toString() == targetId }) {
            val pageSize = MessagePaginator.DEFAULT_PAGE_SIZE
            val requiredPages = (messages.size + pageSize - 1) / pageSize
            if (paginatorPageCount < requiredPages) {
                paginatorPageCount = requiredPages
            }
        }

        // 等待 visibleMessages 包含目标消息
        // (超时 5s:switchSession 异步加载 + 性能模式下 visibleMessages 异步计算)
        val targetIndex =
            withTimeoutOrNull(5000L) {
                snapshotFlow { visibleMessages }
                    .filter { list -> list.any { it.id.toString() == targetId } }
                    .first()
                    .indexOfFirst { it.id.toString() == targetId }
            }
        if (targetIndex == null || targetIndex < 0) {
            // 超时未找到:仅清空 targetMessageId,不触发高亮
            // (消息可能已被删除 / 不在最近 OBSERVE_LIMIT 条内 / 不在当前会话)
            viewModel.consumeTargetMessage()
            return@LaunchedEffect
        }
        // 瞬时滚动到目标消息(长会话用动画会卡顿,且跳转场景需即时定位)
        // v1.0.74 fix (前端审计 1.1): 加消息区起始偏移
        val targetRowIndex =
            ChatRenderRowIndex.firstRowForMessage(renderRows, targetIndex)
        listState.scrollToItem(messageStartIndex + targetRowIndex)
        // 高亮窗口期 2.5s 后清空 highlightedMessageId + searchHighlightQuery
        delay(2500L)
        viewModel.clearHighlightedMessage()
        // 清空 targetMessageId,避免重复触发
        viewModel.consumeTargetMessage()
    }
    // v1.28: 上次消息数量,用于区分"用户发消息"和"流式增量"
    // v1.45: 用 rememberSaveable 保存,避免切页/后台后重置导致误滚到底部
    var lastMessageCount by rememberSaveable { mutableStateOf(0) }
    // v2.0: 自动跟随改用"最后一条用户消息 id 变化"判定 —— 旧实现要求采样瞬间最后一条是 USER,
    // 用户消息与助手占位在两个采样点之间先后落地时会漏判,表现为发完消息列表停在上一条位置。
    var lastSeenUserMessageId by rememberSaveable { mutableStateOf<String?>(null) }
    // v2.0: 会话切换时重置跟踪基线,避免把新会话直接拽到底部。
    var trackedSessionId by rememberSaveable { mutableStateOf<String?>(null) }
    // 审计修复 (8.5): 多选删除确认对话框
    var showDeleteConfirm by remember { mutableStateOf(false) }
    // CHAT-10: 丢弃未完成工具调用需确认
    var showDiscardConfirm by remember { mutableStateOf(false) }
    // 审计修复 (2.3): 首次组合标记 — 初始 lastMessageCount=0 会把首次进入非空会话
    // 误判为"新消息"触发自动滚底,覆盖 v1.45 恢复位置 / 搜索定位。
    var firstCompositionDone by rememberSaveable { mutableStateOf(false) }

    // v1.52: 滑动跟手优化 — 用户主动上滑后锁定 userScrolledUp=true,
    // 流式增量不再自动拉回底部,直到用户点击"滚到底"按钮或手动滑回底部才解锁。
    // 这解决了"助手发消息时用户上滑被一直拽回生成开始处"的问题。
    var userScrolledUp by rememberSaveable { mutableStateOf(false) }
    // 程序滚动标志:animateScrollToItem 期间设 true,避免在滚动结束回调里误判为用户滚动
    val isProgrammaticScroll = remember { mutableStateOf(false) }
    // v1.0.92: 程序滚动结束后的短暂冷却窗口。"滚动结束"事件总在 animateScrollToItem
    // 返回之后才被 snapshotFlow 消费,立即复位 isProgrammaticScroll 会把程序滚动误判为
    // 用户滚动,把 userScrolledUp 错误锁死 — 表现为"助手在发消息,列表固定在原地不动"。
    var programmaticScrollCooldownUntil by remember { mutableStateOf(0L) }

    // v2.2.1: Agent 页面重新进入后,等消息与布局就绪,一次性恢复到离开前的位置。
    // 消息异步加载/列表晚于组合创建时,仅靠 rememberLazyListState 的初始值会落错位置。
    var agentScrollRestored by remember { mutableStateOf(false) }
    LaunchedEffect(state.isAgentMode, state.isSwitchingSession, visibleMessages.size) {
        if (!state.isAgentMode || agentScrollRestored || state.isSwitchingSession) return@LaunchedEffect
        val target = state.agentListFirstVisibleItemIndex
        if (target < 0 || visibleMessages.isEmpty()) return@LaunchedEffect
        val total =
            withTimeoutOrNull(2_000L) {
                snapshotFlow { listState.layoutInfo.totalItemsCount }.first { it > 0 }
            } ?: return@LaunchedEffect
        agentScrollRestored = true
        val targetRow =
            renderRows.getOrNull(target)?.messageIndex?.let { messageIndex ->
                ChatRenderRowIndex.firstRowForMessage(renderRows, messageIndex)
            } ?: target
        listState.scrollToItem(targetRow.coerceIn(0, total - 1), state.agentListFirstVisibleItemScrollOffset)
        // 不在底部时视为"用户停留处",避免新消息/流式增量又把列表拽回底部
        userScrolledUp = listState.canScrollForward
    }

    // 监听滚动结束:仅在"用户触发的滚动"结束时更新锁定状态
    LaunchedEffect(listState) {
        snapshotFlow { listState.isScrollInProgress }
            .distinctUntilChanged()
            .filter { !it } // 仅在滚动结束( false )时触发
            .collect {
                if (!isProgrammaticScroll.value &&
                    System.currentTimeMillis() >= programmaticScrollCooldownUntil
                ) {
                    // H-S4: 加一帧延迟(~16ms),避免 isScrollInProgress 跳变瞬间 layoutInfo 仍是滚动中快照
                    delay(16)
                    // v1.0.92: 延迟后再复查冷却，防等待期间又有程序滚动开始/结束
                    if (System.currentTimeMillis() >= programmaticScrollCooldownUntil) {
                        // 用户滚动结束:根据当前位置更新锁定状态
                        userScrolledUp = !isAtBottom
                    }
                }
            }
    }

    // v1.0.30: 预计算流式跟随偏移量（不能在 snapshotFlow 内调 @Composable）
    // v2.0: 跟随改为"最后一条消息底部对齐视口底部",120dp 顶部偏移已移除(见下方跟随逻辑)。

    // 新消息到来时自动滚到底部(v0.31: 受 chatPrefs.autoScrollToBottom 控制)
    // v0.48: 仅当用户已在底部(isAtBottom)时才自动滚动,用户主动上翻查看历史时不打断
    // v1.28: 用户发消息时(消息数增加)用瞬时滚动(snap),避免动画导致页面跳动;
    //        流式增量用平滑滚动(animate),仅当已在底部时跟随
    // v1.52: 改为 userScrolledUp 标志控制 — 用户上滑一次即停止跟随,
    //        不再依赖 isAtBottom 派生(避免内容增长导致 isAtBottom 误判)。
    // M-CS1: 用 snapshotFlow + sample(100ms) 降频,避免流式 content 变化频繁
    //        取消重启 LaunchedEffect 导致抖动。
    LaunchedEffect(Unit) {
        snapshotFlow {
            val last = messages.lastOrNull()
            val textSignal = (last?.content?.length ?: 0) + (last?.reasoning?.length ?: 0)
            Triple(
                messages.size,
                textSignal,
                state.chatPreferences.autoScrollToBottom,
            )
        }
            .distinctUntilChanged()
            .sample(300L)
            .collect { (size, _, autoScroll) ->
                if (size == 0) return@collect
                if (!autoScroll) return@collect
                // 审计修复 (2.3): 首次进入非空会话不自动滚底,
                // 让 v1.45 恢复位置 / 搜索定位生效;只记录基线。
                if (!firstCompositionDone) {
                    firstCompositionDone = true
                    lastMessageCount = size
                    trackedSessionId = effectiveChatSessionId(state)
                    lastSeenUserMessageId = visibleMessages.lastOrNull { it.role == MessageRole.USER }?.id?.toString()
                    return@collect
                }
                // 快照 visibleMessages,避免 produceState 异步更新导致 guard 与调用之间变空
                val msgs = visibleMessages
                if (msgs.isEmpty()) return@collect
                // v2.0: 切换会话时只重置跟踪基线,不滚动(否则会把新会话直接拽到底部)
                val sessionId = effectiveChatSessionId(state)
                if (sessionId != trackedSessionId) {
                    trackedSessionId = sessionId
                    lastSeenUserMessageId = msgs.lastOrNull { it.role == MessageRole.USER }?.id?.toString()
                    lastMessageCount = size
                    return@collect
                }
                // v2.0: 用"最后一条用户消息 id 是否变化"判定用户新发消息。
                // 旧实现 (`size > lastMessageCount && last?.role == USER`) 在用户消息与
                // 助手占位在两个采样点之间先后落地时会漏判,导致列表停在上一条消息位置不跟随。
                val currentLastUserId = msgs.lastOrNull { it.role == MessageRole.USER }?.id?.toString()
                val isUserSendMessage = currentLastUserId != null && currentLastUserId != lastSeenUserMessageId
                lastSeenUserMessageId = currentLastUserId
                // v1.0.90: 程序化滚动统一加"用户是否已在底部"的前置判断。
                // 原来两个分支都无条件滚动，导致两个实感问题：
                //   1) 往回翻历史时发一条消息，列表直接被拽到底；
                //   2) 助手侧出现"正在思考"或流式追加时，把正在读中途内容的用户拉回底部。
                // v2.0: 用户自己发消息时放宽为"用户没有主动上翻就跟随",
                // 因为新消息落地会先把 isAtBottom 置 false,继续要求 atBottom 会直接不滚动。
                val atBottom = isAtBottom
                // v2.0: 滚到"最后一条消息的底部"而不是把消息顶部钉在 120dp 处。
                // 旧的 120dp 偏移在长消息/流式追加时会让新文字落到屏幕外,
                // 观感像"跟随的是上一条消息"。
                if (isUserSendMessage && (atBottom || !userScrolledUp)) {
                    // 用户刚发消息且在底部(或未主动上翻):瞬时贴到列表绝对底部,并解锁跟随
                    userScrolledUp = false
                    // v1.0.92: 消费紧随的程序滚动结束事件,防误锁
                    programmaticScrollCooldownUntil = System.currentTimeMillis() + 250L
                    // v2.x: 直接向列表末端滚到不能再滚 — 原“消息底部偏移”公式在高于视口的
                    // 长消息上方向相反,消息顶部被钉住、新内容滚出屏幕(用户反馈:跟随的是
                    // “最后一条消息”而不是最新内容)。
                    listState.snapToAbsoluteBottom()
                } else if (!userScrolledUp) {
                    // v2.0.1: 跟随条件简化为"用户未主动上翻" — 旧条件 (atBottom || isStreaming)
                    // 在工具执行阶段会停跟：内容增长使 isAtBottom=false、等待工具时 isStreaming=false，
                    // 两者同时失效则列表定格（用户反馈回归：生成时不始终跟随最后一条）。
                    // userScrolledUp 是唯一意图信号：上翻即停、滚回底部或点"滚到底"即解锁。
                    // v1.0.92: 上一次跟随动画未结束就再次调用会取消/重启动画,造成视觉跳变;
                    // 动画进行中跳过本次采样,动画完成后下一采样点自然续上。
                    if (!listState.isScrollInProgress) {
                        isProgrammaticScroll.value = true
                        try {
                            // v2.x: 只向“距列表末端还差多少”做正向动画滚动 — 精确、永不回滚到
                            // 消息顶部;末条不在视口内时跳过(下一采样周期继续)。
                            // v2.4.5 fix: 用 >= 而非 == —— 消息区尾部会插入 shimmer(思考/工具
                            // 执行)/图片视频占位/子代理任务卡等尾随项,旧判定要求"最后可见项
                            // 恰好是最后一条消息",这些项一出现就恒 false,整段回复期间一次都
                            // 不跟随,用户必须手动滑到底才能看到全文(用户反馈)。
                            val info = listState.layoutInfo
                            val lastVisible = info.visibleItemsInfo.lastOrNull()
                            val lastMessageRow =
                                ChatRenderRowIndex.lastRowForMessage(renderRows, msgs.lastIndex)
                            val lastMessageRowIndex = messageStartIndex + lastMessageRow
                            if (lastVisible != null && lastVisible.index >= lastMessageRowIndex) {
                                val missing = (lastVisible.offset + lastVisible.size) - info.viewportEndOffset
                                if (missing > 0) {
                                    listState.animateScrollBy(missing.toFloat())
                                } else if (listState.canScrollForward) {
                                    // 尾随项已贴底但列表仍可前滚:前滚一屏,把更下方的尾随项带入视口。
                                    val viewport = (info.viewportEndOffset - info.viewportStartOffset).toFloat()
                                    if (viewport > 0f) listState.animateScrollBy(viewport)
                                }
                            }
                        } finally {
                            isProgrammaticScroll.value = false
                            // v1.0.92: 消费紧随其后的"滚动结束"事件,防误锁(见监听器注释)
                            programmaticScrollCooldownUntil = System.currentTimeMillis() + 250L
                        }
                    }
                }
                lastMessageCount = size
            }
    }

    // v0.36 性能优化:modelName 与会话级模型名无关,提到 ChatScreen 作用域避免每个 item 重复查找。
    val modelName =
        remember(state.providers, state.activeProviderId, state.selectedModelId) {
            state.providers
                .firstOrNull { it.id == state.activeProviderId }?.models
                ?.firstOrNull { it.id == state.selectedModelId }?.name
        }
    val assistantDisplayName = state.currentAssistant?.name?.takeIf { it.isNotBlank() }
    val displayModelName =
        if (state.currentAssistant?.useAssistantName == true) {
            assistantDisplayName ?: modelName
        } else {
            modelName
        }

    // v0.51: 观察一次性 toast(模型切换提示等),非空时弹 Toast 并立即清空,避免重组重复弹
    LaunchedEffect(state.toast) {
        state.toast?.let { msg ->
            // M-S7: toast 用 runCatching 包裹,避免弹 toast 异常导致 LaunchedEffect 中断
            runCatching { MuseToast.show(msg) }
            viewModel.clearToast()
        }
    }

    // v1.49: 移除 Vosk 离线识别后,语音输入改为两条路径:
    //  - 有 API Key(DashScope/Step):长按录音 + 松开识别 + 上滑取消(走 ChatViewModel API 路径)
    //  - 无 API Key(SYSTEM):长按麦克风 → 松开 → 弹出系统语音识别 Intent → 回调填文本
    // SYSTEM 路径:系统语音识别 Intent launcher(无 API Key 时的 fallback)
    var systemRecording by remember { mutableStateOf(false) }
    var systemSpeechTarget by rememberSaveable { mutableStateOf<String?>(null) }
    var systemSpeechInFlight by rememberSaveable { mutableStateOf(false) }
    val speechLauncher =
        rememberLauncherForActivityResult(
            contract = ActivityResultContracts.StartActivityForResult(),
        ) { result ->
            systemRecording = false
            val target = systemSpeechTarget
            systemSpeechTarget = null
            systemSpeechInFlight = false
            val text = SpeechInput.parseResult(result.resultCode, result.data?.extras)
            if (text != null) viewModel.applySystemVoiceDraft(target, text)
        }
    val launchSystemSpeech: () -> Unit = launchSpeech@{
        if (systemSpeechInFlight) return@launchSpeech
        val target = systemSpeechTarget
        if (target != null && target == viewModel.composerRecipient()) {
            systemSpeechInFlight = speechLauncher.launchSafely(
                SpeechInput.createIntent(context.getString(R.string.speech_speak_prompt)),
                context,
                context.getString(R.string.chat_voice_not_ready),
            )
            if (!systemSpeechInFlight) systemSpeechTarget = null
        } else {
            systemSpeechTarget = null
        }
    }

    // P6-B2: RECORD_AUDIO 运行时权限申请(API 录音路径需要,SYSTEM Intent 路径由系统处理)
    val micPermissionLauncher =
        rememberLauncherForActivityResult(
            contract = ActivityResultContracts.RequestPermission(),
        ) { granted ->
            if (granted) {
                // 权限弹窗会打断原本的长按手势,授权成功后要求用户再次长按,避免无意中开启无限录音。
                MuseToast.show(context.getString(R.string.chat_mic_permission_granted))
            } else {
                viewModel.reportError(context.getString(R.string.chat_err_mic_permission))
            }
        }

    // P5-E: 文档选择 launcher — 选完后由 ViewModel 读取并解析
    val documentLauncher =
        rememberLauncherForActivityResult(
            contract = ActivityResultContracts.OpenDocument(),
        ) { uri ->
            uri?.let { viewModel.pickDocument(it, context) }
        }

    // v2.6.7: 模型请求读用户文件 —— 工具侧挂起，这里弹系统选择器把结果交回。
    // 模型不能自己指定路径（SAF 要求用户亲自点选），所以只能走这条请求-响应链路。
    val fileAccessRequest by
        io.zer0.muse.tools.FileAccessRequestBridge.pending.collectAsStateWithLifecycle()
    val fileAccessLauncher =
        rememberLauncherForActivityResult(
            contract = ActivityResultContracts.OpenDocument(),
        ) { uri ->
            val request = fileAccessRequest
            if (request != null) {
                if (uri == null) {
                    io.zer0.muse.tools.FileAccessRequestBridge.deliverNoPick(request.id)
                } else {
                    // v2.6.7 fix (AUDIT F11): 读取放到 IO 线程。
                    // 原实现在 ActivityResult 回调里同步读完最多 20 万字符；
                    // ContentResolver 指向云盘 URI 时等于在主线程等网络，可能 ANR。
                    ioScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                        val result = io.zer0.muse.tools.FileAccessRequestBridge.readPickedFile(context, uri)
                        io.zer0.muse.tools.FileAccessRequestBridge.deliver(request.id, result)
                    }
                }
            }
        }
    LaunchedEffect(fileAccessRequest?.id) {
        val request = fileAccessRequest ?: return@LaunchedEffect
        val types = request.mimeTypes.toTypedArray().ifEmpty { arrayOf("*/*") }
        fileAccessLauncher.launchSafely(types, context)
    }

    // v1.0.30: 发送后自动收起键盘
    val focusManager = LocalFocusManager.current
    // 插件斜杠命令：候选列表 + 执行。结果写回输入框，不写聊天历史。
    val pluginCommandHost = io.zer0.muse.ui.plugin.rememberPluginCommandHost(setInput = viewModel::updateInput)
    val pluginCommandScope = rememberCoroutineScope()

    val pickVisualMedia = rememberVisualAttachmentPicker(
        maxItems = ImageGenCoordinator.MAX_PENDING_IMAGES,
        currentRecipient = viewModel::visualAttachmentRecipient,
        onSelected = { request, uris -> viewModel.pickVisualAttachments(request, uris, context) },
    )

    // v2.6.6: 通用文件附件 —— 支持音频、PDF 等 PickVisualMedia 选不到的类型。
    // v1.0.74: 聊天背景(聊天/Agent 共用) — 设置页可自定义,背景图铺在消息层下面
    // v2.6.2（用户反馈）: 三层回落 — 会话级 > 助手级 > 全局默认。
    val settingsRepo = org.koin.compose.koinInject<io.zer0.muse.data.SettingsRepository>()
    val globalChatBackground by settingsRepo.chatBackgroundFlow.collectAsStateWithLifecycle(initialValue = null)
    // v2.6.2（用户反馈）: 深色模式专用背景（可选）
    val darkChatBackground by settingsRepo.chatBackgroundDarkFlow.collectAsStateWithLifecycle(initialValue = null)
    val isDarkTheme = io.zer0.muse.ui.theme.LocalIsDarkTheme.current
    val assistantBackgrounds by settingsRepo.assistantChatBackgroundFlow.collectAsStateWithLifecycle(
        initialValue = emptyMap<String, String>(),
    )
    val sessionBackgrounds by settingsRepo.sessionChatBackgroundFlow.collectAsStateWithLifecycle(initialValue = emptyMap<String, String>())
    // 当前生效会话 id(Agent 模式用 agentSessionId)
    val effectiveSessionIdForBg = if (isAgentMode) state.agentSessionId else state.currentSessionId
    val effectiveAssistantIdForBg = state.currentAssistant?.id ?: "default"
    // 全局默认在深色模式下可被“深色专用背景”覆盖（未设置则继续用主背景）
    val effectiveGlobalBackground = if (isDarkTheme && !darkChatBackground.isNullOrBlank()) {
        darkChatBackground
    } else {
        globalChatBackground
    }
    // 三层回落：会话级 → 助手级 → 全局默认
    val chatBackground: String? =
        io.zer0.muse.data.resolveChatBackground(
            sessionId = effectiveSessionIdForBg,
            assistantId = effectiveAssistantIdForBg,
            sessionBackgrounds = sessionBackgrounds,
            assistantBackgrounds = assistantBackgrounds,
            globalBackground = effectiveGlobalBackground,
        )

    // v2.6.2（用户反馈）: 本对话背景选择器（更多菜单入口）
    val sessionBgLauncher =
        rememberLauncherForActivityResult(
            contract = ActivityResultContracts.GetContent(),
        ) { uri ->
            val sid = effectiveSessionIdForBg
            if (uri != null && !sid.isNullOrBlank()) {
                ioScope.launch {
                    val path = withContext(Dispatchers.IO) {
                        io.zer0.muse.ui.settings.ChatBackgroundStore.saveFromUri(
                            context,
                            uri,
                            io.zer0.muse.ui.settings.ChatBackgroundStore.sessionSlot(sid),
                            unique = true,
                        )
                    }
                    if (path != null) {
                        settingsRepo.saveSessionChatBackground(sid, path)
                        MuseToast.show(backgroundSavedText)
                    } else {
                        MuseToast.show(backgroundSaveFailedText)
                    }
                }
            }
        }
    // E3: 动态渐变背景 — 仅在未设置背景图时生效(背景图优先)
    val chatGradient by org.koin.compose.koinInject<io.zer0.muse.data.SettingsRepository>()
        .chatGradientFlow
        .collectAsStateWithLifecycle(initialValue = null)

    // v2.6: 液态玻璃 — 全应用统一配置。
    // 关键:backdrop 层必须只包“背景本身”,内容是它的兄弟节点。
    // 若把内容(含玻璃组件)包进 layerBackdrop,会形成“玻璃取 backdrop → backdrop 含玻璃”
    // 的渲染递归,导致 RenderThread 栈溢出(SIGSEGV,不报 Java 崩溃)。
    val glassConfig = io.zer0.muse.ui.theme.LocalLiquidGlass.current
    val realGlassAvailable = io.zer0.muse.ui.theme.isRealGlassSupported()
    val glassActive = glassConfig.enabled &&
        realGlassAvailable &&
        !io.zer0.muse.ui.theme.LocalInsideBackdropRecorder.current
    // 本页专属 backdrop 层:只采样本页背景图/渐变,使顶栏岛/输入岛的玻璃有真实质感。
    // 按当前风格只创建实际生效的那一套，避免同时录制双份全屏离屏 GraphicsLayer。
    val pageLayerBackdrop =
        if (glassActive && glassConfig.style == io.zer0.muse.ui.theme.GlassStyle.FROST) {
            com.kyant.backdrop.backdrops.rememberLayerBackdrop()
        } else {
            null
        }
    val pageWaterState =
        if (glassActive && glassConfig.style == io.zer0.muse.ui.theme.GlassStyle.WATER) {
            io.github.fletchmckee.liquid.rememberLiquidState()
        } else {
            null
        }
    // v2.6: 玻璃透出的背景是否偏暗 —— 用于让岛内内容色自适应(深背景→浅字)。
    // 有背景图时无法廉价获知图片亮度,保守按暗处理(深色壁纸更常见);
    // 无背景图时按渐变的两端色亮度判断。
    val backgroundIsDark =
        when {
            !chatBackground.isNullOrBlank() -> true
            // P3-4（审计报告）: 去掉 !! —— chatGradient 是可空属性，
            // Kotlin 不对属性做智能转换，所以用 ?.let 承接。
            else -> chatGradient?.let { g ->
                val start = Color(g.startColorArgb.toInt())
                val end = Color(g.endColorArgb.toInt())
                (start.luminance() + end.luminance()) / 2f < 0.5f
            } ?: (androidx.compose.material3.MaterialTheme.colorScheme.background.luminance() < 0.5f)
        }

    Box(modifier = modifier.fillMaxSize()) {
        // 背景层(backdrop 取样源):背景图 / 双色渐变 / 纯色底。
        // 只包背景,不包内容 —— 这是防渲染递归的关键。
        Box(
            modifier =
            Modifier
                .fillMaxSize()
                .then(
                    if (pageLayerBackdrop != null) {
                        Modifier.layerBackdrop(pageLayerBackdrop)
                    } else {
                        Modifier
                    },
                )
                .then(
                    if (pageWaterState != null) {
                        Modifier.liquefiable(pageWaterState)
                    } else {
                        Modifier
                    },
                ),
        ) {
            if (!chatBackground.isNullOrBlank()) {
                SmartImage(
                    model = chatBackground,
                    contentDescription = stringResource(R.string.chat_background_cd),
                    contentScale = androidx.compose.ui.layout.ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            } else {
                // E3: 双色线性渐变铺底(左上→右下);局部变量取用,delegated property 无法 smart cast
                val gradient = chatGradient
                if (gradient != null) {
                    androidx.compose.foundation.layout.Box(
                        modifier =
                        Modifier
                            .fillMaxSize()
                            .background(
                                androidx.compose.ui.graphics.Brush.linearGradient(
                                    colors =
                                    listOf(
                                        Color(gradient.startColorArgb.toInt()),
                                        Color(gradient.endColorArgb.toInt()),
                                    ),
                                ),
                            ),
                    )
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
            MusePageScaffold(
                // v1.0.72 fix: 内容区 inset 由页面顶栏和输入栏分别负责，避免嵌套在 HomeScreen 时重复避让。
                topBar = {
                    // v2.6.7（P0-3）: 小手机内嵌形态用自己的微信风格顶栏，
                    // 与完整页面/Agent Tab 的玻璃岛顶栏完全分开。
                    if (isMiniPhoneSurface) {
                        MiniPhoneChatTopBar(
                            title = state.currentAssistant?.name
                                ?.takeIf { it.isNotBlank() }
                                ?: stringResource(R.string.assistant_repo_default_name),
                            subtitle = state.sessions
                                .find { it.id == state.currentSessionId }
                                ?.title
                                ?.takeIf { it.isNotBlank() },
                            avatarUrl = state.currentAssistant?.avatarImageUrl,
                            onBack = onBack,
                        )
                    } else if (!resolvedSurface.hidesOwnTopBar || onBack != null) {
                        val currentSession =
                            remember(state.sessions, state.currentSessionId, isAgentMode) {
                                if (isAgentMode) null else state.sessions.find { it.id == state.currentSessionId }
                            }
                        val newSessionFallback = stringResource(R.string.chat_new_session)
                        val sessionTitle =
                            if (isAgentMode) {
                                stringResource(R.string.home_tab_agent)
                            } else {
                                remember(currentSession?.id, currentSession?.title, newSessionFallback) {
                                    currentSession?.let { session ->
                                        io.zer0.muse.data.session.displaySessionTitle(
                                            session.title
                                                ?.replace(REGEX_HTML_NEWLINE_ENTITY, " ")
                                                ?.replace(REGEX_HTML_BR, " ")
                                                ?.replace(REGEX_WHITESPACE, " ")
                                                ?.trim(),
                                            newSessionFallback,
                                        )
                                    } ?: "muse"
                                }
                            }
                        val assistantTitle =
                            state.currentAssistant?.name?.takeIf { it.isNotBlank() }
                                ?: stringResource(R.string.assistant_repo_default_name)
                        val sessionCd = stringResource(R.string.chat_session_cd, "$assistantTitle · $sessionTitle")

                        Box(modifier = Modifier.fillMaxWidth()) {
                            // v2.6.0: 移植群聊顶栏方案 —— 外层一整条玻璃大岛包住所有。
                            // 原逻辑（v2.5.2）只在玻璃关闭时画 scrim，开启时画三颗各自独立的小岛；
                            // 现改为：不管开关都画外岛（开启=玻璃大岛，关闭=全宽渐变），
                            // 内容叠在上面，中间再用实色胶囊嵌一块。
                            ChatTopBarScrim(
                                modifier = Modifier.matchParentSize(),
                                glassActive = glassActive,
                                glassConfig = glassConfig,
                            )
                            Column(modifier = Modifier.fillMaxWidth()) {
                                Row(
                                    modifier =
                                    Modifier
                                        .fillMaxWidth()
                                        .statusBarsPadding()
                                        // v1.0.75 fix (用户反馈): 8dp → 4dp,三岛更贴近状态栏
                                        .padding(horizontal = MusePaddings.screen, vertical = 4.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(MusePaddings.contentGap),
                                ) {
                                    // ── 左岛:返回按钮(共享圆形组件,与右侧菜单同尺寸) ──
                                    // v2.6.0: 不再各自画独立玻璃岛 —— 玻璃由外层大岛提供，
                                    // 按钮本身用实色容器贴在大岛上，与群聊顶栏一致。
                                    if (onBack != null) {
                                        MuseTopBarIconButton(
                                            icon = MuseIcons.arrowLeft,
                                            contentDescription = stringResource(R.string.action_back),
                                            onClick = onBack,
                                        )
                                    } else {
                                        Spacer(Modifier.width(MuseIconSizes.touchTarget))
                                    }

                                    // ── 中岛:助手标题(会话名/模型作为副标题) ──
                                    val sessionTitleInteractionSource = remember { MutableInteractionSource() }
                                    // v2.6.0: 移植群聊顶栏方案 —— 中岛为实色胶囊（左右透出外层大岛玻璃）。
                                    // 试过让中岛也走玻璃引擎，但稿稿下标题与背景对比不足，观感不佳，回退实色。
                                    Surface(
                                        shape = CircleShape,
                                        color = MaterialTheme.colorScheme.surfaceVariant,
                                        // v1.0.75 fix (用户反馈): 44dp → 48dp,中岛加高放大,与缩小后的左右岛(40dp)拉开层级
                                        modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                                    ) {
                                        Box(
                                            modifier =
                                            Modifier
                                                .fillMaxWidth()
                                                // v1.136 T1: 点击=切换会话,长按=更换助手
                                                .combinedClickable(
                                                    interactionSource = sessionTitleInteractionSource,
                                                    indication = null,
                                                    onClick = { sheetState.showSessionSheet = true },
                                                    onLongClick = { sheetState.showAssistantSwitchSheet = true },
                                                )
                                                .semantics { contentDescription = sessionCd },
                                            contentAlignment = Alignment.Center,
                                        ) {
                                            Column(
                                                horizontalAlignment = Alignment.CenterHorizontally,
                                                verticalArrangement = Arrangement.Center,
                                            ) {
                                                Text(
                                                    text = assistantTitle,
                                                    style =
                                                    MaterialTheme.typography.titleMedium.copy(
                                                        fontWeight = FontWeight.Bold,
                                                    ),
                                                    // v2.6.0: 中岛改为实色胶囊，标题固定用 onSurface（不再依赖背景明暗自适应）。
                                                    color = MaterialTheme.colorScheme.onSurface,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis,
                                                )
                                                // v1.0.90: 中间标题岛不再拼模型名 —— 岛宽有限，加上模型名后
                                                // 文字被圆角切掉一截，看着像渲染坏了。副标题只留"会话名 · 陪伴时长"。
                                                if (currentSession != null) {
                                                    // v2.6.10: 天数取**助手**的创建时间，不是会话的。
                                                    // 旧实现算 currentSession.createdAt，表现是「新建一个会话，
                                                    // 陪伴天数归零」，而这个数字表达的是「它陪你多久」，
                                                    // 应该跟着人（助手）走，不该跟着房间走。
                                                    val companionSince = state.currentAssistant
                                                        ?.createdAt
                                                        ?.takeIf { it > 0L }
                                                        ?: currentSession.createdAt
                                                    val days =
                                                        (System.currentTimeMillis() - companionSince) /
                                                            (24 * 60 * 60 * 1000)
                                                    val daysText =
                                                        if (days <= 0L) {
                                                            stringResource(R.string.chat_companion_days_zero)
                                                        } else {
                                                            pluralStringResource(
                                                                R.plurals.chat_companion_days,
                                                                days.toInt(),
                                                                days.toInt(),
                                                            )
                                                        }
                                                    Text(
                                                        text = "$sessionTitle · $daysText",
                                                        style = MaterialTheme.typography.labelSmall,
                                                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.8f),
                                                        maxLines = 1,
                                                        overflow = TextOverflow.Ellipsis,
                                                        // F2 链路 B 终点：与任务列表会话行标题同源共享
                                                        modifier = Modifier.museSharedElement(key = "session-title-${currentSession.id}"),
                                                    )
                                                }
                                            }
                                        }
                                    }

                                    // ── 右岛:三点菜单(共享圆形组件,收纳"选择供应商"/"压缩上下文"等) ──
                                    var showTopMenu by remember { mutableStateOf(false) }
                                    var showWorkspacePick by remember { mutableStateOf(false) }
                                    // 「更多 → 工作区」的下钻选择器；Dialog 是独立窗口，就近声明处渲染即可。
                                    if (showWorkspacePick) {
                                        WorkspaceQuickPickDialog(
                                            onOpen = { path ->
                                                showWorkspacePick = false
                                                onOpenWorkspace(path)
                                            },
                                            onDismiss = { showWorkspacePick = false },
                                            sessionId = effectiveSessionId,
                                        )
                                    }
                                    LaunchedEffect(isStreaming) {
                                        showTopMenu = false
                                    }
                                    Box(
                                        modifier = Modifier.size(MuseIconSizes.touchTarget),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        MuseTopBarIconButton(
                                            icon = MuseIcons.moreVertical,
                                            contentDescription = stringResource(R.string.chat_top_menu_cd),
                                            onClick = { showTopMenu = true },
                                            // 不能跟着 isStreaming 一起禁用：后台子任务在跑时 isStreaming 也为真，
                                            // 用户点「更多」只会觉得按钮坏了（无菜单、无任何反馈）。
                                            // 真正需要空闲的操作在菜单项上各自 enabled 判断，菜单本身永远可打开。
                                            tint =
                                            if (showTopMenu) {
                                                MaterialTheme.colorScheme.primary
                                            } else {
                                                MaterialTheme.colorScheme.onSurface
                                            },
                                        )
                                        // 无遮罩浮动菜单:每个操作独立右对齐弹出。
                                        if (showTopMenu) {
                                            // v1.0.90: 保持右上角三点浮层（曾改成底部面板，按反馈改回）。
                                            MuseFloatingActionMenu(
                                                items =
                                                listOfNotNull(
                                                    MuseFloatingActionItem(
                                                        key = "assistant",
                                                        icon = MuseIcons.chat,
                                                        label = stringResource(R.string.chat_switch_assistant),
                                                        enabled = !isStreaming,
                                                        onClick = {
                                                            showTopMenu = false
                                                            // 复用标题长按的会话级助手切换 Sheet，
                                                            // 不跳助手管理页，也不修改全局默认助手。
                                                            sheetState.showAssistantSwitchSheet = true
                                                        },
                                                    ),
                                                    MuseFloatingActionItem(
                                                        key = "proactive_toggle",
                                                        icon = MuseIcons.sparkle,
                                                        label = stringResource(R.string.chat_proactive_toggle),
                                                        enabled = !isStreaming && proactiveTogglePresentation.enabled,
                                                        checked = proactiveTogglePresentation.checked,
                                                        onClick = {
                                                            showTopMenu = false
                                                            val targetSessionId = effectiveChatSessionId(state)
                                                                ?: return@MuseFloatingActionItem
                                                            val newMuted = !proactiveSessionMuted
                                                            ioScope.launch {
                                                                proactiveSessionPreferences.setMuted(
                                                                    targetSessionId,
                                                                    newMuted,
                                                                )
                                                                proactiveSessionMuted = newMuted
                                                                // 2026-11-20(P2-15):这个开关此前点了没有任何反馈 ——
                                                                // 后台其实已经在按新值工作(诊断面板能看到),但用户以为没生效。
                                                                // 补一条 Toast 明确说出「本条会话」的主动消息开/关。
                                                                MuseToast.show(
                                                                    context.getString(
                                                                        if (newMuted) {
                                                                            R.string.chat_proactive_muted
                                                                        } else {
                                                                            R.string.chat_proactive_unmuted
                                                                        },
                                                                    ),
                                                                )
                                                            }
                                                        },
                                                    ),
                                                    MuseFloatingActionItem(
                                                        key = "voice_conversation",
                                                        icon = MuseIcons.microphone,
                                                        label = stringResource(R.string.voice_conversation_open),
                                                        enabled = effectiveSessionId != null && !isStreaming && !state.isDrawMode &&
                                                            !state.asrState.isRecording && !systemRecording,
                                                        onClick = {
                                                            effectiveSessionId?.let { sessionId ->
                                                                voiceConversationOrigin = VoiceConversationOrigin(
                                                                    sessionId,
                                                                    state.currentAssistant?.id ?: "default",
                                                                    io.zer0.common.ProcessWriteGate.generation,
                                                                )
                                                                showTopMenu = false
                                                                showVoiceConversation = true
                                                            }
                                                        },
                                                    ),
                                                    MuseFloatingActionItem(
                                                        key = "provider",
                                                        // UI-FIX: 原来与「主动消息」共用 AutoAwesome(闪光)，两项图标撞车，
                                                        // 供应商/模型改用芯片图标。
                                                        icon = MuseIcons.memoryChip,
                                                        label = stringResource(R.string.chat_select_provider),
                                                        enabled = !isStreaming,
                                                        onClick = {
                                                            showTopMenu = false
                                                            sheetState.showModelSheet = true
                                                        },
                                                    ),
                                                    MuseFloatingActionItem(
                                                        key = "compress",
                                                        icon = MuseIcons.gitMerge,
                                                        label = stringResource(R.string.chat_update_compress),
                                                        enabled = !isStreaming && !state.isCompressing && messages.size >= 2,
                                                        onClick = {
                                                            showTopMenu = false
                                                            viewModel.manualCompress(updateMemoryFirst = true)
                                                        },
                                                    ),
                                                    MuseFloatingActionItem(
                                                        key = "find",
                                                        icon = MuseIcons.search,
                                                        label = stringResource(R.string.chat_find_in_conversation),
                                                        enabled = messages.isNotEmpty(),
                                                        onClick = {
                                                            showTopMenu = false
                                                            showInChatSearch = true
                                                        },
                                                    ),
                                                    // v2.0.1: 工具调用记录（浮标改为仅生成中显示，历史入口收到菜单）
                                                    MuseFloatingActionItem(
                                                        key = "workspace",
                                                        icon = MuseIcons.folderOpen,
                                                        label = stringResource(R.string.workspace_title),
                                                        onClick = {
                                                            showTopMenu = false
                                                            showWorkspacePick = true
                                                        },
                                                    ),
                                                    MuseFloatingActionItem(
                                                        key = "tool_history",
                                                        icon = MuseIcons.wrench,
                                                        label = stringResource(R.string.chat_tool_calls_title),
                                                        enabled = messages.isNotEmpty(),
                                                        onClick = {
                                                            showTopMenu = false
                                                            sheetState.showToolCallSheet = true
                                                        },
                                                    ),
                                                    if (boundMcpServers.isNotEmpty()) {
                                                        MuseFloatingActionItem(
                                                            key = "mcp_sources",
                                                            icon = MuseIcons.plug,
                                                            label = stringResource(R.string.mcp_chat_sources),
                                                            onClick = {
                                                                showTopMenu = false
                                                                showMcpSources = true
                                                            },
                                                        )
                                                    } else {
                                                        null
                                                    },
                                                    // v2.x: 委员会 — 从对话中随时召唤一组助手开临时群聊讨论
                                                    MuseFloatingActionItem(
                                                        key = "committee",
                                                        icon = MuseIcons.users,
                                                        label = stringResource(R.string.chat_committee),
                                                        enabled = !isStreaming,
                                                        onClick = {
                                                            showTopMenu = false
                                                            showCommitteeDialog = true
                                                        },
                                                    ),
                                                    // v2.6.2（用户反馈）: 本对话背景 — 不影响其他会话
                                                    MuseFloatingActionItem(
                                                        key = "session_background",
                                                        icon = MuseIcons.image,
                                                        label = stringResource(R.string.chat_set_background),
                                                        enabled = !effectiveSessionIdForBg.isNullOrBlank(),
                                                        onClick = {
                                                            showTopMenu = false
                                                            sessionBgLauncher.launchSafely("image/*", context)
                                                        },
                                                    ),
                                                    // v2.6.2（用户反馈）: 清除本对话背景 —— 仅当本会话单独设过时出现
                                                    if (effectiveSessionIdForBg?.let { sessionBackgrounds[it] } != null) {
                                                        MuseFloatingActionItem(
                                                            key = "session_background_clear",
                                                            icon = MuseIcons.trash,
                                                            label = stringResource(R.string.chat_clear_background),
                                                            onClick = {
                                                                showTopMenu = false
                                                                val sid = effectiveSessionIdForBg
                                                                if (!sid.isNullOrBlank()) {
                                                                    ioScope.launch {
                                                                        settingsRepo.saveSessionChatBackground(sid, null)
                                                                        withContext(Dispatchers.IO) {
                                                                            io.zer0.muse.ui.settings.ChatBackgroundStore.deleteSlot(
                                                                                context,
                                                                                io.zer0.muse.ui.settings.ChatBackgroundStore.sessionSlot(
                                                                                    sid,
                                                                                ),
                                                                            )
                                                                        }
                                                                        MuseToast.show(backgroundClearedText)
                                                                    }
                                                                }
                                                            },
                                                        )
                                                    } else {
                                                        null
                                                    },
                                                ),
                                                onDismiss = { showTopMenu = false },
                                                glassActive = glassActive,
                                            )
                                        }
                                    }
                                }
                                // v2.x: 委员会对话框 — 选成员 + 议题,启动临时群聊讨论
                                if (showCommitteeDialog) {
                                    CommitteeDialog(
                                        assistants = state.assistants,
                                        onDismiss = { showCommitteeDialog = false },
                                        onConfirm = { memberIds, topic ->
                                            showCommitteeDialog = false
                                            viewModel.launchCommittee(memberIds, topic)
                                        },
                                    )
                                }
                            }
                        }
                    }
                },
                bottomBar = {
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .onGloballyPositioned {
                                val h = it.size.height
                                if (bottomBarHeightPx != h) bottomBarHeightPx = h
                            },
                        // 多条扁条依次往上排，间距统一由这里给，不靠每条自己撑。
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        // 工具审批卡：固定显示在输入栏上方（紧跟用户操作位置，不随消息流滚动）
                        // CHAT-08: 多张审批卡折叠为「N 项待审批」;折叠(阅读)期间暂停倒计时,
                        // 避免审批在用户阅读时被 30s 自动拒绝。
                        val approvals = state.pendingToolApprovals
                        var approvalsExpanded by rememberSaveable { mutableStateOf(false) }
                        // v2.6.10: 过程扁条的步骤明细弹窗开关
                        var showProcessSheet by rememberSaveable { mutableStateOf(false) }
                        // 折叠期间暂停 VM 侧审批超时;无审批/单张/展开时恢复,避免暂停状态残留。
                        LaunchedEffect(approvals.size, approvalsExpanded) {
                            viewModel.setApprovalTimeoutPaused(approvals.size > 1 && !approvalsExpanded)
                        }
                        // v2.6.0 (AUD-UI-F12): 离开组合(Tab 切走/整页退出)时复位暂停状态。
                        // LaunchedEffect 只在 key 变化时重跑:离开时 pause=true,
                        // 返回时若 key 恰好恢复成同一组合,它不会重新执行,
                        // VM 的 approvalTimeoutPaused 就残留 true —— 新会话的审批
                        // 会被错误地“永久暂停”而不触发 30s 超时。
                        DisposableEffect(Unit) {
                            onDispose { viewModel.setApprovalTimeoutPaused(false) }
                        }
                        if (approvals.size == 1) {
                            approvals.forEach { approval ->
                                ToolApprovalCard(
                                    toolName = approval.toolName,
                                    argumentsPreview = approval.argumentsPreview,
                                    argumentsFull = approval.argumentsFull,
                                    pluginInstallPreview = approval.pluginInstallPreview,
                                    onApprove = { viewModel.approveToolCall(approval.toolCallId) },
                                    onDeny = { reason -> viewModel.denyToolCall(approval.toolCallId, reason) },
                                    onPersistPolicy = { policy ->
                                        viewModel.persistToolPolicy(approval.toolCallId, policy)
                                    },
                                    onAllowThisSession = {
                                        viewModel.allowToolForSession(approval.toolCallId)
                                    },
                                    referenceImageOverride = approval.referenceImageOverride,
                                    onReferenceImageChange = { dataUri ->
                                        viewModel.setToolApprovalReferenceImage(approval.toolCallId, dataUri)
                                    },
                                )
                            }
                        } else if (approvals.size > 1) {
                            PendingApprovalsSummary(
                                approvals = approvals,
                                expanded = approvalsExpanded,
                                onToggleExpanded = { approvalsExpanded = !approvalsExpanded },
                                onApprove = { approval -> viewModel.approveToolCall(approval.toolCallId) },
                                onDeny = { approval, reason -> viewModel.denyToolCall(approval.toolCallId, reason) },
                                onPersistPolicy = { approval, policy ->
                                    viewModel.persistToolPolicy(approval.toolCallId, policy)
                                },
                                onAllowThisSession = { approval ->
                                    viewModel.allowToolForSession(approval.toolCallId)
                                },
                                onReferenceImageChange = { approval, dataUri ->
                                    viewModel.setToolApprovalReferenceImage(approval.toolCallId, dataUri)
                                },
                                countdownPaused = !approvalsExpanded,
                            )
                        }
                        if (runtimeMissing) {
                            RuntimeInstallBanner(
                                onInstall = { RuntimeInstallService.start(context) },
                                onDismiss = {
                                    val messageId = runtimeMissingMessageId
                                    runtimeBannerDismissed = true
                                    if (messageId != null) {
                                        // 「以后再说」必须落库：否则重启后同一条缺失消息又把卡片推回眼前。
                                        runtimeCardScope.launch {
                                            RuntimeInstallCardStore.markDismissed(runtimeAppContext, messageId)
                                        }
                                    }
                                },
                                collapsed = runtimeBannerDismissed || state.isStreaming,
                            )
                        }
                        // v1.97: 计算工具/任务进度 — 优先用活跃 agentPlan,否则用 toolCallHistory
                        val latestPlan = state.agentPlans.values.maxByOrNull { it.createdAt }
                        val activePlan = latestPlan?.takeIf { it.steps.isNotEmpty() && !it.isAllSettled }
                        val toolCallTotal = activePlan?.totalSteps ?: state.toolCallHistory.size
                        val toolCallCompleted =
                            activePlan?.completedSteps
                                ?: state.toolCallHistory.count { it.isSuccess }
                        // B2: 待发送队列条(流式中排队,逐条预览/编辑/删除/单独发送)
                        if (state.sendQueue.isNotEmpty()) {
                            PendingQueueBar(
                                queue = state.sendQueue,
                                onSend = viewModel::sendPendingSend,
                                onEdit = viewModel::editPendingSend,
                                onRemove = viewModel::removePendingSend,
                                onClear = viewModel::clearPendingQueue,
                            )
                        }
                        // v1.0.92: 会话待办条 — AI 通过 todo_write 维护的任务分解进度,有内容时显示
                        SessionTodoBar(sessionId = effectiveChatSessionId(state).orEmpty())
                        // v2.6.10: 过程扁条 —— 运行中才出现，只回答「此刻在干什么」。
                        // 有它之后，消息流里的过程卡就不必再抢大块空间。
                        // 子任务会跨轮次持续存在，所以它自己就是一个显示理由，不必等流式。
                        val subagentActivity = remember(
                            state.activeSubagentThreads,
                            state.pendingSubagentTasks,
                        ) {
                            io.zer0.muse.ui.chat.SubagentActivity(
                                threads = state.activeSubagentThreads,
                                pending = state.pendingSubagentTasks,
                            )
                        }
                        if (state.isStreaming || !subagentActivity.isEmpty) {
                            io.zer0.muse.ui.chat.ActiveProcessBar(
                                records = state.toolCallHistory,
                                progressMessage = state.toolProgressMessage,
                                subagent = subagentActivity,
                                onExpand = { showProcessSheet = true },
                            )
                        }
                        if (showProcessSheet) {
                            io.zer0.muse.ui.chat.ActiveProcessSheet(
                                records = state.toolCallHistory,
                                subagent = subagentActivity,
                                onCancelSubagent = { taskId -> viewModel.cancelSubagentTask(taskId) },
                                onDismiss = { showProcessSheet = false },
                            )
                        }
                        // 只让输入岛占用底部系统安全区,避免整块 bottomBar 被 inset 撑成白色遮罩。
                        // 幽灵层挂在独立窗口上，声明位置不影响它的绘制位置。
                        SendFlightWindow(flight = sendFlight) { sendFlight = null }
                        Box(
                            Modifier
                                .fillMaxWidth()
                                .museBottomBarInsets()
                                .onGloballyPositioned { inputWindowBoundsRef.value = it.boundsInWindow() },
                        ) {
                            // I3: 输入区独立错误边界,输入渲染数据构建失败只降级输入条
                            RegionErrorBoundary(
                                regionName = "input",
                                data = { state.sendQueue },
                            ) {
                                ChatInputScope(viewModel) { currentInput ->
                                    Column {
                                        io.zer0.muse.ui.plugin.PluginCommandSuggestionStrip(
                                            host = pluginCommandHost,
                                            text = currentInput,
                                            onPick = { entry -> viewModel.updateInput("/" + entry.name + " ") },
                                        )
                                        RichInputBar(
                                            // v1.0.20 (Task 3): input/isStreaming 读派生值,避免其他字段变化触发 bottomBar 重组
                                            text = currentInput,
                                            assistantName = state.currentAssistant?.name?.takeIf { it.isNotBlank() } ?: "Muse",
                                            isStreaming = isStreaming,
                                            isWaitingFirstToken = isWaitingFirstToken,
                                            isDrawMode = state.isDrawMode,
                                            isWebSearchEnabled = state.webSearchEnabled,
                                            isDeepThinkingEnabled = state.deepThinkingEnabled,
                                            // v1.0.47 P5-6: 深度思考级别胶囊(激活时显示,点击循环)
                                            deepThinkingLevel = state.deepThinkingLevel,
                                            onCycleDeepThinkingLevel = viewModel::cycleDeepThinkingLevel,
                                            imageGenParams = state.imageGenParams,
                                            onImageGenParamsChange = viewModel::updateImageGenParams,
                                            // v1.0.75 fix: 格式工具条已移除,不再传 formatEnabled
                                            showExpandButton = state.chatPreferences.showExpandButton,
                                            glassActive = glassActive,
                                            glassConfig = glassConfig,
                                            onOpenMediaStudio = onOpenMediaStudio,
                                            onTextChanged = viewModel::updateInput,
                                            // v1.0.47 P5: 硬件键盘上/下箭头遍历输入历史
                                            onNavigateInputHistory = viewModel::navigateInputHistory,
                                            // v1.97: 斜杠命令拦截 — / 开头的输入走 executeSlashCommand,不发送给 LLM
                                            onSend = {
                                                // 从 ViewModel 读取点击瞬间的值,不依赖 Composable 闭包可能捕获的旧快照。
                                                val text = viewModel.state.value.input
                                                // 首条消息才飞：后面每条都飞会变成噪音，
                                                // 而第一句恰好是「对话开始」这件事本身。
                                                val isFirstMessage = viewModel.messages.value.none { it.role == MessageRole.USER }
                                                // 插件命令也走"不发给模型"的分支，动画同理跳过
                                                val isCommandLike = SlashCommand.isSlashCommand(text) ||
                                                    io.zer0.muse.ui.plugin.shouldQueryPluginCommands(text)
                                                if (isFirstMessage && !isCommandLike) {
                                                    sendFlight = computeSendFlight(
                                                        text = text,
                                                        input = inputWindowBoundsRef.value ?: Rect.Zero,
                                                        list = listWindowBoundsRef.value ?: Rect.Zero,
                                                    )
                                                }
                                                if (SlashCommand.isSlashCommand(text)) {
                                                    viewModel.executeSlashCommand(text)
                                                } else {
                                                    pluginCommandScope.launch {
                                                        // 只有真的命中插件命令才拦截；否则按普通消息发送
                                                        if (!pluginCommandHost.handle(text)) {
                                                            viewModel.send()
                                                            focusManager.clearFocus()
                                                        }
                                                    }
                                                }
                                            },
                                            onStop = viewModel::stop,
                                            onInterject = viewModel::interject,
                                            onEnqueuePending = viewModel::enqueuePendingSend,
                                            replyingTo =
                                            state.replyingTo?.let { r ->
                                                // v1.0.72 fix: 引用块用最新消息对象 — 流式消息内容实时更新,
                                                // 引用时捕获的旧对象可能 content 为空(第一条消息引用 UI 为空的根因)
                                                messages.find { it.id == r.id } ?: r
                                            },
                                            onClearReply = { viewModel.setReplyingTo(null) },
                                            replyQuoteOverride = state.replyQuoteOverride,
                                            onEditReply = { viewModel.setReplyQuoteOverride(it) },
                                            onPickDocument = {
                                                runCatching {
                                                    documentLauncher.launch(
                                                        // v2.6.13: 附件已改为「原件落工作区」，不再本地解压/解析，
                                                        // 所以选择器不再限定文档类 MIME —— 压缩包、代码、数据文件
                                                        // 一律可以原样存入工作区，由模型按需读取。
                                                        arrayOf(
                                                            "*/*",
                                                            "text/*",
                                                            "application/pdf",
                                                            "application/zip",
                                                            "application/x-zip-compressed",
                                                            "application/octet-stream",
                                                            "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
                                                            "application/msword",
                                                            "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                                                            "application/vnd.ms-excel",
                                                            "application/vnd.openxmlformats-officedocument.presentationml.presentation",
                                                            "application/epub+zip",
                                                        ),
                                                    )
                                                }.onFailure {
                                                    viewModel.reportError(
                                                        context.getString(R.string.chat_err_open_file_picker, it.message),
                                                    )
                                                }
                                            },
                                            onToggleDrawMode = viewModel::toggleDrawMode,
                                            onToggleWebSearch = viewModel::toggleWebSearch,
                                            onToggleDeepThinking = viewModel::toggleDeepThinking,
                                            // v1.24: Agent 模式在加号工具栏显示"重启上下文",普通会话不显示
                                            showRestartContext = isAgentMode,
                                            onRestartContext = viewModel::restartContext,
                                            // v1.25: 委托给助手入口
                                            assistants = state.assistants,
                                            onDelegateToAssistant = { sheetState.showDelegateSheet = DelegateSheetMode.Input },
                                            // v0.29 P1-6: 知识库 @mention 文档选择 sheet
                                            onPickKnowledge = { sheetState.showKnowledgeSheet = true },
                                            onOpenPromptTemplates = { sheetState.showPromptTemplateSheet = true },
                                            // 加号菜单 → 技能入口
                                            onOpenSkills = onOpenSkills,
                                            // v0.31: 回车键发送开关传给 InputBar
                                            enterToSend = state.chatPreferences.enterToSend,
                                            // Phase 8.5:快捷消息
                                            quickMessages = state.quickMessages,
                                            // Phase 8.6: 多模态图片输入
                                            pendingImages = state.pendingImages,
                                            onPickImage = { asOcr -> pickVisualMedia(asOcr, true) },
                                            // v0.53: 工具菜单中最近相册图片点击直接加入待发送
                                            onPickGalleryImage = { uri ->
                                                viewModel.pickImage(uri, context, asOcr = false)
                                            },
                                            onRemovePendingImage = viewModel::removePendingImage,
                                            // v1.136 T10: 待发送文档芯片
                                            pendingDocuments = state.pendingDocuments,
                                            onRemovePendingDocument = viewModel::removePendingDocument,
                                            onInsertQuickMessage = { qm ->
                                                // Phase 8.5 修复: clipboard 读取切到 IO 线程,避免主线程 IPC ANR
                                                ioScope.launch {
                                                    val clipboard =
                                                        withContext(Dispatchers.IO) {
                                                            runCatching {
                                                                val cm =
                                                                    context.getSystemService(android.content.Context.CLIPBOARD_SERVICE)
                                                                        as android.content.ClipboardManager
                                                                cm.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString() ?: ""
                                                            }.getOrDefault("")
                                                        }
                                                    viewModel.insertQuickMessage(qm, clipboard)
                                                }
                                            },
                                            // Phase 9.3 (M2): ASR 录音
                                            // v1.49: 移除 Vosk 后,两条路径:
                                            //  - API 模式(有 apiKey):长按录音 + 松开识别 + 上滑取消
                                            //  - SYSTEM 模式(无 apiKey):长按麦克风松开后弹系统语音识别 Intent
                                            isRecording = state.asrState.isRecording || systemRecording,
                                            asrStatus = state.asrState.status,
                                            asrErrorMessage = state.asrState.errorMessage,
                                            recordingAmplitudes = state.asrState.amplitudes,
                                            onStartRecording = startRecording@{
                                                if (systemSpeechInFlight) return@startRecording false
                                                if (viewModel.shouldUseApiRecording()) {
                                                    // API 路径:先检查 RECORD_AUDIO 权限,未授权则申请
                                                    val granted =
                                                        ContextCompat.checkSelfPermission(
                                                            context, Manifest.permission.RECORD_AUDIO,
                                                        ) == PackageManager.PERMISSION_GRANTED
                                                    if (granted) {
                                                        // 用真实返回值决定是否进入「录音中」：
                                                        // 起不来时给出原因，而不是让界面假装在录。
                                                        val ok = viewModel.startStreamingAsr()
                                                        if (!ok) {
                                                            val err = viewModel.state.value.asrState.errorMessage
                                                                ?.takeIf { it.isNotBlank() }
                                                                ?: context.getString(R.string.chat_voice_not_ready)
                                                            MuseToast.show(err)
                                                        }
                                                        ok
                                                    } else {
                                                        micPermissionLauncher.launchSafely(
                                                            Manifest.permission.RECORD_AUDIO,
                                                            context,
                                                        )
                                                        // U-17: 权限缺失时给出明确反馈,避免长按静默无响应
                                                        MuseToast.show(context.getString(R.string.chat_err_mic_permission))
                                                        false
                                                    }
                                                } else {
                                                    // SYSTEM 路径:检查系统语音识别服务是否可用,可用则长按松开后弹 Intent
                                                    if (!SpeechInput.isAvailable(context)) {
                                                        Logger.w("ChatScreen", "系统语音服务不可用")
                                                        // U-17: 服务未就绪单独提示,与"权限缺失"区分
                                                        MuseToast.show(context.getString(R.string.chat_voice_not_ready))
                                                        false
                                                    } else {
                                                        systemSpeechTarget = viewModel.composerRecipient() ?: return@startRecording false
                                                        systemRecording = true
                                                        true
                                                    }
                                                }
                                            },
                                            onStopRecording = {
                                                if (!systemRecording) {
                                                    viewModel.stopStreamingAsr()
                                                } else {
                                                    systemRecording = false
                                                    // v1.95: 仅首次使用提示,后续直接调起系统 Intent
                                                    ioScope.launch {
                                                        val shown = settings.asrTipShownFlow.first()
                                                        if (!shown) {
                                                            sheetState.asrTipDialogShown = true
                                                            settings.saveAsrTipShown(true)
                                                        } else {
                                                            launchSystemSpeech()
                                                        }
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
                                                // SYSTEM 路径无取消概念(尚未 launch Intent)
                                            },
                                            // 输入栏语音入口是否可用：判据集中在 isAsrInputAvailable，
                                            // 与录音协调器共用一份，避免「键在但按下去没反应」。
                                            // 本地引擎看模型文件是否就绪，云端引擎看 apiKey。
                                            showMic = io.zer0.muse.asr.isAsrInputAvailable(
                                                provider = state.asrConfig.provider,
                                                apiKey = state.asrConfig.apiKey,
                                                localModelReady = localModelReady,
                                                // SYSTEM 引擎没有 apiKey，「可用」等于设备上有没有识别器。
                                                // 不传这一项会让选了系统识别的用户彻底看不到麦克风。
                                                systemRecognizerAvailable = systemRecognizerAvailable,
                                            ),
                                            // v1.97: 工具/任务进度 pill(优先用 plan 进度,否则用 toolCallHistory)
                                            toolCallCompleted = toolCallCompleted,
                                            toolCallTotal = toolCallTotal,
                                            onShowToolCalls = { sheetState.showToolCallSheet = true },
                                            // v2.6.7: 不再向输入栏传草稿标记（UI 不留痕迹）
                                            // Entering a conversation must not open the keyboard.
                                            // The input still focuses normally when the user taps it.
                                            autoFocus = false,
                                            // v1.0.47 P5-3: Token 估算(默认关闭,设置页开启后输入栏底部显示 Token 统计条)
                                            tokenEstimateEnabled = state.tokenEstimateEnabled,
                                            historyTokens = state.contextTokenCount,
                                            contextWindow = state.contextMaxTokens,
                                            // v1.0.47 P5-2: 长文本粘贴转文件(默认开启,粘贴超阈值文本时提示转为附件)
                                            pasteAsFileEnabled = state.pasteAsFileEnabled,
                                            pasteAsFileThreshold = state.pasteAsFileThreshold,
                                            onAddPastedTextAsDocument = viewModel::addPastedTextAsDocument,
                                        )
                                    }
                                }
                            } // I3: 输入区错误边界收尾
                        }
                    }
                },
                // 背景图/渐变都由外层 Box 绘制; Scaffold 必须透明,否则默认 background 会把渐变盖住。
                containerColor =
                if (chatBackground.isNullOrBlank() && chatGradient == null) {
                    MaterialTheme.colorScheme.background
                } else {
                    androidx.compose.ui.graphics.Color.Transparent
                },
            ) { innerPadding ->
                val scrollToBottomScope = rememberCoroutineScope()
                // P2-13: 桌面端快捷键拦截 — Ctrl+Shift+C 复制最后一条 AI 回复
                // Enter/Shift+Enter 由 InputBar 自身处理(已在 v0.31 实现 enterToSend 逻辑),
                // 此处不重复拦截,避免破坏既有用户设置("回车发送" / "Shift+回车发送")。
                val copyLastReplyClipboardScope = rememberCoroutineScope()
                val copyLastReply: () -> Unit = {
                    val lastAssistant =
                        messages.lastOrNull {
                            it.role == MessageRole.ASSISTANT && it.content.isNotBlank()
                        }
                    if (lastAssistant != null) {
                        copyLastReplyClipboardScope.launch {
                            val clipboard =
                                withContext(Dispatchers.IO) {
                                    context.getSystemService(android.content.Context.CLIPBOARD_SERVICE)
                                        as android.content.ClipboardManager
                                }
                            clipboard.setPrimaryClip(
                                android.content.ClipData.newPlainText(
                                    context.getString(R.string.app_name),
                                    // v2.6.8: 复制走导出出口，卡片状态尾巴不上剪贴板。
                                    InternalMarkupSanitizer.exportContent(lastAssistant.content),
                                ),
                            )
                            MuseToast.show(copiedToastText)
                        }
                    }
                    // 无 AI 回复时静默不操作(避免引入未本地化的 toast 字符串)
                }
                // v1.0.72: 顶部悬浮岛高度 — 提示/横幅 overlay 让位,避免被三岛遮挡
                val topInset = innerPadding.calculateTopPadding()
                // fix(消息地图遮挡): 长会话时右侧为导航条预留空间。列表与导航条共用同一判据,
                // 避免"列表不让位但导航条已出现"(按钮被挡)或反之(右侧莫名留白)。
                val showMessageMap = messages.size >= MESSAGE_MAP_MIN_MESSAGES && visibleMessages.isNotEmpty()

                // v2.7: 过程动画改为消息流末尾的常驻浮层 —— 原先它是列表 item，滚出视口就被回收。

                val processIndicatorVisible =

                    state.isOcrProcessing ||

                        (isStreaming && isWaitingFirstToken) ||

                        state.toolProgressMessage != null

                val processIndicatorText =

                    when {
                        state.toolProgressMessage != null -> state.toolProgressMessage

                        visionProgress?.isActive == true ->

                            stringResource(R.string.chat_analyzing_image, visionProgress.index, visionProgress.total)

                        state.isOcrProcessing -> stringResource(R.string.ocr_processing_hint)

                        else -> null
                    }
                Box(
                    modifier =
                    Modifier
                        .fillMaxSize()
                        // v1.0.72 fix: 去掉 top/bottom 外层 padding — 悬浮控件延伸到系统栏边界。
                        // 消息列表自身在 contentPadding 中避让输入栏,右侧导航条不再提前结束。
                        // P2-13: 桌面端快捷键 — Ctrl+Shift+C 复制最后一条 AI 回复
                        // 仅在物理键盘 + Expanded 窗口下生效,避免与软键盘 IME Action 冲突
                        .onKeyEvent { event ->
                            if (!desktopShortcutsEnabled) return@onKeyEvent false
                            if (event.type != KeyEventType.KeyDown) return@onKeyEvent false
                            if (event.key == DesktopShortcuts.COPY_LAST_REPLY &&
                                event.isCtrlPressed && event.isShiftPressed
                            ) {
                                copyLastReply()
                                true
                            } else {
                                false
                            }
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    // B7-01: 多选操作条
                    if (state.selectionMode) {
                        // A4: 选中消息文本 — 批量复制/导出共用同一格式
                        val selectedText =
                            visibleMessages
                                .filter { it.id.toString() in state.selectedMessageIds }
                                .joinToString("\n\n") {
                                    // v2.6.8: 批量复制同样走导出出口。
                                    "${it.role}: ${InternalMarkupSanitizer.exportContent(it.content)}"
                                }
                        ChatSelectionBar(
                            count = state.selectedMessageIds.size,
                            onSelectAll = { viewModel.selectAllMessages(visibleMessages.map { it.id.toString() }) },
                            onCopy = {
                                if (selectedText.isNotBlank()) {
                                    val cm =
                                        context.getSystemService(android.content.Context.CLIPBOARD_SERVICE)
                                            as android.content.ClipboardManager
                                    cm.setPrimaryClip(android.content.ClipData.newPlainText("muse-selected", selectedText))
                                }
                            },
                            // 审计修复 (8.5): 删除前弹确认 — 原实现直删,误触即丢整段对话不可恢复
                            onDelete = { showDeleteConfirm = true },
                            onExport = {
                                if (selectedText.isNotBlank()) {
                                    val sendIntent =
                                        android.content.Intent(android.content.Intent.ACTION_SEND).apply {
                                            type = "text/plain"
                                            putExtra(android.content.Intent.EXTRA_TEXT, selectedText)
                                        }
                                    ShareIntentHelper.startChooserSafely(context, sendIntent)
                                }
                            },
                            onExit = { viewModel.setSelectionMode(false) },
                            // v2.6.9（用户反馈）: 多选批量收藏
                            onFavorite = { viewModel.favoriteSelectedMessages() },
                            modifier =
                            Modifier
                                .align(Alignment.TopCenter)
                                // v1.0.72: 让位悬浮三岛(不遮挡)
                                .padding(top = topInset)
                                .fillMaxWidth()
                                .padding(horizontal = MusePaddings.screen, vertical = MusePaddings.contentGap)
                                .zIndex(10f),
                        )
                        // 审计修复 (8.5): 多选删除确认对话框
                        if (showDeleteConfirm) {
                            MuseDialog(
                                onDismissRequest = { showDeleteConfirm = false },
                                title = stringResource(R.string.chat_delete_selected_title),
                                content = {
                                    Text(stringResource(R.string.chat_delete_selected_message, state.selectedMessageIds.size))
                                },
                                confirmText = stringResource(R.string.common_delete),
                                destructive = true,
                                onConfirm = {
                                    showDeleteConfirm = false
                                    viewModel.deleteSelectedMessages()
                                },
                            )
                        }
                    }
                    // Phase 3 3E: 定时消息横幅
                    io.zer0.muse.ui.chat.ScheduledMessageBanner(
                        pendingMessages = pendingMessages,
                        onCancel = { msgId ->
                            pendingScope.launch { pendingMessageManager.cancelMessage(msgId) }
                        },
                    )
                    // v2.6.7: 工具执行被全局暂停时的可见提示。
                    // 此前只在设置页有开关，聊天里只能看到每个工具都「已暂停、0ms」，
                    // 极易误判成“联网/工具坏了”。这里把事情说清，并给一键恢复。
                    if (state.chatPreferences.pauseToolExecution) {
                        ToolPausedBanner(onResume = { viewModel.resumeToolExecution() })
                    }
                    // 空状态与消息列表 Crossfade 过渡,避免硬切换
                    // v1.0.4 (P3-4): 用 visibleMessages 判空,性能模式下 visibleMessages 反映实际渲染状态
                    // v1.0.48: 修复 Agent Tab 进入时闪烁空状态 — HorizontalPager 动画期间目标页已 compose
                    //   但 setAgentMode 尚未执行(settledPage 触发),此时 visibleMessages=emptyList() 会闪现
                    //   "今天想聊点什么"引导。新增 loading 中间态:isAgentMode && !state.isAgentMode 期间
                    //   显示 loading 而非空状态,等 ViewModel 切换完成后再渲染消息或真正的空状态。
                    val isAgentTabLoading = isAgentMode && !state.isAgentMode
                    val chatScreenState =
                        when {
                            isAgentTabLoading -> 2 // Agent Tab 加载中
                            visibleMessages.isEmpty() -> 1 // 真正空会话
                            else -> 0 // 有消息
                        }
                    Crossfade(
                        targetState = chatScreenState,
                        animationSpec = MuseMotion.tween(MuseAnimation.NORMAL_MS),
                        label = "chatState",
                        modifier = Modifier.fillMaxSize(),
                    ) { screenState ->
                        // v1.0.72: 当前会话"不参考记忆"标志(空白引导页开关用)
                        val currentSessionIgnoreMemory =
                            remember(state.sessions, state.currentSessionId, state.agentSessionId) {
                                val sid = if (state.isAgentMode) state.agentSessionId else state.currentSessionId
                                state.sessions.firstOrNull { it.id == sid }?.ignoreMemory ?: false
                            }
                        if (screenState == 2) {
                            // Agent Tab 加载中 — 显示 loading,不闪空状态引导
                            Box(
                                modifier = Modifier.fillMaxSize(),
                                contentAlignment = Alignment.Center,
                            ) {
                                MuseLoadingState()
                            }
                        } else if (screenState == 1) {
                            // 空状态引导 — 居中轻量提示 + 建议 prompt 胶囊(不遮罩,点击填入输入框)
                            // 底部补一份输入区高度：本容器是全屏，输入岛与键盘占了下方一截，
                            // 若按整屏居中，引导语会贴在输入框上沿，看起来像被挤出来。
                            Box(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .padding(
                                        bottom = innerPadding.calculateBottomPadding() +
                                            MusePaddings.inputIslandBottomGap +
                                            MusePaddings.listBottomClearance,
                                    ),
                                contentAlignment = Alignment.Center,
                            ) {
                                EmptyChatGuide(
                                    assistant = state.currentAssistant,
                                    onOpenAssistants = onOpenAssistants,
                                    // v1.0.72: 此条对话不参考记忆
                                    ignoreMemory = currentSessionIgnoreMemory,
                                    onToggleIgnoreMemory = { ignore ->
                                        viewModel.setSessionIgnoreMemory(ignore)
                                    },
                                    modifier = Modifier.padding(horizontal = MusePaddings.largeGap),
                                )
                            }
                        } else {
                            // Phase 8.10: 音量键滚动
                            // 拦截 VOLUME_UP/DOWN → listState.scrollBy,长聊天阅读体验提升
                            val volumeScrollScope = rememberCoroutineScope()
                            // H-S6: latestPlan 在 LazyColumn 外缓存(remember 不能在 LazyListScope 内调用)
                            val latestPlan =
                                remember(state.agentPlans) {
                                    state.agentPlans.values.maxByOrNull { it.createdAt }
                                }
                            // v1.137: 构建 messageId → plan 映射,让每条助手消息能找到关联自己的计划卡。
                            // 计划卡固定在创建它的消息上随消息滚动,不再"跳"到最后一条助手消息。
                            val plansByMessageId =
                                remember(state.agentPlans) {
                                    state.agentPlans.values
                                        // P3-4（审计报告）: 用 mapNotNull 代替 filter + !!，
                                        // 避免后续重构时 !! 变成 NPE。
                                        .mapNotNull { plan -> plan.messageId?.let { it to plan } }
                                        .toMap()
                                }
                            val visibleMessageIds =
                                remember(visibleMessages) {
                                    visibleMessages.mapTo(mutableSetOf()) { it.id.toString() }
                                }
                            // v1.0.92 性能: 消息 → 变体分支信息 索引一次性构建 —
                            // 旧实现每条消息在 item 内调用 branchInfoFor(整树遍历),列表总开销 O(n²),
                            // 流式期间每帧重算,是长会话卡顿的主要来源之一。
                            val branchInfoByMessageId =
                                remember(conversationTree) {
                                    conversationTree.buildBranchInfoIndex()
                                }
                            // v1.0.92: 最后一条用户消息 id 预计算(供 item 内 O(1) 判断)
                            val lastUserId = visibleMessages.lastOrNull { it.role == MessageRole.USER }?.id
                            // M-UI3: 将最新计划卡关联到最近一条助手消息,随消息一起滚动
                            val lastAssistantId = visibleMessages.lastOrNull { it.role == MessageRole.ASSISTANT }?.id
                            // v2.x 性能: 图片作品条的提示词在列表外一次算完。
                            // 旧实现是每个可见 item 各自向前扫一遍，流式期间合计 O(n²)，
                            // 且同一份工具参数每帧重新解析 JSON。key 仍然依赖 visibleMessages，
                            // 但那只是每轮一次 O(n)。
                            val imageGenPrompts =
                                remember(visibleMessages) {
                                    imageGenPromptsByMessage(visibleMessages)
                                }
                            val messagesById = chatWindow.byId
                            fun groupingRole(role: io.zer0.ai.core.MessageRole) = if (role == io.zer0.ai.core.MessageRole.TOOL) {
                                io.zer0.ai.core.MessageRole.ASSISTANT
                            } else {
                                role
                            }
                            val visibleMessagesKey =
                                remember(visibleMessages) {
                                    visibleMessages.joinToString("\u001f") { it.id.toString() }
                                }
                            val artifactsByMessage by produceState(
                                initialValue = emptyMap<String, List<ArtifactEntity>>(),
                                visibleMessagesKey,
                            ) {
                                if (visibleMessages.isEmpty()) {
                                    value = emptyMap<String, List<ArtifactEntity>>()
                                } else {
                                    viewModel.observeArtifactsByMessages(visibleMessages.map { it.id.toString() })
                                        .collect { artifacts: List<ArtifactEntity> ->
                                            value = artifacts.groupBy { it.messageId }
                                        }
                                }
                            }
                            // I3: 聊天区独立错误边界,消息列表渲染数据构建失败只降级该区域
                            RegionErrorBoundary(
                                regionName = "chat",
                                data = { visibleMessages },
                            ) {
                                // P2-1: Box 包裹消息列表,Expanded 模式下居中限宽 720dp
                                Box(
                                    modifier = Modifier.fillMaxSize(),
                                    contentAlignment = Alignment.TopCenter,
                                ) {
                                    // B6-02: 全屏情绪皮肤(在消息列表背后)
                                    MoodSkinOverlay(visibleMessages.lastOrNull { it.role == MessageRole.ASSISTANT }?.moodSkin)
                                    // 插件槽位（ui.slot）：放在消息列表**上方**，不参与消息滚动。
                                    // 只渲染拿到 ui.slot 授权的插件；没有内容时这个调用不占任何空间。
                                    io.zer0.muse.ui.plugin.PluginSlotHost(slot = io.zer0.muse.data.plugin.PluginSlot.Id.CHAT_TOP)

                                    LazyColumn(
                                        state = listState,
                                        modifier =
                                        Modifier
                                            .fillMaxSize()
                                            // 列表窗口矩形：发送飞行用它推算气泡落点
                                            .onGloballyPositioned { listWindowBoundsRef.value = it.boundsInWindow() }
                                            // v2.5.0: 全局玻璃源已移至 MainActivity(NavGraph 外层),本页不再重复标记
                                            .then(
                                                if (widthClass == WindowWidthClass.Expanded) {
                                                    Modifier.widthIn(max = 720.dp)
                                                } else {
                                                    Modifier
                                                },
                                            )
                                            // v0.31: 音量键滚动受 chatPrefs.volumeKeyScroll 开关控制
                                            .then(
                                                if (state.chatPreferences.volumeKeyScroll) {
                                                    Modifier.onVolumeKeyEvent { direction ->
                                                        volumeScrollScope.launch {
                                                            listState.scrollBy(direction * VOLUME_SCROLL_DISTANCE_PX)
                                                        }
                                                    }
                                                } else {
                                                    Modifier
                                                },
                                            ),
                                        // v1.0.92: 消息间距不再用 spacedBy —— 它按 item 数量计间距,而操作组卡
                                        // 会把组内其余消息渲染为空 item(保持消息索引不变),每个空 item 仍贡献
                                        // 一份 messageGap,工具调用一多就叠出大段幽灵空白(用户实测:22 个操作
                                        // 叠出大半屏空白)。改为普通 item 自身用底部 padding 承担 messageGap:
                                        // 空 item 零尺寸零间距,视觉间距与原版一致(列表最后一项底部会多一份
                                        // messageGap 的空隙,属可接受差异)。
                                        // v1.0.72: 顶部让位给悬浮三岛;底部避让输入栏。
                                        // 外层 Box 保持全高,让右侧消息地图延伸到输入栏上缘。
                                        // fix(消息地图遮挡): 长会话时右侧为导航条预留 [MESSAGE_MAP_RESERVED_WIDTH];
                                        // 消息内容与底部动作行都在预留区内终止,与导航条热区不再重叠,
                                        // 最右侧的复制/重新生成按钮可以正常点击。
                                        contentPadding =
                                        PaddingValues(
                                            top = innerPadding.calculateTopPadding(),
                                            // 底部除 Scaffold 量到的 bottomBar 高度外，再补一份
                                            // 输入岛自身的高度余量：输入岛是浮层，Scaffold 量到的
                                            // 高度不含它凸出/抬高的部分，最后一条消息会被压住。
                                            bottom =
                                            innerPadding.calculateBottomPadding() +
                                                MusePaddings.inputIslandBottomGap +
                                                MusePaddings.inputIslandVertical * 2,
                                            end = if (showMessageMap) MESSAGE_MAP_RESERVED_WIDTH else 0.dp,
                                        ),
                                    ) {
                                        // v1.0.47 P6: Agent Mode 提示卡片 — 会话锁定/弱工具降级/Agent Mode 提示。
                                        // v1.0.54: 去掉"Agent 模式已锁定会话"提示(用户反馈不需要),仅保留降级/提示。
                                        val showAgentHint =
                                            !state.weakToolHint.isNullOrEmpty() ||
                                                !state.agentModeHint.isNullOrEmpty()
                                        if (showAgentHint) {
                                            item(key = "agent_mode_hint") {
                                                Box(Modifier.padding(bottom = MusePaddings.messageGap)) {
                                                    AgentModeHintCard(
                                                        isSessionLocked = false,
                                                        weakToolHint = state.weakToolHint,
                                                        agentModeHint = state.agentModeHint,
                                                        onDismissWeakToolHint = viewModel::dismissWeakToolHint,
                                                        onDismissAgentModeHint = viewModel::dismissAgentModeHint,
                                                    )
                                                }
                                            }
                                        }
                                        // v2.6.9（用户反馈）: 历史加载入口的可发现性修复。
                                        //
                                        // 旧实现只在 isLoadingMore=true 时显示 shimmer 占位，
                                        // 也就是说用户只有“已经能触发加载”的那一刻才看得到东西；
                                        // 看完这段历史后，顶部什么也没有，用户不知道还能不能往上翻。
                                        // 反馈原话：“翻页的小标志有的有有的没有，想看之前的消息看不了”。
                                        //
                                        // 现在拆成三种状态：
                                        //   正在加载 → shimmer 占位
                                        //   还有更早历史 → 可点击的“加载更早消息”入口
                                        //   已到底 / 无需加载 → 不显示
                                        if (state.isLoadingMore) {
                                            item(key = "load_more") {
                                                Box(Modifier.padding(bottom = MusePaddings.messageGap)) {
                                                    HistoryLoadMorePlaceholder()
                                                }
                                            }
                                        } else if (state.hasMoreHistory) {
                                            item(key = "load_more_entry") {
                                                Box(Modifier.padding(bottom = MusePaddings.messageGap)) {
                                                    HistoryLoadMoreEntry(
                                                        onClick = { viewModel.loadMoreHistory() },
                                                    )
                                                }
                                            }
                                        }
                                        // F-4: /pin 置顶消息横幅(内存态,切换会话后由 switchSession 清空)
                                        state.pinnedMessageContent?.let { pinned ->
                                            item(key = "pinned_message_top") {
                                                Box(Modifier.padding(bottom = MusePaddings.messageGap)) {
                                                    PinnedMessageBanner(
                                                        content = pinned,
                                                        onDismiss = viewModel::clearPinnedMessage,
                                                    )
                                                }
                                            }
                                        }
                                        // 当前正在跑的助手侧末条 id：只有这一条所属的过程组算「活组」，
                                        // 历史组一律不显示运行中那一排。在列表外算一次，
                                        // 放到 item 里会变成每条消息各扫一遍列表。
                                        val activeAssistantLastId =
                                            if (isStreaming) {
                                                visibleMessages.lastOrNull {
                                                    it.role != MessageRole.USER
                                                }?.id
                                            } else {
                                                null
                                            }
                                        itemsIndexed(
                                            // v1.0.4 (P3-4): 性能模式下渲染 visibleMessages(最近 N 条);
                                            // 非性能模式下 visibleMessages == messages,行为不变。
                                            renderRows,
                                            key = { _, row -> row.key },
                                            // v1.100: contentType 让 LazyColumn 复用同类型 item 的 measure cache。
                                            // 投影后 Header/Body/Footer 是不同 composable，必须分开复用桶；
                                            // 只有真正相同的行种类才共享测量缓存。
                                            contentType = { _, row ->
                                                when (row.kind) {
                                                    ChatMessageRenderRowKind.Header ->
                                                        "header:${row.message?.role?.name.orEmpty()}"
                                                    ChatMessageRenderRowKind.Body -> "body"
                                                    ChatMessageRenderRowKind.Footer ->
                                                        "footer:${row.message?.role?.name.orEmpty()}"
                                                    ChatMessageRenderRowKind.Complete ->
                                                        "complete:${row.message?.role?.name.orEmpty()}"
                                                }
                                            },
                                        ) { rowIndex, row ->
                                            val msg = row.message ?: return@itemsIndexed
                                            if (row.kind == ChatMessageRenderRowKind.Body) {
                                                ChatRenderContinuationRow(
                                                    row = row,
                                                    chatPreferences = state.chatPreferences,
                                                    highlightText =
                                                    if (msg.id.toString() == state.highlightedMessageId) {
                                                        state.searchHighlightQuery
                                                    } else {
                                                        null
                                                    },
                                                    onHtmlPreview = onHtmlPreview,
                                                    onCardAction = remember(msg.id, handleCardAction) {
                                                        { action: CardAction ->
                                                            handleCardAction(msg.id.toString(), action)
                                                        }
                                                    },
                                                )
                                                return@itemsIndexed
                                            }
                                            if (row.kind == ChatMessageRenderRowKind.Header) {
                                                val index = row.messageIndex
                                                val prevMsg = visibleMessages.getOrNull(index - 1)
                                                val showDateSeparator =
                                                    prevMsg != null &&
                                                        !isSameDay(prevMsg.createdAt, msg.createdAt)
                                                val showContextDivider =
                                                    boundaryIdForRender != null &&
                                                        msg.id.toString() == boundaryIdForRender
                                                val showAvatar =
                                                    prevMsg == null ||
                                                        groupingRole(prevMsg.role) != groupingRole(msg.role) ||
                                                        (
                                                            msg.role == io.zer0.ai.core.MessageRole.USER &&
                                                                (msg.createdAt - prevMsg.createdAt) > MESSAGE_GROUP_INTERVAL_MS
                                                            )
                                                MessageBubbleHeader(
                                                    message = msg,
                                                    showAvatar = showAvatar,
                                                    showTimestamp = showAvatar,
                                                    chatPreferences = state.chatPreferences,
                                                    assistant = state.currentAssistant,
                                                    showDateSeparator = showDateSeparator,
                                                    showContextDivider = showContextDivider,
                                                    contextCheckpointTotalCovered = state.contextCheckpointTotalCovered,
                                                    contextDividerExpanded = contextDividerExpanded,
                                                    onToggleContextDivider = remember {
                                                        { contextDividerExpanded = !contextDividerExpanded }
                                                    },
                                                    modifier = Modifier.padding(bottom = MusePaddings.messageGap),
                                                )
                                                return@itemsIndexed
                                            }
                                            val index = row.messageIndex
                                            // 操作组聚合:组首条渲染组卡,组内其余条不渲染(视觉上被前一条吸收)。
                                            val groupedRun = if (showToolCallDetails) groupedRuns[msg.id.toString()] else null
                                            if (groupedRun != null) {
                                                if (groupedRun.msgs.first().id == msg.id) {
                                                    val isGroupActive = groupedRun.msgs.any {
                                                        it.id == activeAssistantLastId
                                                    }
                                                    ToolRunCard(
                                                        msgs = groupedRun.msgs,
                                                        onCardAction = handleCardAction,
                                                        live = ToolRunLiveState(
                                                            isActive = isGroupActive,
                                                            progressMessage = if (isGroupActive) state.toolProgressMessage else null,
                                                            activeMessageId = activeAssistantLastId
                                                                ?.takeIf { isGroupActive }
                                                                ?.toString(),
                                                        ),
                                                        modifier =
                                                        Modifier
                                                            .padding(horizontal = MusePaddings.screen)
                                                            .padding(bottom = MusePaddings.messageGap),
                                                    )
                                                }
                                                return@itemsIndexed
                                            }
                                            // 日期分隔线: 相邻消息跨天时插入细线 + 居中日期文字
                                            // v1.0.4 (P3-4): prevMsg 取自 visibleMessages,与渲染顺序一致
                                            val prevMsg = visibleMessages.getOrNull(index - 1)
                                            val showDateSeparator =
                                                prevMsg != null &&
                                                    !isSameDay(prevMsg.createdAt, msg.createdAt)
                                            // v2.x: 上下文分隔线 —— 画在"已压缩边界"那条消息之前。
                                            // 只用界面锚点渲染，不改动 messages，也就不可能被误落库。
                                            val showContextDivider =
                                                boundaryIdForRender != null && msg.id.toString() == boundaryIdForRender
                                            // 消息项动画、最后一条 assistant 工具与 debug 状态共用可见列表末项判断。
                                            val isLast = msg.id == visibleMessages.lastOrNull()?.id
                                            // 最后一条用户提问：控制 user 消息底部的重roll按钮。
                                            // 即使 AI 报错生成了失败的 assistant 消息，只要这条 user 仍是最后提问，
                                            // 重roll就可用，用户不用删掉重发。
                                            // v1.0.92 性能: lastUserId 预计算,避免 item 内 O(n) 尾扫。
                                            val isLastUserMessage = msg.role == MessageRole.USER && lastUserId == msg.id
                                            // v1.0.53: 当前消息对应的分支组信息(直接来自 ConversationTree)
                                            // v1.0.92 性能: 改为索引查询(旧实现每条消息整树遍历,总开销 O(n²))。
                                            val branchInfo = branchInfoByMessageId[msg.id.toString()]
                                            // 工具执行与展开操作会更新 ChatUiState 的 Map。这里直接读取当前快照；
                                            // 不能用 remember(msg.id) 捕获初始 state,否则新建的任务卡/展开状态
                                            // 不会传进已存在的 LazyColumn item,页面看起来像“工具没有调用”。
                                            val expandedState = state.messageExpandedStates[msg.id.toString()]
                                            val taskCard =
                                                if (showToolCallDetails) state.taskCards[msg.id.toString()] else null
                                            // v1.100: isTranslating/isSpeaking 精确到 msg.id,用 derivedStateOf 收窄
                                            val isTranslating = state.isTranslating && state.translatingMessageId == msg.id
                                            val isSpeaking = state.isSpeaking && state.speakingMessageId == msg.id
                                            val artifacts = artifactsByMessage[msg.id.toString()].orEmpty()
                                            // v0.48: 消息分组 — 上一条同 role 且时间间隔 < 5 分钟 → 压缩头像和时间戳
                                            // v2.0.1: 连续同角色消息(含 assistant 拆出的思考/工具轮)不再重复头像 —
                                            // 一轮回复只显示一个头像(用户反馈"头像出现两个")。
                                            // v2.7: 归组角色 —— 工具轮（TOOL）并入助手侧，一轮回复只保留一个头像。

                                            // 原判断直接用 role 比较，TOOL ≠ ASSISTANT 会让分组链在每个工具轮断开，

                                            // 表现为同一条回复里反复出现头像和名字。

                                            val showAvatar =

                                                prevMsg == null ||

                                                    groupingRole(prevMsg.role) != groupingRole(msg.role) ||

                                                    // v2.7: 间隔规则只对用户侧生效 —— 助手一轮里工具跑很久仍是同一轮，

                                                    // 不该因为超过 5 分钟就重画头像。

                                                    (
                                                        msg.role == io.zer0.ai.core.MessageRole.USER &&

                                                            (msg.createdAt - prevMsg.createdAt) > MESSAGE_GROUP_INTERVAL_MS
                                                        )
                                            val showTimestamp = showAvatar // 头像和时间戳同步显示
                                            // v0.36 性能优化:缓存 item 级 lambda,避免父重组导致整个 MessageBubble 失效。
                                            val onEdit =
                                                remember(msg.id, msg.role) {
                                                    {
                                                        if (msg.role == MessageRole.USER) {
                                                            sheetState.editingUserMessage = msg
                                                        } else {
                                                            sheetState.editingMessage = msg
                                                        }
                                                    }
                                                }
                                            val onQuote = remember(msg.id) { { viewModel.setReplyingTo(msg) } }
                                            val onTranslate =
                                                remember(msg.id) { { lang: String -> viewModel.translateMessage(msg.id, lang) } }
                                            val onToggleFavorite = remember(msg.id) { { viewModel.toggleFavorite(msg.id) } }
                                            val onToggleTts =
                                                remember(msg.id) {
                                                    // v2.6.8: 朗读走导出出口，不能把卡片状态 JSON 念出来。
                                                    { viewModel.toggleTts(msg.id, InternalMarkupSanitizer.exportContent(msg.content)) }
                                                }
                                            val onToggleTaskCardExpand =
                                                remember(msg.id) { { viewModel.toggleTaskCardExpand(msg.id.toString()) } }
                                            val onToggleTaskCardPause =
                                                remember(msg.id) { { viewModel.toggleTaskCardPause(msg.id.toString()) } }
                                            val onToggleTaskStepPause =
                                                remember(msg.id) {
                                                    {
                                                            stepId: String ->
                                                        viewModel.toggleTaskStepPause(msg.id.toString(), stepId)
                                                    }
                                                }
                                            val onCancelTask = remember(msg.id) { { viewModel.stop() } }
                                            val onRetryTaskCardStep =
                                                remember(msg.id) {
                                                    {
                                                            stepId: String ->
                                                        viewModel.retryFailedStep(msg.id.toString(), stepId)
                                                    }
                                                }
                                            val onShareSession =
                                                remember(viewModel, ioScope) {
                                                    { sheetState.showExportSheet = true }
                                                }
                                            // F-2: 跨会话转发 — 用户消息发原文,助手消息转纯文本
                                            val onForward =
                                                remember(msg.id) {
                                                    {
                                                        // v2.6.8: 转发走统一出口。用户消息是用户自己写的，只剥卡片状态尾巴
                                                        // （与气泡展示口径一致）；助手消息走导出出口，把内部标记一并洗掉。
                                                        forwardText =
                                                            if (msg.role == MessageRole.USER) {
                                                                InternalMarkupSanitizer.stripCardState(msg.content)
                                                            } else {
                                                                InternalMarkupSanitizer.exportContent(msg.content)
                                                            }
                                                    }
                                                }
                                            // v1.58: 从此消息分叉对话
                                            val onFork = remember(msg.id) { { viewModel.forkSessionFromMessage(msg.id) } }
                                            // v2.x 性能: 同一个 msg.id 的回调实例必须跨重组复用。
                                            // 下游有几处把这个 lambda 当 remember 的 key（卡片桥 → 整段卡片 HTML），
                                            // 每帧换新对象就会把缓存全部打穿。key 只放不可变的 msg.id，
                                            // 可变对象（sheetState、branchInfo 等）不进 key。
                                            val onToggleTranslationExpanded =
                                                remember(msg.id) {
                                                    { viewModel.toggleMessageTranslationExpanded(msg.id.toString()) }
                                                }
                                            val onToggleSelection =
                                                remember(msg.id) { { viewModel.toggleMessageSelection(msg.id) } }
                                            val onEnterMultiSelect = remember { { viewModel.setSelectionMode(true) } }
                                            val onToggleMoodExpanded =
                                                remember(msg.id) { { viewModel.toggleMessageMoodExpanded(msg.id.toString()) } }
                                            val onToggleReasoningExpanded =
                                                remember(msg.id) {
                                                    { viewModel.toggleMessageReasoningExpanded(msg.id.toString()) }
                                                }
                                            val onToggleReflectionExpanded =
                                                remember(msg.id) {
                                                    { viewModel.toggleMessageReflectionExpanded(msg.id.toString()) }
                                                }
                                            val onDeleteMessage = remember(msg.id) { { viewModel.deleteMessage(msg.id) } }
                                            val onDeleteWithFollowing =
                                                remember(msg.id) { { viewModel.deleteMessageWithFollowing(msg.id) } }
                                            // v1.0.92: 卡片回传 — 脚本消息发送 / 保存为工件
                                            // v2.6.7: 与分组卡共用同一处理器，避免两套实现漂移
                                            val onCardAction =
                                                remember(msg.id) {
                                                    { action: CardAction -> handleCardAction(msg.id.toString(), action) }
                                                }
                                            val onCopyMessage: (String) -> Unit =
                                                remember(ioScope, context, copiedToastText) {
                                                    { text ->
                                                        ioScope.launch {
                                                            val clipboard =
                                                                withContext(Dispatchers.IO) {
                                                                    context.getSystemService(android.content.Context.CLIPBOARD_SERVICE)
                                                                        as android.content.ClipboardManager
                                                                }
                                                            clipboard.setPrimaryClip(
                                                                android.content.ClipData.newPlainText("Muse Message", text),
                                                            )
                                                            MuseToast.show(copiedToastText)
                                                        }
                                                    }
                                                }
                                            val onDelegate =
                                                remember(msg.id, sheetState) {
                                                    { sheetState.showDelegateSheet = DelegateSheetMode.Message(msg) }
                                                }
                                            // 消息列表直接由 LazyColumn 管理位置。放置动画会在
                                            // 长对话滚动时持续参与布局，主对话帧率优先。
                                            Column(
                                                modifier = Modifier.padding(bottom = MusePaddings.messageGap),
                                            ) {
                                                if (row.kind == ChatMessageRenderRowKind.Complete) {
                                                    // 日期分隔线渲染在消息上方
                                                    if (showDateSeparator) {
                                                        DateSeparator(timestamp = msg.createdAt)
                                                    }
                                                    // v2.x: 上下文分隔线画在"已压缩边界"那条消息之前 ——
                                                    // 它同时是这条消息的"以下是模型仍能看到的内容"的起点。
                                                    if (showContextDivider) {
                                                        ChatContextDivider(
                                                            totalCovered = state.contextCheckpointTotalCovered,
                                                            expanded = contextDividerExpanded,
                                                            onToggle = remember { { contextDividerExpanded = !contextDividerExpanded } },
                                                            // 分隔线自带水平内边距，抵消外层消息的底部间距造成的过宽留白
                                                            modifier = Modifier.padding(bottom = 0.dp),
                                                        )
                                                    }
                                                }
                                                // v2.x: 左滑引用已移除(用户反馈误触率高) — 引用改由长按菜单进入。
                                                MessageBubble(
                                                    msg = msg,
                                                    rendersBody = row.rendersMessageBody,
                                                    rendersHeader = row.kind != ChatMessageRenderRowKind.Footer,
                                                    // v1.0.20 (Task 3): isStreaming 读派生值,避免每条消息因 input 按键重组
                                                    isStreaming = isStreaming,
                                                    isLastAssistant = isLast && msg.role == MessageRole.ASSISTANT,
                                                    isThinkingActive = isLast &&
                                                        msg.role == MessageRole.ASSISTANT &&
                                                        state.streamState.isThinkingActive,
                                                    reasoningStartedAtMs = if (isLast && msg.role == MessageRole.ASSISTANT) {
                                                        state.streamState.reasoningStartedAtMs
                                                    } else {
                                                        null
                                                    },
                                                    liveReasoningDurationMs = if (isLast && msg.role == MessageRole.ASSISTANT) {
                                                        state.streamState.reasoningDurationMs
                                                    } else {
                                                        null
                                                    },
                                                    // v2.x: 从搜索结果跳转时,state.highlightedMessageId 命中本消息 →
                                                    // 传 searchHighlightQuery 让 MessageBubble 高亮匹配文本;否则 null
                                                    highlightText =
                                                    if (msg.id.toString() == state.highlightedMessageId) {
                                                        state.searchHighlightQuery
                                                    } else {
                                                        null
                                                    },
                                                    isTranslating = isTranslating,
                                                    // H11: 译文消息携带源消息内容(原文对照折叠),源消息缺失时不传
                                                    translationSourceContent =
                                                    msg.translationSourceId?.let { srcId ->
                                                        messagesById[srcId]
                                                            ?.let(::buildTranslationSourceText)
                                                    },
                                                    // v2.4.6: 消息自带译文(语言→译文)— 可展开块
                                                    translations = msg.translations,
                                                    isTranslationExpanded = expandedState?.isTranslationExpanded,
                                                    onToggleTranslationExpanded = onToggleTranslationExpanded,
                                                    // v2.3: debug 模式性能摘要(仅最后一条 assistant 消息)
                                                    debugInfo = if (isLast && msg.role == MessageRole.ASSISTANT) state.debugInfo else null,
                                                    onEdit = onEdit,
                                                    onQuote = onQuote,
                                                    onRegenerate = viewModel::regenerateLastAssistant,
                                                    onContinue = viewModel::continueGeneration,
                                                    selectionMode = state.selectionMode,
                                                    selected = msg.id.toString() in state.selectedMessageIds,
                                                    onToggleSelection = onToggleSelection,
                                                    onEnterMultiSelect = onEnterMultiSelect,
                                                    onTranslate = onTranslate,
                                                    onToggleFavorite = onToggleFavorite,
                                                    // 阶段 J: 复制消息内容到剪贴板(长按 → 复制)
                                                    // M-S8: clipboard 写切到 IO 线程,避免主线程 IPC
                                                    onCopyMessage = onCopyMessage,
                                                    // Phase 8.7: TTS 朗读(仅 AI 消息)
                                                    isSpeaking = isSpeaking,
                                                    onToggleTts = onToggleTts,
                                                    isSynthesizingVoice = msg.id in state.synthesizingVoiceMessageIds,
                                                    onVoiceCompleted = remember<() -> Unit>(msg.id, playNextUnplayedVoice) {
                                                        { playNextUnplayedVoice(msg.id.toString()) }
                                                    },
                                                    // Phase 8.8: 任务卡
                                                    taskCard = taskCard,
                                                    // v2.4.5 fix: 工具调用过程显示开关(设置 → 聊天)
                                                    showToolCallDetails = showToolCallDetails,
                                                    // 产物已由父消息任务卡渲染时,这里不再重复画同一张卡
                                                    cardRenderedByTaskCard =
                                                    cardRenderedByTaskCard.contains(msg.id.toString()),
                                                    glassActive = glassActive,
                                                    glassConfig = glassConfig,
                                                    // v2.x（用户反馈）: 有背景图时长文保留气泡底（保证对比度）
                                                    hasBackgroundImage = !chatBackground.isNullOrBlank(),
                                                    backgroundIsDark = backgroundIsDark,
                                                    // v1.201: 委派链路(仅最后一条 AI 消息传入,避免历史消息重复显示)
                                                    delegationChain =
                                                    if (showToolCallDetails && isLast && msg.role == MessageRole.ASSISTANT) {
                                                        state.delegationChain
                                                    } else {
                                                        null
                                                    },
                                                    // Phase 10.1: 任务卡交互回调
                                                    onToggleTaskCardExpand = onToggleTaskCardExpand,
                                                    onRetryTaskCardStep = onRetryTaskCardStep,
                                                    onToggleTaskCardPause = onToggleTaskCardPause,
                                                    onToggleTaskStepPause = onToggleTaskStepPause,
                                                    // R-UI-09: 任务卡取消按钮 -> 停止当前生成
                                                    onCancelTask = onCancelTask,
                                                    // v1.25: 长按菜单「委托给助手」
                                                    onDelegate = onDelegate,
                                                    // v0.29 P0-3: 分享整段对话(导出 Markdown → 系统 share sheet)
                                                    onShareSession = onShareSession,
                                                    // F-2: 跨会话转发
                                                    onForward = onForward,
                                                    onSaveChecklist = if (!isStreaming && msg.role == MessageRole.ASSISTANT &&
                                                        msg.content.isNotBlank()
                                                    ) {
                                                        { viewModel.saveReplyChecklist(msg.id.toString()) }
                                                    } else {
                                                        null
                                                    },
                                                    onFork = onFork,
                                                    // v1.48: 长按菜单"删除消息"
                                                    onDeleteMessage = onDeleteMessage,
                                                    onDeleteWithFollowing = onDeleteWithFollowing,
                                                    // v0.29 P0-4: AI 消息底部显示模型名 + token 估算
                                                    modelName = displayModelName,
                                                    // v0.31: 聊天行为偏好传给 MessageBubble
                                                    chatPrefs = state.chatPreferences,
                                                    // Phase 4: 宿主气泡皮肤(null = 既有外观,解析与回退在 MessageBubble 内)
                                                    bubbleSkin = bubbleSkin,
                                                    // v0.48: 消息分组参数 + AI 头像来源
                                                    showAvatar = showAvatar,
                                                    showUserAvatar = !isAgentMode && state.chatPreferences.showUserAvatar,
                                                    userAvatarText = accountState.userName.take(1).ifBlank { "U" },
                                                    userAvatarUri = accountState.avatarUri,
                                                    userName = accountState.userName,
                                                    showTimestamp = showTimestamp,
                                                    assistant = state.currentAssistant,
                                                    // v1.43: 产物卡片列表与点击查看
                                                    artifacts = artifacts,
                                                    onArtifactClick = viewModel::selectArtifact,
                                                    // v2.0.1: 图片作品条提示词（向前找最近一次 generate_image 调用；
                                                    // toolCalls 不持久化，重启后走 toolCallInfo 持久化路径）
                                                    // v2.x 性能: 向前扫已提到列表外一次算完，这里只查表。
                                                    imageGenPrompt = imageGenPrompts[msg.id.toString()],
                                                    // v1.45: mood/reasoning 展开状态由 ViewModel 集中管理
                                                    isMoodExpanded = expandedState?.isMoodExpanded,
                                                    isReasoningExpanded = expandedState?.isReasoningExpanded,
                                                    isReflectionExpanded = expandedState?.isReflectionExpanded,
                                                    onToggleMoodExpanded = onToggleMoodExpanded,
                                                    onToggleReasoningExpanded = onToggleReasoningExpanded,
                                                    onToggleReflectionExpanded = onToggleReflectionExpanded,
                                                    // v1.137: 计划卡按 messageId 关联到创建它的助手消息,随该消息滚动。
                                                    // 旧计划(无 messageId)回退到 lastAssistantId 兜底,保持向后兼容。
                                                    agentPlan =
                                                    if (msg.role == MessageRole.ASSISTANT) {
                                                        plansByMessageId[msg.id.toString()]
                                                            ?: if (
                                                                msg.id == lastAssistantId &&
                                                                latestPlan?.let {
                                                                    it.messageId == null || it.messageId !in visibleMessageIds
                                                                } == true
                                                            ) {
                                                                latestPlan
                                                            } else {
                                                                null
                                                            }
                                                    } else {
                                                        null
                                                    },
                                                    // HTML/SVG 代码块全屏预览
                                                    onHtmlPreview = onHtmlPreview,
                                                    // v1.0.92: 卡片回传 — 脚本消息发送 / 保存为工件
                                                    // v2.6.7: 与分组卡共用同一处理器，避免两套实现漂移
                                                    onCardAction = onCardAction,
                                                    // v2.6.8: 任务卡步骤里产物卡的回传桥 —— 同一个处理器。
                                                    // 旧实现任务卡路径根本没有桥，卡片能看不能点。
                                                    onTaskCardCardAction = handleCardAction,
                                                    // v1.138: 视觉辅助 UI — 分析中进度 + 已完成标签
                                                    // v1.0.16: 进度只在正在分析的那条消息上显示(messageId 匹配),避免所有 USER 消息同时显示"分析中"
                                                    // v1.0.20 (Task 3): visionProgress 读派生值,避免每条消息因 input 按键重组
                                                    visionAssistProgress =
                                                    if (
                                                        msg.role == MessageRole.USER &&
                                                        visionProgress?.messageId == msg.id.toString()
                                                    ) {
                                                        visionProgress
                                                    } else {
                                                        null
                                                    },
                                                    visionAssisted =
                                                    if (msg.role == MessageRole.USER) {
                                                        msg.id.toString() in state.visionAssistedMessageIds
                                                    } else {
                                                        false
                                                    },
                                                    isLastUserMessage = isLastUserMessage,
                                                    branchIndex = branchInfo?.selectIndex ?: 0,
                                                    branchCount = branchInfo?.branchCount ?: 1,
                                                    onBranchPrevious = remember(msg.role, branchInfo, viewModel) {
                                                        {
                                                            branchInfo?.let { info ->
                                                                if (msg.role == MessageRole.USER) {
                                                                    viewModel.selectUserVariant(info.groupId, info.selectIndex - 1)
                                                                } else {
                                                                    viewModel.selectAssistantVariant(
                                                                        info.parentGroupId ?: info.groupId,
                                                                        info.groupId,
                                                                        info.selectIndex - 1,
                                                                    )
                                                                }
                                                            }
                                                        }
                                                    },
                                                    onBranchNext = remember(msg.role, branchInfo, viewModel) {
                                                        {
                                                            branchInfo?.let { info ->
                                                                if (msg.role == MessageRole.USER) {
                                                                    viewModel.selectUserVariant(info.groupId, info.selectIndex + 1)
                                                                } else {
                                                                    viewModel.selectAssistantVariant(
                                                                        info.parentGroupId ?: info.groupId,
                                                                        info.groupId,
                                                                        info.selectIndex + 1,
                                                                    )
                                                                }
                                                            }
                                                        }
                                                    },
                                                    tokenStats =
                                                    if (isLast && msg.role == MessageRole.ASSISTANT && state.tokenEstimateEnabled) {
                                                        {
                                                            TokenStatsBar(
                                                                message = msg,
                                                                historyTokens = state.contextTokenCount,
                                                                contextWindow = state.contextMaxTokens,
                                                                // v2.0: 有 provider 真实用量时直接展示输入/输出,否则回退到估算(~)
                                                                promptTokens = msg.promptTokens,
                                                                completionTokens = msg.completionTokens,
                                                                // 流式期间不做本地 BPE 估算（见 TokenStatsBar 的 streaming 说明）
                                                                streaming = state.isStreaming,
                                                                modifier =
                                                                Modifier
                                                                    .fillMaxWidth()
                                                                    .padding(top = MusePaddings.tightGap),
                                                            )
                                                        }
                                                    } else {
                                                        null
                                                    },
                                                )
                                            }
                                        }
                                        // P5-G: 图片生成中占位卡片(比纯文字 LoadingDots 更有反馈感)
                                        if (state.isGeneratingImage) {
                                            // H-S5: 显式提供稳定 key
                                            item(key = "image_placeholder") {
                                                Box(Modifier.padding(bottom = MusePaddings.messageGap)) {
                                                    ImageGenerationPlaceholder()
                                                }
                                            }
                                        }
                                        // v1.0.4 (P1): 视频生成中占位卡片(与图片生成对称)
                                        if (state.isGeneratingVideo) {
                                            item(key = "video_placeholder") {
                                                Box(Modifier.padding(bottom = MusePaddings.messageGap)) {
                                                    VideoGenerationPlaceholder()
                                                }
                                            }
                                        }
                                        if (state.isGeneratingVoice && state.synthesizingVoiceMessageIds.isEmpty()) {
                                            item(key = "voice_placeholder") {
                                                Box(
                                                    Modifier
                                                        .padding(horizontal = MusePaddings.screen)
                                                        .padding(bottom = MusePaddings.messageGap),
                                                ) {
                                                    VoiceSynthesizingBubble(isFromUser = false)
                                                }
                                            }
                                        }
                                        // 工具审批卡片:待审批的工具调用显示审批/拒绝按钮
                                        // v2.6.4: 子助手任务卡改为唯一出口（合并了原浮动小窗与顶部委派 Banner）。
                                        // 不再受「工具调用详情」开关控制 —— 后台子任务是独立事件，
                                        // 用户关掉工具详情也应该能看到并管理它。
                                        if (state.activeSubagentThreads.isNotEmpty() || state.pendingSubagentTasks.isNotEmpty()) {
                                            item(key = "subagent_task_list") {
                                                Box(Modifier.padding(bottom = MusePaddings.messageGap)) {
                                                    io.zer0.muse.ui.taskcard.SubagentTaskListCard(
                                                        activeThreads = state.activeSubagentThreads,
                                                        pendingTasks = state.pendingSubagentTasks,
                                                        onCancel = { taskId -> viewModel.cancelSubagentTask(taskId) },
                                                        onCloseThread = { tid -> viewModel.closeSubagentThread(tid) },
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        } // I3: 聊天区错误边界收尾
                    }

                    // v1.0.29: 滚动到底部按钮 — 改为 GPT 风格小圆形透明按钮,
                    // 仅在用户主动上滑(userScrolledUp)后显示,位于输入栏上方。
                    AnimatedVisibility(
                        visible = userScrolledUp && visibleMessages.isNotEmpty(),
                        enter = MuseMotion.verticalSlideFadeEnter(),
                        exit = MuseMotion.verticalSlideFadeExit(),
                        modifier =
                        Modifier
                            .align(Alignment.BottomCenter)
                            .offset { IntOffset(0, -bottomBarHeightPx) }
                            .padding(bottom = MusePaddings.screen),
                    ) {
                        Box(
                            modifier =
                            Modifier
                                .size(MuseIconSizes.touchTarget)
                                .clickable {
                                    userScrolledUp = false
                                    isProgrammaticScroll.value = true
                                    scrollToBottomScope.launch {
                                        val msgs = visibleMessages
                                        if (msgs.isEmpty()) return@launch
                                        try {
                                            listState.snapToAbsoluteBottom()
                                        } finally {
                                            isProgrammaticScroll.value = false
                                            // v1.0.92: 消费紧随的程序滚动结束事件,防误锁
                                            programmaticScrollCooldownUntil = System.currentTimeMillis() + 250L
                                        }
                                    }
                                },
                            contentAlignment = Alignment.Center,
                        ) {
                            Surface(
                                color = MaterialTheme.colorScheme.surface.copy(alpha = 0.8f),
                                shape = CircleShape,
                                tonalElevation = 0.dp,
                                shadowElevation = 0.dp,
                                modifier = Modifier.size(36.dp),
                            ) {
                                Box(
                                    modifier = Modifier.fillMaxSize(),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Icon(
                                        imageVector = MuseIcons.arrowDown,
                                        contentDescription = stringResource(R.string.chat_scroll_to_bottom_cd),
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.size(MuseIconSizes.iconSmall),
                                    )
                                }
                            }
                        }
                    }

                    // 断点续传(工具中断恢复)Banner:检测到本会话有未完成的工具调用时显示
                    // 用户上次流式被中断(手动停止/进程被杀),tool_calls 队列未执行完毕。
                    // 提供两个操作:
                    //  - 恢复执行:调 viewModel.resumePendingToolCalls 依次执行 pending 工具,
                    //    结果作为 TOOL 消息回填,再触发 launchStream 让 LLM 继续
                    //  - 丢弃:调 viewModel.discardPendingToolCalls 清空 pending 记录,Banner 隐藏
                    // 顶部横幅互斥 — 压缩进度 > 错误 > 断点续传 > 委派 > 未配置,避免重叠且保留运行反馈。
                    val showPendingResume = state.pendingToolCallCount > 0 && !isStreaming
                    val topBanner = resolveChatTopBanner(
                        isCompressing = state.isCompressing,
                        showPendingResume = showPendingResume,
                        hasErrors = state.errors.isNotEmpty(),
                        isConfigured = state.isConfigured,
                    )
                    AnimatedVisibility(
                        // v1.0.20 (Task 3): isStreaming 读派生值,避免 input 按键触发 Banner 重组
                        visible = topBanner == ChatTopBanner.PENDING_TOOLS,
                        enter = MuseMotion.expandFadeEnter(),
                        exit = MuseMotion.expandFadeExit(),
                        modifier = Modifier.align(Alignment.TopCenter).padding(top = topInset),
                    ) {
                        val pendingCd = stringResource(R.string.chat_pending_tools_cd)
                        Surface(
                            color = MaterialTheme.colorScheme.tertiaryContainer,
                            shape = MuseShapes.medium,
                            tonalElevation = 3.dp,
                            modifier =
                            Modifier
                                .padding(MusePaddings.itemGap)
                                .semantics { contentDescription = pendingCd },
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(MusePaddings.itemGap),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(MusePaddings.itemGap),
                            ) {
                                Icon(
                                    imageVector = MuseIcons.alertCircle,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onTertiaryContainer,
                                    modifier = Modifier.size(MuseIconSizes.iconSmall),
                                )
                                Column(
                                    modifier = Modifier.weight(1f),
                                ) {
                                    Text(
                                        text =
                                        stringResource(
                                            R.string.chat_pending_tools_banner_title,
                                            state.pendingToolCallCount,
                                        ),
                                        color = MaterialTheme.colorScheme.onTertiaryContainer,
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontWeight = FontWeight.SemiBold,
                                    )
                                    Text(
                                        text = stringResource(R.string.chat_pending_tools_banner_subtitle),
                                        color = MaterialTheme.colorScheme.onTertiaryContainer,
                                        style = MaterialTheme.typography.bodySmall,
                                    )
                                }
                                MuseCapsuleButton(
                                    text = stringResource(R.string.chat_pending_tools_resume),
                                    onClick = {
                                        effectiveChatSessionId(state)?.let { viewModel.resumePendingToolCalls(it) }
                                    },
                                    variant = IosCapsuleButtonVariant.Text,
                                    fillWidth = false,
                                )
                                MuseCapsuleButton(
                                    text = stringResource(R.string.chat_pending_tools_discard),
                                    onClick = {
                                        // CHAT-10: 丢弃前确认 — 未完成调用丢弃后不可恢复
                                        showDiscardConfirm = true
                                    },
                                    variant = IosCapsuleButtonVariant.Text,
                                    fillWidth = false,
                                )
                            }
                        }
                    }
                    // CHAT-10: 丢弃未完成工具调用确认对话框
                    if (showDiscardConfirm) {
                        MuseDialog(
                            onDismissRequest = { showDiscardConfirm = false },
                            title = stringResource(R.string.chat_pending_tools_discard_confirm_title),
                            content = {
                                Text(stringResource(R.string.chat_pending_tools_discard_confirm_msg))
                            },
                            confirmText = stringResource(R.string.chat_pending_tools_discard),
                            destructive = true,
                            onConfirm = {
                                showDiscardConfirm = false
                                effectiveChatSessionId(state)?.let { viewModel.discardPendingToolCalls(it) }
                            },
                        )
                    }

                    // v1.0.4 (P2): 压缩会话历史 Banner — /compact 期间持续显示,
                    // (原仅顶部 IconButton 替换为转圈,对话区无反馈,用户不知道压缩是否在运行)
                    AnimatedVisibility(
                        visible = topBanner == ChatTopBanner.COMPRESSION,
                        enter = MuseMotion.expandFadeEnter(),
                        exit = MuseMotion.expandFadeExit(),
                        modifier = Modifier.align(Alignment.TopCenter).padding(top = topInset),
                    ) {
                        Surface(
                            color = MaterialTheme.colorScheme.tertiaryContainer,
                            shape = MuseShapes.medium,
                            tonalElevation = 3.dp,
                            modifier = Modifier.padding(MusePaddings.itemGap),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(MusePaddings.itemGap),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(MusePaddings.itemGap),
                            ) {
                                MuseSpinner(
                                    size = MuseIconSizes.iconSmall,
                                    color = MaterialTheme.colorScheme.onTertiaryContainer,
                                )
                                Text(
                                    text = stringResource(
                                        if (state.compressionPhase == ManualCompressionPhase.UPDATING_MEMORY) {
                                            R.string.chat_updating_memory_banner
                                        } else {
                                            R.string.chat_compressing_banner
                                        },
                                    ),
                                    color = MaterialTheme.colorScheme.onTertiaryContainer,
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.SemiBold,
                                )
                            }
                        }
                    }

                    // v2.6.4: 子代理悬浮小窗已移除 —— 全部并入消息流内的 SubagentTaskListCard。
                    // 原浮动小窗与任务卡数据同源，两处同时出现属于重复表达；统一到任务卡一处。
                    // v2.6.4: 顶部委派 Banner 已移除 —— 子任务进度统一由消息流内的
                    // SubagentTaskListCard 表达（该卡的标题行已含“N 个任务”的数量）。
                    // v0.49: 多错误列表展示(每条带重试/关闭按钮,AnimatedVisibility 过渡)
                    // v1.131: 红色网络离线 banner 从底部移到顶部,避免遮挡输入栏
                    // U-1: 未配置模型服务常驻轻提示条 — 无 provider/无 key(isConfigured=false)时显示,
                    // 点击跳转模型设置面板;仅在无更高优先级横幅时展示,避免与错误横幅重叠。
                    AnimatedVisibility(
                        visible = topBanner == ChatTopBanner.NOT_CONFIGURED,
                        enter = MuseMotion.expandFadeEnter(),
                        exit = MuseMotion.expandFadeExit(),
                        modifier = Modifier.align(Alignment.TopCenter).padding(top = topInset),
                    ) {
                        Surface(
                            color = MaterialTheme.colorScheme.secondaryContainer,
                            shape = MuseShapes.medium,
                            tonalElevation = 1.dp,
                            modifier =
                            Modifier
                                .padding(MusePaddings.itemGap)
                                .clickable { sheetState.showModelSheet = true },
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(MusePaddings.itemGap),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(MusePaddings.itemGap),
                            ) {
                                Icon(
                                    imageVector = MuseIcons.alertCircle,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onSecondaryContainer,
                                    modifier = Modifier.size(MuseIconSizes.iconSmall),
                                )
                                Text(
                                    text = stringResource(R.string.chat_model_not_configured_hint),
                                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                                    style = MaterialTheme.typography.bodyMedium,
                                    modifier = Modifier.weight(1f),
                                )
                            }
                        }
                    }

                    AnimatedVisibility(
                        visible = topBanner == ChatTopBanner.ERROR,
                        enter = MuseMotion.expandFadeEnter(),
                        exit = MuseMotion.expandFadeExit(),
                        modifier = Modifier.align(Alignment.TopCenter).padding(top = topInset),
                    ) {
                        Box(
                            modifier = Modifier.fillMaxWidth(),
                            contentAlignment = Alignment.Center,
                        ) {
                            Column(
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                                modifier = Modifier.padding(MusePaddings.itemGap),
                            ) {
                                state.errors.forEach { err ->
                                    // L-S4: forEach 内加 key,提供稳定标识
                                    key(err.id) {
                                        val errorCd = stringResource(R.string.chat_error_cd, err.message)
                                        // v2.x（用户反馈 #3-3）: 报错可展开 + 可复制。
                                        // 此前固定 maxLines=2 + Ellipsis，长报错只显示一半且无法复制。
                                        var expanded by remember(err.id) { mutableStateOf(false) }
                                        val clipboard = androidx.compose.ui.platform.LocalClipboardManager.current
                                        Surface(
                                            color = MaterialTheme.colorScheme.errorContainer,
                                            shape = MuseShapes.medium,
                                            tonalElevation = 3.dp,
                                            modifier =
                                            Modifier.semantics {
                                                contentDescription = errorCd
                                            },
                                        ) {
                                            Row(
                                                modifier = Modifier.fillMaxWidth().padding(MusePaddings.itemGap),
                                                verticalAlignment = Alignment.Top,
                                                horizontalArrangement = Arrangement.spacedBy(MusePaddings.itemGap),
                                            ) {
                                                Text(
                                                    text = err.message,
                                                    color = MaterialTheme.colorScheme.onErrorContainer,
                                                    style = MaterialTheme.typography.bodyMedium,
                                                    modifier = Modifier
                                                        .weight(1f)
                                                        // v2.x: 长按复制完整报错（与消息长按复制同款）
                                                        .combinedClickable(
                                                            onClick = { expanded = !expanded },
                                                            onLongClick = {
                                                                clipboard.setText(
                                                                    androidx.compose.ui.text.AnnotatedString(err.message),
                                                                )
                                                            },
                                                        ),
                                                    // 展开时不限行，收起时保留 2 行提示
                                                    maxLines = if (expanded) Int.MAX_VALUE else 2,
                                                    overflow = TextOverflow.Ellipsis,
                                                )
                                                // 重试:基于上一条 user 消息重新生成 assistant 回复
                                                // M-S11: 仅网络/未知类错误显示重试按钮(API_KEY/RateLimit 重试无意义)
                                                if (err.type == ChatErrorType.NETWORK || err.type == ChatErrorType.UNKNOWN) {
                                                    MuseCapsuleButton(
                                                        text = stringResource(R.string.common_retry),
                                                        onClick = { viewModel.regenerateLastAssistant() },
                                                        variant = IosCapsuleButtonVariant.Text,
                                                        fillWidth = false,
                                                    )
                                                }
                                                if (err.type == ChatErrorType.MCP_UNAVAILABLE && onOpenMcpSettings != null) {
                                                    err.mcpServerId?.let { serverId ->
                                                        MuseCapsuleButton(
                                                            text = stringResource(R.string.mcp_settings_action),
                                                            onClick = { onOpenMcpSettings(serverId) },
                                                            variant = IosCapsuleButtonVariant.Text,
                                                            fillWidth = false,
                                                        )
                                                    }
                                                }
                                                // 凭据类错误重试没有意义,给的是"去哪儿修"。
                                                if (err.type == ChatErrorType.API_KEY) {
                                                    MuseCapsuleButton(
                                                        text = stringResource(R.string.chat_tool_paused_banner_action),
                                                        onClick = onOpenProviderSettings,
                                                        variant = IosCapsuleButtonVariant.Text,
                                                        fillWidth = false,
                                                    )
                                                }
                                                MuseCapsuleButton(
                                                    text = stringResource(R.string.common_close),
                                                    onClick = { viewModel.dismissError(err.id) },
                                                    variant = IosCapsuleButtonVariant.Text,
                                                    fillWidth = false,
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                    // v1.4: TTS 悬浮控制器(底部右下角,InputBar 上方)
                    // 仅当 TTS 正在播放/暂停时显示(Idle 时由 AnimatedVisibility 自动隐藏)
                    TtsControllerWidget(
                        modifier =
                        Modifier
                            .align(Alignment.BottomEnd)
                            .padding(end = MusePaddings.screen, bottom = MusePaddings.screen)
                            .navigationBarsPadding(),
                    )
                    // A1: 会话内查找条 — 顶层悬浮(消息列表之上、顶栏三岛之下,自带背景 Surface)
                    if (showInChatSearch) {
                        InChatFindBar(
                            query = inChatQuery,
                            onQueryChange = { inChatQuery = it },
                            matchCount = findMatches.size,
                            currentIndex = if (findMatches.isEmpty()) 0 else currentMatchIndex + 1,
                            onPrev = { jumpToMatch(currentMatchIndex - 1) },
                            onNext = { jumpToMatch(currentMatchIndex + 1) },
                            onClose = {
                                showInChatSearch = false
                                inChatQuery = ""
                                currentMatchIndex = 0
                                viewModel.setTargetMessage(null, null)
                            },
                            modifier =
                            Modifier
                                .align(Alignment.TopCenter)
                                .statusBarsPadding()
                                // 顶栏高度约 56dp,查找条固定落在标题岛下方,不再压住三岛。
                                .padding(
                                    top = 56.dp,
                                    start = MusePaddings.screen,
                                    end = MusePaddings.screen,
                                    bottom = 4.dp,
                                ),
                        )
                    }
                } // Box

                // F-2: 跨会话转发 — 弹会话选择对话框,选目标会话后追加该消息文本
                forwardText?.let { text ->
                    val targetSessions = state.sessions.filter { it.id != state.currentSessionId }
                    MuseDialog(
                        onDismissRequest = { forwardText = null },
                        title = stringResource(R.string.chat_forward_dialog_title),
                        content = {
                            Column(verticalArrangement = Arrangement.spacedBy(MusePaddings.tightGap)) {
                                if (targetSessions.isEmpty()) {
                                    Text(
                                        text = stringResource(R.string.chat_forward_no_session),
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                } else {
                                    targetSessions.take(20).forEach { s ->
                                        Row(
                                            modifier =
                                            Modifier
                                                .fillMaxWidth()
                                                .clip(MuseShapes.small)
                                                .clickable {
                                                    forwardText = null
                                                    ioScope.launch {
                                                        val ok = viewModel.forwardMessageToSession(s.id, text)
                                                        MuseToast.show(
                                                            if (ok) {
                                                                forwardDoneFormat.replace("%1\$s", s.title)
                                                            } else {
                                                                forwardNoSessionText
                                                            },
                                                        )
                                                    }
                                                }
                                                .padding(MusePaddings.cardInner),
                                            verticalAlignment = Alignment.CenterVertically,
                                        ) {
                                            Icon(
                                                imageVector = MuseIcons.swapHorizontal,
                                                contentDescription = null,
                                                tint = MaterialTheme.colorScheme.primary,
                                                modifier = Modifier.size(MuseIconSizes.iconMedium),
                                            )
                                            Spacer(Modifier.width(MusePaddings.tightGap))
                                            Text(
                                                text = io.zer0.muse.data.session.displaySessionTitle(
                                                    s.title,
                                                    stringResource(R.string.chat_new_session),
                                                ),
                                                style = MaterialTheme.typography.bodyMedium,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                    }
                                }
                            }
                        },
                        onConfirm = null,
                        dismissText = stringResource(R.string.common_close),
                        onDismiss = { forwardText = null },
                    )
                }

                // A6: 消息地图 — CHAT-07: 与转发弹窗同属 Scaffold 内容层,
                // 但必须独立于 forwardText,否则正常聊天时 forwardText=null 会把入口一并移除。
                // 热区止于输入栏上方,不压住输入岛右缘/发送键。
                // fix(遮挡): 消息列表已按 MESSAGE_MAP_RESERVED_WIDTH 在右侧整体避让,
                // 所以热区只会覆盖列表的右侧留白,不再吃掉消息底部动作行的按钮点击。
                // v2.7: 过程动画浮层 —— 消息流的尾巴。
                // 原先它是列表里的 item，滚出视口就被 LazyColumn 回收，往上翻就看不到「还在干活」。
                // 现在叠在列表之上、贴近可视区底部：滚到底时正好落在最后一条消息下方。
                if (processIndicatorVisible) {
                    // v2.6.10: 换成两层过程卡 —— 一层摘要（在做什么 / 几步 / 用了多久），
                    // 点开看细分步骤。原来的浮层只有一行文字，看不出进度与耗时。
                    //
                    // 位置必须加上 bottomBar（输入栏）的高度：content 层是全屏的，
                    // align(BottomCenter) 贴的是屏幕底部，只留 messageGap 会被输入栏盖住。
                    // 取最新创建的任务卡：它就是当前这一轮的工具进度。
                    // 不用消息 id 去猜，避免流式占位消息 id 与卡片键不一致时取空。
                    val activeTaskCard = state.taskCards.values.maxByOrNull { it.createdAt }
                    Box(
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .fillMaxWidth()
                            .padding(
                                bottom =
                                innerPadding.calculateBottomPadding() + MusePaddings.messageGap,
                            ),
                    ) {
                        io.zer0.muse.ui.chat.ProcessCard(
                            taskCard = activeTaskCard,
                            progressText = processIndicatorText,
                            isActive = isStreaming || state.isOcrProcessing,
                            startedAt = activeTaskCard?.createdAt,
                        )
                    }
                }

                if (showMessageMap) {
                    MessageMapBar(
                        messages = visibleMessages,
                        listState = listState,
                        messageIndexForListIndex = { rowIndex ->
                            ChatRenderRowIndex.messageAtRow(
                                renderRows,
                                rowIndex - messageStartIndex,
                            )
                        },
                        modifier =
                        Modifier
                            .align(Alignment.CenterEnd)
                            .statusBarsPadding()
                            .navigationBarsPadding()
                            // v2.5.0 fix: 右缘内缩 6dp，避开 Android 10+ 系统返回手势带，
                            // 否则 40dp 热区最右 20dp 仍会被系统抢先吃掉竖向拖动。
                            .padding(end = MusePaddings.tightGap + 6.dp),
                    )
                }

                ChatSheetHost(
                    sheetState = sheetState,
                    viewModel = viewModel,
                    knowledgeDocs = knowledgeDocs,
                    onLaunchSystemSpeech = launchSystemSpeech,
                    ioScope = ioScope,
                    onOpenPromptTemplateManager = onOpenPromptTemplateManager,
                )
            } // Scaffold

            // 浏览器入口统一放在顶栏之外。
            //
            // 此前它画在 topBar 内部，而顶栏外岛是一整条玻璃 —— 胶囊位于玻璃之下，
            // 背景模糊会把它的颜色透上来，表现为「玻璃里透出一块绿色」。
            // 移到 content 层后就不再处于玻璃岛范围内。
            if (currentBrowserManager != null) {
                BrowserStatusCapsule(
                    manager = currentBrowserManager,
                    modifier =
                    Modifier
                        .align(Alignment.TopCenter)
                        .museSafeTopInsetPadding()
                        // 必须让出整条顶栏的视觉高度，否则胶囊会落进玻璃岛内部：
                        // 岛本身约 56dp 高（胶囊 48dp + 上下间距），只加 contentGap
                        // 会让胶囊与岛重叠，表现为「加载中…」横在岛中间。
                        .padding(top = topBarVisualHeight)
                        .zIndex(10f),
                )
            }

            AnimatedVisibility(
                visible = showVoiceConversation,
                modifier = Modifier.zIndex(11f),
                // v2.x: 裸 fade 换令牌(时长随系统动画缩放)
                enter =
                androidx.compose.animation.fadeIn(
                    animationSpec = MuseMotion.tween(MuseAnimation.SLOW_MS),
                ),
                exit =
                androidx.compose.animation.fadeOut(
                    animationSpec = MuseMotion.tween(MuseAnimation.NORMAL_MS),
                ),
            ) {
                voiceConversationOrigin?.let { origin ->
                    VoiceConversationMode(
                        onClose = { showVoiceConversation = false },
                        viewModel = viewModel,
                        origin = origin,
                    )
                }
            }
        } // CompositionLocalProvider(页面级玻璃源)
    } // 背景 Box(v1.0.74 自定义聊天背景)
} // ChatScreen

/**
 * F-4: 置顶消息横幅 — 显示 /pin 置顶的最后一条用户消息正文,右上角取消置顶。
 * @param content 置顶的消息文本
 * @param onDismiss 点击取消置顶回调
 */
@Composable
private fun PinnedMessageBanner(content: String, onDismiss: () -> Unit) {
    Surface(
        color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.6f),
        shape = MuseShapes.medium,
        modifier =
        Modifier
            .fillMaxWidth()
            .padding(horizontal = MusePaddings.contentGap),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = MusePaddings.contentGap, vertical = MusePaddings.tightGap),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = MuseIcons.pin,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(MuseIconSizes.iconSmall),
            )
            Text(
                text = content.replace('\n', ' ').trim(),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier =
                Modifier
                    .weight(1f, fill = false)
                    .padding(start = MusePaddings.tightGap),
            )
            MuseCapsuleButton(
                text = stringResource(R.string.common_close),
                onClick = onDismiss,
                variant = IosCapsuleButtonVariant.Text,
                fillWidth = false,
            )
        }
    }
}

/** v2.x: 委员会对话框 — 从主对话召唤一组助手开临时群聊讨论,结论回灌本条会话。 */
@Composable
fun CommitteeDialog(
    assistants: List<io.zer0.muse.data.assistant.AssistantEntity>,
    onDismiss: () -> Unit,
    onConfirm: (memberIds: List<String>, topic: String) -> Unit,
) {
    var selectedIds by rememberSaveable { mutableStateOf(setOf<String>()) }
    var topic by rememberSaveable { mutableStateOf("") }
    val canConfirm = selectedIds.size >= 2 && topic.isNotBlank()
    MuseDialog(
        onDismissRequest = onDismiss,
        title = stringResource(R.string.chat_committee),
        content = {
            Text(
                text = stringResource(R.string.chat_committee_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.outline,
            )
            Spacer(Modifier.height(12.dp))
            MuseTextField(
                value = topic,
                onValueChange = { topic = it },
                label = { Text(stringResource(R.string.chat_committee_topic)) },
                singleLine = false,
                maxLines = 3,
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(12.dp))
            Text(
                text = stringResource(R.string.chat_committee_members),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.outline,
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(8.dp))
            LazyRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                contentPadding = PaddingValues(horizontal = 2.dp),
            ) {
                items(assistants, key = { it.id }) { assistant ->
                    val selected = assistant.id in selectedIds
                    MuseChip(
                        selected = selected,
                        onClick = {
                            selectedIds = if (selected) selectedIds - assistant.id else selectedIds + assistant.id
                        },
                        label = assistant.name,
                    )
                }
            }
        },
        confirmText = stringResource(R.string.chat_committee_start),
        onConfirm = { if (canConfirm) onConfirm(selectedIds.toList(), topic.trim()) },
        dismissText = stringResource(R.string.common_cancel),
        onDismiss = onDismiss,
    )
}

// ── v2.6.7（P0-3）: 小手机内嵌形态的微信风格顶栏 ─────────────────────────────

/**
 * 小手机内嵌聊天页顶栏。
 *
 * 与完整页面/Agent Tab 的玻璃岛顶栏刻意分开：角色扮演用户在小手机里期待的是
 * "我在用手机跟这个人聊天"，所以这里用 IM 风格的实色栏 + 头像 + 名称，
 * 返回回到小手机，而不是主 App 的会话列表。
 *
 * 不显示模型名、token、工具状态等调试信息——那些属于完整页面。
 */
@Composable
private fun MiniPhoneChatTopBar(title: String, subtitle: String?, avatarUrl: String?, onBack: (() -> Unit)?) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .statusBarsPadding()
                .padding(horizontal = 8.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (onBack != null) {
                MuseTopBarIconButton(
                    icon = MuseIcons.arrowLeft,
                    contentDescription = stringResource(R.string.action_back),
                    onClick = onBack,
                )
            } else {
                Spacer(Modifier.width(MuseIconSizes.touchTarget))
            }
            Spacer(Modifier.width(4.dp))
            // 头像：有图用图，无图用名字首字占位
            Box(
                modifier = Modifier
                    .size(36.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.primaryContainer),
                contentAlignment = Alignment.Center,
            ) {
                if (!avatarUrl.isNullOrBlank()) {
                    coil.compose.AsyncImage(
                        model = avatarUrl,
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                    )
                } else {
                    Text(
                        text = title.take(1),
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                    )
                }
            }
            Spacer(Modifier.width(10.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (!subtitle.isNullOrBlank()) {
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            Spacer(Modifier.width(MuseIconSizes.touchTarget))
        }
    }
}

/** 顶栏（玻璃岛）的视觉高度。 */
private val topBarVisualHeight = 56.dp
