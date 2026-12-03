@file:Suppress("FunctionNaming")

package io.zer0.muse.ui.chat

import android.view.KeyEvent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.pointer.changedToUp
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.OffsetMapping
import androidx.compose.ui.text.input.TransformedText
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.zer0.ai.core.MessageRole
import io.zer0.muse.R
import io.zer0.muse.asr.ASRStatus
import io.zer0.muse.ui.assistant.reasoningLevelLabelRes
import io.zer0.muse.ui.common.feedback.MuseDialog
import io.zer0.muse.ui.common.feedback.MuseToast
import io.zer0.muse.ui.common.form.MuseChip
import io.zer0.muse.ui.common.form.MuseTactileButton
import io.zer0.muse.ui.common.form.MuseTextField
import io.zer0.muse.ui.common.icons.MuseIcons
import io.zer0.muse.ui.common.state.MuseSpinner
import io.zer0.muse.ui.theme.MuseActionColors
import io.zer0.muse.ui.theme.MuseAnimation
import io.zer0.muse.ui.theme.MuseCornerRadius
import io.zer0.muse.ui.theme.MuseElevation
import io.zer0.muse.ui.theme.MuseHaptics
import io.zer0.muse.ui.theme.MuseIconSizes
import io.zer0.muse.ui.theme.MuseMotion
import io.zer0.muse.ui.theme.MusePaddings
import io.zer0.muse.ui.theme.MuseShapes
import io.zer0.muse.ui.theme.MuseSpacing
import io.zer0.muse.ui.theme.pill
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

/** L-IB1: 输入框字符上限,防止超长文本拖慢渲染或超出模型上下文窗口。 */
internal const val INPUT_TEXT_MAX_LENGTH = 5000

/**
 * v1.0.47 P5-2: 从新旧文本中提取被插入(粘贴)的片段。
 *
 * 通过剥离最长公共前缀与最长公共后缀,剩下的即为新增内容。
 * 适用于光标在任意位置的粘贴场景(不只是末尾追加)。
 */
private fun extractInsertedSegment(oldText: String, newText: String): String {
    if (oldText.isEmpty()) return newText
    val minLen = minOf(oldText.length, newText.length)
    var prefix = 0
    while (prefix < minLen && oldText[prefix] == newText[prefix]) prefix++
    var suffix = 0
    while (suffix < minLen - prefix &&
        oldText[oldText.length - 1 - suffix] == newText[newText.length - 1 - suffix]
        ) suffix++
    return newText.substring(prefix, newText.length - suffix)
}
/**
 * v1.131: @mention 高亮正则 — 文件级常量,避免每次 [MentionHighlightTransformation.filter]
 * 重组都新建(输入框文本变化时 filter 会被高频调用)。
 * 匹配 @ 后跟中文/英文/数字/下划线序列(避免误高亮邮箱)。
 */
private val MENTION_HIGHLIGHT_REGEX = Regex("@[\\u4e00-\\u9fa5\\w]+")

/**
 * v0.22 极简胶囊输入栏 — 极简胶囊设计。
 *
 * 设计(对标图片):
 *  - 整体:浅色圆角长条(圆角 24dp),背景 surfaceVariant
 *  - 左侧:圆形 + 号按钮 → 展开附件/图片/绘图/联网搜索菜单
 *  - 中间:无边框 TextField,占位文字"发送消息…"
 *  - 右侧:麦克风(空文本时) / 发送按钮(有文本时)
 *  - 流式中:右侧变为停止按钮
 *
 * 功能保留:
 *  - 附件、图片(OCR/视觉)、语音输入、绘图模式、联网搜索
 *  - 快捷消息 chips、模式选择器、待发送图片预览
 *  - 边缘到边缘安全区由 Chat 页面 bottom bar 统一处理
 */

/** 待发送缩略图上移除按钮的外溢偏移：让按钮角标压在缩略图圆角外，不撑高预览行。 */
private val REMOVE_BUTTON_OVERHANG = 12.dp

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class, ExperimentalFoundationApi::class)
@Composable
internal fun InputBar(state: MuseInputState = MuseInputState(), callbacks: InputBarCallbacks = InputBarCallbacks()) {
    val hapticFeedback = LocalHapticFeedback.current
    val reducedMotion = MuseMotion.isReducedMotion()
    // B7-07: 从聚合状态/回调中解包,保持函数体原有逻辑不变
    val text = state.text
    val assistantName = state.assistantName.ifBlank { "Muse" }
    val isStreaming = state.isStreaming
    val isWaitingFirstToken = state.isWaitingFirstToken
    val isDrawMode = state.isDrawMode
    val isWebSearchEnabled = state.isWebSearchEnabled
    val isDeepThinkingEnabled = state.isDeepThinkingEnabled
    val deepThinkingLevel = state.deepThinkingLevel
    val showExpandButton = state.showExpandButton
    val imageGenParams = state.imageGenParams
    val showRestartContext = state.showRestartContext
    val assistants = state.assistants
    val enterToSend = state.enterToSend
    val quickMessages = state.quickMessages
    val pendingImages = state.pendingImages
    val pendingDocuments = state.pendingDocuments
    var previewDocumentPath by rememberSaveable { mutableStateOf<String?>(null) }
    pendingDocuments.firstOrNull { previewDocumentPath != null && it.workspacePath == previewDocumentPath }?.let { document ->
        val attachment = remember(document) { document.toAttachmentRef() }
        WorkspaceAttachmentPreview(attachment, onDismiss = { previewDocumentPath = null })
    }
    val pendingVideo = state.pendingVideo
    val replyingTo = state.replyingTo
    val replyQuoteOverride = state.replyQuoteOverride
    val isRecording = state.isRecording
    val asrStatus = state.asrStatus
    val asrErrorMessage = state.asrErrorMessage
    val recordingAmplitudes = state.recordingAmplitudes
    val showMic = state.showMic
    val autoFocus = state.autoFocus
    val pasteAsFileEnabled = state.pasteAsFileEnabled
    val pasteAsFileThreshold = state.pasteAsFileThreshold
    val onCycleDeepThinkingLevel = callbacks.onCycleDeepThinkingLevel
    val onImageGenParamsChange = callbacks.onImageGenParamsChange
    val onTextChanged = callbacks.onTextChanged
    val onSend = callbacks.onSend
    val onStop = callbacks.onStop
    val onInterject = callbacks.onInterject
    val onEnqueuePending = callbacks.onEnqueuePending
    val onNavigateInputHistory = callbacks.onNavigateInputHistory
    val onPickDocument = callbacks.onPickDocument
    val onToggleDrawMode = callbacks.onToggleDrawMode
    val onToggleWebSearch = callbacks.onToggleWebSearch
    val onToggleDeepThinking = callbacks.onToggleDeepThinking
    val onRestartContext = callbacks.onRestartContext
    val onDelegateToAssistant = callbacks.onDelegateToAssistant
    val onPickKnowledge = callbacks.onPickKnowledge
    val onOpenPromptTemplates = callbacks.onOpenPromptTemplates
    val onOpenSkills = callbacks.onOpenSkills
    val onInsertQuickMessage = callbacks.onInsertQuickMessage
    val onPickImage = callbacks.onPickImage
    val onPickGalleryImage = callbacks.onPickGalleryImage
    val onRemovePendingImage = callbacks.onRemovePendingImage
    val onRemovePendingDocument = callbacks.onRemovePendingDocument
    val onPickVideo = callbacks.onPickVideo
    val onRemovePendingVideo = callbacks.onRemovePendingVideo
    val onClearReply = callbacks.onClearReply
    val onEditReply = callbacks.onEditReply
    val onStartRecording = callbacks.onStartRecording
    val onStopRecording = callbacks.onStopRecording
    val onCancelRecording = callbacks.onCancelRecording
    val onAddPastedTextAsDocument = callbacks.onAddPastedTextAsDocument
    val onShowToolCalls = callbacks.onShowToolCalls
    val toolCallCompleted = state.toolCallCompleted
    val toolCallTotal = state.toolCallTotal
    // v1.26: 上滑取消后的"已取消"瞬态提示(1.5s 后自动消失)
    var showCancelledHint by remember { mutableStateOf(false) }
    LaunchedEffect(showCancelledHint) {
        if (showCancelledHint) {
            delay(1500)
            showCancelledHint = false
        }
    }
    var expanded by remember { mutableStateOf(false) }
    // 长按输入栏弹出的动作菜单(全屏输入模式入口)
    // v2.4.5 fix: 斜杠命令内联补全 — 输入 "/xxx"(尚未含空格)时在输入岛上方给出候选。
    // 此前 SlashCommand.allCommandNames() 只定义、从未被调用,用户输入 / 看不到任何提示。
    val slashQuery = text.takeIf { it.startsWith("/") && !it.contains(' ') && !it.contains('\n') }?.removePrefix("/")
    val slashMatches = remember(slashQuery) {
        if (slashQuery == null) {
            emptyList()
        } else {
            io.zer0.muse.ui.chat.SlashCommand.entries.filter {
                it.command.startsWith(slashQuery, ignoreCase = true)
            }
        }
    }
    // F-3: 长按加号展开/收起的快捷工具栏状态(rememberSaveable,旋转/后台保持)。
    // 无现成持久化开关,按任务要求用 rememberSaveable 即可。
    var quickBarExpanded by rememberSaveable { mutableStateOf(false) }
    if (expanded) {
        MuseExpandedInputEditor(
            text = text,
            assistantName = assistantName,
            onTextChanged = onTextChanged,
            onSend = onSend,
            onClose = { expanded = false },
        )
    }
    // 进入聊天页时自动聚焦输入框(仅在文本为空且允许自动聚焦时,避免打断已有草稿)
    val focusRequester = remember { FocusRequester() }
    // v1.0.74 fix: 等一帧再请求焦点,避免焦点系统未就绪崩溃(华为 Android 10 实测)
    io.zer0.muse.ui.common.focus.SafeAutoFocusEffect({ autoFocus && text.isEmpty() }, focusRequester)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            // v1.99: 大R角/曲面屏设备横向安全区避让(displayCutout 在非 cutout 设备上返回 0,安全)
            .windowInsetsPadding(WindowInsets.displayCutout.only(WindowInsetsSides.Horizontal))
            // v2.4.5: 输入岛收窄并抬高(参考图对齐)。
            .padding(
                horizontal = MusePaddings.inputIslandHorizontal,
                vertical = MusePaddings.inputIslandVertical,
            )
            // v2.4.5: 底部悬浮间距 — 让输入岛离开底边/导航栏一点,不再贴着底。
            .padding(bottom = MusePaddings.inputIslandBottomGap),
        verticalArrangement = Arrangement.spacedBy(MusePaddings.tightGap),
    ) {
        // QuickMessages 气泡
        if (quickMessages.isNotEmpty()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(MusePaddings.inputStackGap),
            ) {
                quickMessages.forEach { qm ->
                    MuseChip(
                        selected = false,
                        onClick = { onInsertQuickMessage(qm) },
                        label = qm.name.ifBlank { stringResource(R.string.chat_unnamed) },
                    )
                }
            }
        }
        // v2.6.11: 这里原本有一颗「工具 22/23」胶囊。
        // 它和输入栏上方的过程扁条说的是同一件事，两条一起出现既重复又挤竖向空间。
        // 现在执行态统一由 ActiveProcessBar 承担（点它看明细），这里不再重复。
        // F-3: 长按加号展开的快捷工具栏(横向一排,点击某项后收起)。
        if (quickBarExpanded && !isStreaming) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(MusePaddings.tightGap),
            ) {
                QuickBarAction(
                    // v2.x: 联网搜索图标从"翻译"语义(languages)修正为 globe
                    icon = MuseIcons.globe,
                    contentDescription = stringResource(R.string.chat_web_search_cd),
                    active = isWebSearchEnabled,
                    onClick = {
                        onToggleWebSearch()
                        quickBarExpanded = false
                    },
                )
                QuickBarAction(
                    icon = MuseIcons.brain,
                    contentDescription = stringResource(R.string.chat_deep_thinking_cd),
                    active = isDeepThinkingEnabled,
                    onClick = {
                        onToggleDeepThinking()
                        quickBarExpanded = false
                    },
                )
                QuickBarAction(
                    icon = MuseIcons.paperclip,
                    contentDescription = stringResource(R.string.chat_tool_attachment),
                    active = false,
                    onClick = {
                        quickBarExpanded = false
                        onPickDocument()
                    },
                )
                QuickBarAction(
                    icon = MuseIcons.book,
                    contentDescription = stringResource(R.string.chat_tool_knowledge),
                    active = false,
                    onClick = {
                        quickBarExpanded = false
                        onPickKnowledge()
                    },
                )
                QuickBarAction(
                    icon = MuseIcons.wrench,
                    contentDescription = stringResource(R.string.chat_tool_skills),
                    active = false,
                    onClick = {
                        quickBarExpanded = false
                        onOpenSkills()
                    },
                )
                QuickBarAction(
                    icon = MuseIcons.brush,
                    contentDescription = stringResource(R.string.chat_tool_draw_mode),
                    active = isDrawMode,
                    onClick = {
                        quickBarExpanded = false
                        onToggleDrawMode()
                    },
                )
            }
        }
        // 待发送图片预览
        // 行高由缩略图本体决定:移除按钮是 48dp 触摸区,直接放进 Box 会把行撑高,
        // 让预览条侵入上方消息列表。按钮改为绝对定位叠放,不参与行高测量。
        if (pendingImages.isNotEmpty()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(MusePaddings.previewThumb)
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(MusePaddings.contentGap),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                pendingImages.forEachIndexed { index, b64 ->
                    Box(
                        modifier = Modifier
                            .size(MusePaddings.previewThumb)
                            .clip(MuseShapes.medium),
                    ) {
                        SmartImage(
                            model = "data:image/jpeg;base64,$b64",
                            contentDescription = stringResource(R.string.chat_pending_image_cd, index + 1),
                            // 竖图在方框内按 Fit 会缩成中间一条,改 Crop 填满缩略图。
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.matchParentSize(),
                        )
                        io.zer0.muse.ui.common.media.AttachmentRemoveButton(
                            contentDescription = stringResource(R.string.chat_remove_image_cd),
                            onClick = { onRemovePendingImage(index) },
                            modifier = Modifier
                                .align(Alignment.TopEnd)
                                .offset(x = REMOVE_BUTTON_OVERHANG, y = -REMOVE_BUTTON_OVERHANG),
                        )
                    }
                }
            }
        }

        // v1.136 T10: 待发送文档预览(可移除的文件芯片)
        if (pendingDocuments.isNotEmpty()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(top = MusePaddings.tightGap),
                horizontalArrangement = Arrangement.spacedBy(MusePaddings.contentGap),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                pendingDocuments.forEachIndexed { index, doc ->
                    Surface(
                        shape = MuseShapes.medium,
                        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f),
                        modifier = Modifier.padding(top = MusePaddings.tightGap).clickable(
                            enabled = doc.workspacePath != null,
                            onClick = { previewDocumentPath = doc.workspacePath },
                        ),
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.padding(horizontal = MusePaddings.contentGap, vertical = MusePaddings.labelVerticalGap),
                        ) {
                            Icon(
                                imageVector = MuseIcons.fileText,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(MuseIconSizes.iconSmallTiny),
                            )
                            Spacer(Modifier.width(MusePaddings.tightGap))
                            Column {
                                Text(
                                    text = doc.name,
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.widthIn(max = MusePaddings.maxInlineWidth),
                                )
                                Text(
                                    text = docChipSubtitle(doc),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Spacer(Modifier.width(MusePaddings.tightGap))
                            io.zer0.muse.ui.common.media.AttachmentRemoveButton(
                                contentDescription = stringResource(R.string.chat_remove_document_cd),
                                onClick = { onRemovePendingDocument(index) },
                            )
                        }
                    }
                }
            }
        }

        // 待发送视频预览(与图片预览样式一致,叠加时长 + 播放图标提示视频类型)
        pendingVideo?.let { va ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = MusePaddings.tightGap),
                horizontalArrangement = Arrangement.spacedBy(MusePaddings.contentGap),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    modifier = Modifier
                        .size(MusePaddings.previewThumb)
                        .clip(MuseShapes.medium),
                ) {
                    // 缩略图缺失时降级为深色占位 + 视频图标,避免空白
                    val thumb = va.thumbnail
                    if (!thumb.isNullOrBlank()) {
                        SmartImage(
                            model = "data:image/jpeg;base64,$thumb",
                            contentDescription = stringResource(R.string.chat_pending_video_cd),
                            modifier = Modifier.fillMaxSize(),
                        )
                    } else {
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .background(MaterialTheme.colorScheme.surfaceVariant),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = MuseIcons.video,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(MuseIconSizes.iconLarge),
                            )
                        }
                    }
                    // 中央播放图标,提示这是视频而非图片
                    Box(
                        modifier = Modifier
                            .align(Alignment.Center)
                            .size(MuseIconSizes.iconVideo)
                            .clip(CircleShape)
                            .background(MaterialTheme.colorScheme.scrim.copy(alpha = 0.45f)),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = MuseIcons.play,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onPrimary,
                            modifier = Modifier.size(MuseIconSizes.iconMedium),
                        )
                    }
                    // 移除按钮(同图片预览,触摸目标 48dp,Icon 居中)
                    val removeVideoInteractionSource = remember { MutableInteractionSource() }
                    val isRemoveVideoPressed by removeVideoInteractionSource.collectIsPressedAsState()
                    val removeVideoBgColor by animateColorAsState(
                        targetValue = if (isRemoveVideoPressed) {
                            MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.3f)
                        } else {
                            MaterialTheme.colorScheme.surface.copy(alpha = 0.85f)
                        },
                        animationSpec = MuseMotion.tween(MuseAnimation.TACTILE_MS, easing = MuseAnimation.EaseOutCubic),
                        label = "removeVideoBg",
                    )
                    Box(
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .size(MuseIconSizes.touchTarget)
                            .clip(CircleShape)
                            .background(removeVideoBgColor)
                            .clickable(
                                interactionSource = removeVideoInteractionSource,
                                indication = null,
                            ) { onRemovePendingVideo() },
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = MuseIcons.x,
                            contentDescription = stringResource(R.string.chat_remove_video_cd),
                            tint = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.size(MuseIconSizes.iconSmall),
                        )
                    }
                }
                // 右侧显示视频元信息:时长 + 分辨率,帮助用户确认附件
                Column {
                    Text(
                        text = formatVideoDuration(va.durationMs),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    if (va.width > 0 && va.height > 0) {
                        Text(
                            text = "${va.width}x${va.height}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.outline,
                        )
                    }
                }
            }
        }

        // 引用回复:输入框上方显示被引用消息摘要
        // v1.0.72: 移除引用编辑功能(编辑后引用块会固定在输入栏的 bug,编辑本身没什么用)
        // v1.0.72 fix: 整个引用块可点击清除(用户反馈"叉点不下去" — X 太小且可能被点击拦截,
        //   点引用块任意位置都清除引用,降低操作难度)
        replyingTo?.let { msg ->
            // v1.0.72: 引用块做回岛样式(实色背景 + 圆角),输入框透明已解决白块
            io.zer0.muse.ui.common.surface.MuseIsland(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp, vertical = 2.dp)
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = onClearReply,
                    ),
                backgroundAlpha = 1f,
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(MusePaddings.bubbleInner),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(
                                if (msg.role == MessageRole.USER) {
                                    R.string.quote_label_user
                                } else {
                                    R.string.quote_label_assistant
                                },
                            ),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        Text(
                            // v2.6.8: 引用预览走展示出口，否则卡片消息会把 JSON 尾巴漏到输入框上方。
                            text = io.zer0.muse.transformer.InternalMarkupSanitizer.displayContent(msg.content),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    // v1.0.72: 清除引用按钮 — 加大点击区(48dp) + 图标更大更清晰
                    Box(
                        modifier = Modifier
                            .size(48.dp)
                            .clip(RoundedCornerShape(MuseCornerRadius.BUTTON.dp))
                            .clickable(
                                interactionSource = remember { MutableInteractionSource() },
                                indication = null,
                                onClick = onClearReply,
                            ),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = MuseIcons.x,
                            contentDescription = stringResource(R.string.quote_clear),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(22.dp),
                        )
                    }
                }
            }
        }

        // v0.34: 绘图模式参数面板(临时覆盖设置默认值)
        if (isDrawMode) {
            ImageGenParamsPanel(
                params = imageGenParams,
                onParamsChange = onImageGenParamsChange,
                onOpenStudio = callbacks.onOpenMediaStudio,
            )
        }

        // v1.0.53: 思考强度胶囊已合并到加号菜单的"深度思考"开关 —
        // 点击 toggle 开关,长按循环切换级别 (LOW → MED → HIGH → XHIGH)。

        // 主输入栏: 圆角容器
        // v1.0.72: 做回岛样式 — 实色背景 + 圆角 + 阴影(用户反馈完全透明太裸);
        //   输入框本身保持透明,避免实色容器叠成"白块"
        // v2.0 修复(用户反馈: 浅色主题下输入岛与背景对比过弱):
        //   填充色向 onSurface 混色加深一档,浅色自动加深/深色自动提亮,与 MuseTextField 同口径。
        // v2.5.0: 液态玻璃 — 开关开启且 hazeState 可用时,输入岛用背景模糊替代实色。
        val islandBaseColor = androidx.compose.ui.graphics.lerp(
            MaterialTheme.colorScheme.surfaceVariant,
            MaterialTheme.colorScheme.onSurface,
            0.06f,
        )
        val islandModifier: Modifier = if (state.glassActive && state.glassConfig.enabled) {
            // v2.6: 输入岛玻璃 —— 统一由 glassSurfaceModifier 决策(backdrop/liquid 真玻璃或降级假玻璃)
            io.zer0.muse.ui.theme.glassSurfaceModifier(
                shape = MuseShapes.pill,
                surfaceColor = islandBaseColor,
                config = state.glassConfig,
                backdrop = io.zer0.muse.ui.theme.LocalLayerBackdrop.current,
                waterState = io.zer0.muse.ui.theme.LocalWaterGlassState.current,
            )
        } else {
            Modifier
        }
        Surface(
            color = if (state.glassActive && state.glassConfig.enabled) Color.Transparent else islandBaseColor,
            // v2.4.5 (参考图对齐): 输入岛改为真胶囊(圆角 = 半高) + 去掉投影,
            // 视觉更轻、更紧凑;高度由行内 48dp 触控区决定。
            shape = MuseShapes.pill,
            tonalElevation = MuseElevation.low,
            modifier = islandModifier.fillMaxWidth(),
        ) {
            // v0.52: @mention 高亮转换(把 @文档名 染为 primary 色,提示引用了知识库)
            val mentionColor = MaterialTheme.colorScheme.primary
            val mentionTransform = remember(mentionColor) { MentionHighlightTransformation(mentionColor) }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    // v2.4.5 (参考图对齐): 内边距收紧到 6dp;行高不再额外加垂直 padding,
                    // 胶囊高度由内部按钮的 48dp 触控区决定,视觉上更紧凑。
                    .padding(
                        horizontal = MusePaddings.inputIslandInnerHorizontal,
                        vertical = MusePaddings.inputIslandRowVertical,
                    ),
                // 整行不再挂长按手势：它会覆盖麦克风区域，和麦克风的长按抢手势，
                // 表现为「长按说话却弹出全屏输入菜单」，且谁赢取决于触摸落点（看运气）。
                // 全屏输入入口改到「+」菜单里，麦克风区域由自己的 pointerInput 独占。
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(MusePaddings.tightGap),
            ) {
                // v0.44: Sheet 状态声明(右侧 Add 按钮触发,弹层锚定在按钮自身)
                Box(modifier = Modifier.size(MuseIconSizes.touchTarget)) {
                    var showToolSheet by remember { mutableStateOf(false) }
                    val context = LocalContext.current
                    // 左侧: + 号按钮 → 点击弹工具底部栏;长按展开/收起快捷工具栏(F-3)
                    // F-3: 用 combinedClickable 同时承载单击(弹 Sheet)与长按(切快捷工具栏)。
                    Box(
                        modifier = Modifier
                            .size(MuseIconSizes.touchTarget)
                            .combinedClickable(
                                enabled = !isStreaming,
                                onClick = {
                                    MuseHaptics.light(hapticFeedback)
                                    showToolSheet = true
                                },
                                onLongClick = {
                                    // combinedClickable 已用 enabled 禁用流式态,这里再判断兜底一次
                                    if (!isStreaming) {
                                        MuseHaptics.medium(hapticFeedback)
                                        quickBarExpanded = !quickBarExpanded
                                        // 每次长按给出 Toast 反馈(onLongClick 每手势只触发一次)
                                        MuseToast.show(
                                            context.getString(
                                                if (quickBarExpanded) R.string.chat_quickbar_hint_on else R.string.chat_quickbar_hint_off,
                                            ),
                                        )
                                    }
                                },
                            ),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = MuseIcons.plus,
                            contentDescription = stringResource(R.string.chat_tools_cd),
                            // v1.79 (L-I7): 禁用态降低 alpha,提供视觉反馈
                            // F-3: 快捷工具栏展开时加号高亮为 primary 色,提供可见反馈
                            tint = when {
                                isStreaming -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.38f)
                                quickBarExpanded -> MaterialTheme.colorScheme.primary
                                else -> MaterialTheme.colorScheme.onSurfaceVariant
                            },
                            modifier = Modifier.size(MuseIconSizes.iconMedium),
                        )
                    }
                    if (showToolSheet) {
                        val deepThinkingLabel = stringResource(R.string.chat_deep_thinking_cd)
                        val deepThinkingTitle = if (isDeepThinkingEnabled) {
                            // 等级名与助手设置页同一套词汇与资源:此前这里是裸中文字面量,
                            // 非中文环境加号菜单会显示「深度思考 · 高」。
                            val levelLabel = stringResource(reasoningLevelLabelRes(deepThinkingLevel))
                            "$deepThinkingLabel · $levelLabel"
                        } else {
                            deepThinkingLabel
                        }
                        val toolEntries = buildList {
                            add(
                                ToolEntry(
                                    // v2.x: 联网搜索图标修正为 globe(原 languages 是翻译语义)
                                    icon = MuseIcons.globe,
                                    title = stringResource(R.string.chat_web_search_cd),
                                    titleRes = R.string.chat_web_search_cd,
                                    isActive = isWebSearchEnabled,
                                    showArrow = false,
                                    onClick = {
                                        MuseHaptics.light(hapticFeedback)
                                        onToggleWebSearch()
                                    },
                                ),
                            )
                            add(
                                ToolEntry(
                                    icon = MuseIcons.brain,
                                    title = deepThinkingTitle,
                                    titleRes = R.string.chat_deep_thinking_cd,
                                    isActive = isDeepThinkingEnabled,
                                    showArrow = false,
                                    onClick = {
                                        MuseHaptics.light(hapticFeedback)
                                        onToggleDeepThinking()
                                    },
                                    onLongClick = {
                                        // v2.x: 换等级用更重触感 + title 随等级即时更新(可见反馈)
                                        MuseHaptics.medium(hapticFeedback)
                                        onCycleDeepThinkingLevel()
                                    },
                                ),
                            )
                            // 全屏输入：原来挂在「长按输入栏」上，会和麦克风长按抢手势，
                            // 移到「+」菜单后既保留了入口，也不再干扰录音。
                            add(
                                ToolEntry(
                                    icon = MuseIcons.maximize,
                                    title = stringResource(R.string.chat_input_action_fullscreen),
                                    subtitle = stringResource(R.string.chat_input_action_fullscreen_subtitle),
                                    onClick = {
                                        MuseHaptics.light(hapticFeedback)
                                        showToolSheet = false
                                        expanded = true
                                    },
                                ),
                            )
                            add(
                                ToolEntry(
                                    icon = MuseIcons.paperclip,
                                    title = stringResource(R.string.chat_tool_attachment),
                                    titleRes = R.string.chat_tool_attachment,
                                    onClick = {
                                        MuseHaptics.light(hapticFeedback)
                                        showToolSheet = false
                                        onPickDocument()
                                    },
                                ),
                            )
                            add(
                                ToolEntry(
                                    icon = MuseIcons.book,
                                    title = stringResource(R.string.chat_tool_knowledge),
                                    titleRes = R.string.chat_tool_knowledge,
                                    subtitle = stringResource(R.string.chat_tool_knowledge_subtitle),
                                    onClick = {
                                        MuseHaptics.light(hapticFeedback)
                                        showToolSheet = false
                                        onPickKnowledge()
                                    },
                                ),
                            )
                            add(
                                ToolEntry(
                                    icon = MuseIcons.book,
                                    title = stringResource(R.string.chat_prompt_templates_title),
                                    subtitle = stringResource(R.string.chat_tool_prompt_template_subtitle),
                                    onClick = {
                                        MuseHaptics.light(hapticFeedback)
                                        showToolSheet = false
                                        onOpenPromptTemplates()
                                    },
                                ),
                            )
                            add(
                                ToolEntry(
                                    icon = MuseIcons.wrench,
                                    title = stringResource(R.string.chat_tool_skills),
                                    subtitle = stringResource(R.string.chat_tool_skills_subtitle),
                                    onClick = {
                                        MuseHaptics.light(hapticFeedback)
                                        showToolSheet = false
                                        onOpenSkills()
                                    },
                                ),
                            )
                            add(
                                ToolEntry(
                                    icon = MuseIcons.brush,
                                    title = stringResource(R.string.chat_tool_draw_mode),
                                    subtitle = if (isDrawMode) {
                                        stringResource(
                                            R.string.chat_tool_draw_mode_subtitle_on,
                                        )
                                    } else {
                                        stringResource(R.string.chat_tool_draw_mode_subtitle)
                                    },
                                    isActive = isDrawMode,
                                    showArrow = !isDrawMode,
                                    onClick = {
                                        MuseHaptics.light(hapticFeedback)
                                        showToolSheet = false
                                        onToggleDrawMode()
                                    },
                                ),
                            )
                            if (assistants.isNotEmpty()) {
                                add(
                                    ToolEntry(
                                        // 委托是把活儿交给另一个助手,与"群组/成员"不是一回事;
                                        // 进程列表里 delegate/subagent/agent 早已画成 robot,这里同一口径。
                                        icon = MuseIcons.robot,
                                        title = stringResource(R.string.chat_delegate_action),
                                        subtitle = stringResource(R.string.chat_tool_delegate_subtitle),
                                        onClick = {
                                            MuseHaptics.light(hapticFeedback)
                                            showToolSheet = false
                                            onDelegateToAssistant()
                                        },
                                    ),
                                )
                            }
                            if (showRestartContext) {
                                add(
                                    ToolEntry(
                                        icon = MuseIcons.refresh,
                                        title = stringResource(R.string.chat_tool_restart_context),
                                        subtitle = stringResource(R.string.chat_tool_restart_context_subtitle),
                                        onClick = {
                                            MuseHaptics.light(hapticFeedback)
                                            showToolSheet = false
                                            onRestartContext()
                                        },
                                    ),
                                )
                            }
                        }
                        MuseToolSheet(
                            context = context,
                            hapticFeedback = hapticFeedback,
                            onPickImage = { asOcr ->
                                showToolSheet = false
                                onPickImage(asOcr)
                            },
                            onPickGalleryImage = { uri ->
                                showToolSheet = false
                                onPickGalleryImage(uri)
                            },
                            entries = toolEntries,
                            onDismiss = { showToolSheet = false },
                        )
                    }
                }

                // v2.4.5 fix: 斜杠命令候选(输入 / 开头且未含空格时显示在输入岛上方)
                if (slashMatches.isNotEmpty() && !isStreaming) {
                    SlashCommandSuggestions(
                        commands = slashMatches,
                        onPick = { cmd -> onTextChanged("/${cmd.command} ") },
                    )
                }

                // v1.0.47 P5-4: 抽取 MessageInputField 子组件,隔离输入框高频重组,
                // 避免 onValueChange 触发整个 InputBar(含工具 Sheet/图片预览等)重组。
                MessageInputField(
                    text = text,
                    isStreaming = isStreaming,
                    isDrawMode = isDrawMode,
                    enterToSend = enterToSend,
                    showExpandButton = showExpandButton,
                    focusRequester = focusRequester,
                    mentionTransform = mentionTransform,
                    pasteAsFileEnabled = pasteAsFileEnabled,
                    pasteAsFileThreshold = pasteAsFileThreshold,
                    onTextChanged = onTextChanged,
                    onSend = onSend,
                    onNavigateInputHistory = onNavigateInputHistory,
                    onAddPastedTextAsDocument = onAddPastedTextAsDocument,
                    onExpand = { expanded = true },
                )

                // 右侧: 麦克风(空文本且无待发图片时) / 发送(有文本时) / 停止(流式中) / 插话(流式中输入非空)
                var lastSendUptimeMs by remember { mutableStateOf(0L) }
                var lastStreamActionMs by remember { mutableStateOf(0L) }
                val canInterject = text.isNotBlank() || pendingImages.isNotEmpty() || pendingVideo != null
                if (isStreaming && !canInterject && !isRecording) {
                    // 停止生成:红色实心圆形按钮,白色停止图标
                    val stopInteractionSource = remember { MutableInteractionSource() }
                    val isStopPressed by stopInteractionSource.collectIsPressedAsState()
                    val stopScale by animateFloatAsState(
                        targetValue = if (isStopPressed) 0.9f else 1f,
                        animationSpec = MuseMotion.tween(MuseAnimation.FAST_MS),
                        label = "stopScale",
                    )
                    Box(
                        modifier = Modifier
                            .size(MuseIconSizes.touchTarget)
                            .clickable(
                                interactionSource = stopInteractionSource,
                                indication = null,
                                onClick = {
                                    // 发送切停止同位切换保护：450ms 冷却避免双击发送把刚发出的请求停掉
                                    if (android.os.SystemClock.uptimeMillis() - lastSendUptimeMs < 450L) return@clickable
                                    MuseHaptics.medium(hapticFeedback)
                                    onStop()
                                },
                            ),
                        contentAlignment = Alignment.Center,
                    ) {
                        Box(
                            modifier = Modifier
                                .size(MuseIconSizes.stopButton)
                                .graphicsLayer {
                                    scaleX = stopScale
                                    scaleY = stopScale
                                }
                                .clip(CircleShape)
                                .background(MaterialTheme.colorScheme.error),
                            contentAlignment = Alignment.Center,
                        ) {
                            if (isWaitingFirstToken) {
                                MuseSpinner(
                                    size = MuseIconSizes.iconSmallTiny,
                                    color = MaterialTheme.colorScheme.onError,
                                )
                            } else {
                                Icon(
                                    imageVector = MuseIcons.square,
                                    contentDescription = stringResource(R.string.chat_stop_generation_cd),
                                    tint = MaterialTheme.colorScheme.onError,
                                    modifier = Modifier.size(MuseIconSizes.iconSmall),
                                )
                            }
                        }
                    }
                } else if (isStreaming && !isRecording) {
                    // A8 + B2: 流式中输入非空时,右侧为「入队」+「插话」双按钮 —
                    // 入队不打断生成,插话打断当前生成并重定向。
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(MuseSpacing.sm),
                    ) {
                        // B2 入队按钮:把当前输入加入待发送队列(不打断生成),发送按钮位左侧新增。
                        val enqueueInteractionSource = remember { MutableInteractionSource() }
                        val enqueuePressed by enqueueInteractionSource.collectIsPressedAsState()
                        val enqueueScale by animateFloatAsState(
                            targetValue = if (enqueuePressed) 0.9f else 1f,
                            animationSpec = MuseMotion.tween(MuseAnimation.FAST_MS),
                            label = "enqueueScale",
                        )
                        Box(
                            modifier = Modifier
                                .size(MuseIconSizes.touchTarget)
                                .clickable(
                                    interactionSource = enqueueInteractionSource,
                                    indication = null,
                                    enabled = true,
                                    onClick = {
                                        val now = android.os.SystemClock.uptimeMillis()
                                        if (now - lastStreamActionMs < 350L) return@clickable
                                        lastStreamActionMs = now
                                        MuseHaptics.medium(hapticFeedback)
                                        onEnqueuePending()
                                    },
                                ),
                            contentAlignment = Alignment.Center,
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(MuseIconSizes.stopButton)
                                    .graphicsLayer {
                                        scaleX = enqueueScale
                                        scaleY = enqueueScale
                                    }
                                    .clip(CircleShape)
                                    .background(MaterialTheme.colorScheme.surfaceContainerHigh),
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(
                                    imageVector = MuseIcons.stack,
                                    contentDescription = stringResource(R.string.chat_pending_enqueue_cd),
                                    tint = MaterialTheme.colorScheme.onSurface,
                                    modifier = Modifier.size(MuseIconSizes.iconSmall),
                                )
                            }
                        }
                        // A8 插话按钮:打断当前生成并重定向(发送按钮位置,主色纸飞机)。
                        val interjectInteractionSource = remember { MutableInteractionSource() }
                        val interjectPressed by interjectInteractionSource.collectIsPressedAsState()
                        val interjectScale by animateFloatAsState(
                            targetValue = if (interjectPressed) 0.9f else 1f,
                            animationSpec = MuseMotion.tween(MuseAnimation.FAST_MS),
                            label = "interjectScale",
                        )
                        Box(
                            modifier = Modifier
                                .size(MuseIconSizes.touchTarget)
                                .clickable(
                                    interactionSource = interjectInteractionSource,
                                    indication = null,
                                    enabled = true,
                                    onClick = {
                                        val now = android.os.SystemClock.uptimeMillis()
                                        if (now - lastStreamActionMs < 350L) return@clickable
                                        lastStreamActionMs = now
                                        MuseHaptics.medium(hapticFeedback)
                                        onInterject()
                                    },
                                ),
                            contentAlignment = Alignment.Center,
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(MuseIconSizes.stopButton)
                                    .graphicsLayer {
                                        scaleX = interjectScale
                                        scaleY = interjectScale
                                    }
                                    .clip(CircleShape)
                                    .background(MuseActionColors.container),
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(
                                    imageVector = MuseIcons.send,
                                    contentDescription = stringResource(R.string.chat_interject_cd),
                                    tint = MuseActionColors.content,
                                    modifier = Modifier.size(MuseIconSizes.iconSmall),
                                )
                            }
                        }
                    }
                } else if (isRecording || (text.isBlank() && pendingImages.isEmpty() && pendingVideo == null && showMic)) {
                    // v1.26: 麦克风统一为长按说话 + 上滑取消(不再区分 API/Vosk 路径,
                    //   由 ChatScreen 在 onStartRecording/onStopRecording/onCancelRecording 回调里
                    //   决定使用哪个识别器;InputBar 只负责手势交互)
                    val pulseScale by animateFloatAsState(
                        targetValue = if (isRecording && !reducedMotion) 1.25f else 1f,
                        animationSpec = if (isRecording && !reducedMotion) {
                            infiniteRepeatable(
                                animation = MuseMotion.tween(MuseAnimation.LOOP_NORMAL_MS, easing = FastOutSlowInEasing),
                                repeatMode = RepeatMode.Reverse,
                            )
                        } else {
                            MuseMotion.tween(MuseAnimation.TACTILE_MS)
                        },
                        label = "micPulse",
                    )
                    // v1.79 (H-I2): 用 rememberUpdatedState 包装回调,
                    // 避免 pointerInput(Unit) 捕获过期 lambda(key 不变时不重组)
                    // 短按提示文案在组合期解析：pointerInput 的 lambda 不是 Composable，
                    // 那里取不到 stringResource。
                    val holdToRecordHint = stringResource(R.string.chat_hold_to_record_hint)
                    val currentOnStart by rememberUpdatedState(onStartRecording)
                    val currentOnStop by rememberUpdatedState(onStopRecording)
                    val currentOnCancel by rememberUpdatedState(onCancelRecording)
                    Box(
                        modifier = Modifier
                            .size(MuseIconSizes.touchTarget)
                            .pointerInput(Unit) {
                                // 用 detectTapGestures(onPress) 而不是手写 awaitPointerEventScope：
                                // onPress 由 Compose 保证在按下时立即回调、松手/取消时挂起返回，
                                // 不需要自己判断「按够久了没有」，也不受事件消费状态影响。
                                // 之前的写法在手指按住不动时永远阻塞在 awaitPointerEvent()，
                                // 时间判断执行不到，必须动一下手指才触发 —— 这就是「点很多次才成功」。
                                val slideThresholdPx = MuseIconSizes.touchTarget.toPx()
                                detectTapGestures(
                                    onPress = { offset ->
                                        // 最短按住阈值（200ms）：轻点误触不启动录音也不提交空语音
                                        var armed = false
                                        var aborted = false
                                        var slideCancelled = false
                                        awaitPointerEventScope {
                                            val deadline = android.os.SystemClock.uptimeMillis() + 200L
                                            while (!aborted) {
                                                val now = android.os.SystemClock.uptimeMillis()
                                                if (!armed && now >= deadline) {
                                                    armed = true
                                                    break
                                                }
                                                val event = withTimeoutOrNull(
                                                    (deadline - now).coerceAtLeast(16L),
                                                ) { awaitPointerEvent() }
                                                if (event == null) {
                                                    armed = true
                                                    break
                                                }
                                                val change = event.changes.firstOrNull()
                                                if (change == null || !change.pressed || change.isConsumed) {
                                                    aborted = true
                                                } else if (offset.y - change.position.y > slideThresholdPx) {
                                                    slideCancelled = true
                                                    aborted = true
                                                }
                                            }
                                            if (armed && !aborted) {
                                                val started = currentOnStart()
                                                if (started) {
                                                    MuseHaptics.medium(hapticFeedback)
                                                    while (true) {
                                                        val event = awaitPointerEvent()
                                                        val change = event.changes.firstOrNull() ?: break
                                                        if (offset.y - change.position.y > slideThresholdPx) {
                                                            slideCancelled = true
                                                            break
                                                        }
                                                        if (!change.pressed || change.changedToUp()) break
                                                    }
                                                    if (slideCancelled) {
                                                        currentOnCancel()
                                                        showCancelledHint = true
                                                    } else {
                                                        currentOnStop()
                                                    }
                                                }
                                            } else if (aborted && !slideCancelled) {
                                                io.zer0.muse.ui.common.feedback.MuseToast.show(holdToRecordHint)
                                            }
                                        }
                                    },
                                )
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                        val recognizingCd = stringResource(R.string.chat_recognizing_cd)
                        val recordingCd = stringResource(R.string.chat_recording_cd)
                        val holdToRecordCd = stringResource(R.string.chat_hold_to_record_cd)
                        when {
                            // v1.91: Stopping(收尾中)显示 loading,流式模式下 Listening 期间已有结果回填
                            asrStatus == ASRStatus.Stopping -> MuseSpinner(
                                modifier = Modifier
                                    .semantics { contentDescription = recognizingCd },
                                size = MuseIconSizes.iconMedium,
                            )
                            // 任务 1: Reconnecting(断网重连中)显示 loading,提示用户网络恢复中
                            asrStatus == ASRStatus.Reconnecting -> MuseSpinner(
                                modifier = Modifier
                                    .semantics { contentDescription = recognizingCd },
                                size = MuseIconSizes.iconMedium,
                            )
                            isRecording -> Icon(
                                imageVector = MuseIcons.microphone,
                                contentDescription = recordingCd,
                                tint = MaterialTheme.colorScheme.error,
                                modifier = Modifier
                                    .size(MuseIconSizes.iconMedium)
                                    .scale(pulseScale),
                            )
                            else -> Box(
                                // v2.4.5 (参考图对齐): 麦克风改为浅色圆底 + 图标。
                                modifier =
                                Modifier
                                    .size(MuseIconSizes.stopButton)
                                    .clip(CircleShape)
                                    .background(MuseActionColors.neutralContainer),
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(
                                    imageVector = MuseIcons.microphone,
                                    contentDescription = holdToRecordCd,
                                    tint = MuseActionColors.mutedContent,
                                    modifier = Modifier.size(MuseIconSizes.iconSmall),
                                )
                            }
                        }
                    }
                } else {
                    // 发送按钮:月桂绿实心圆形按钮,白色纸飞机图标
                    val sendInteractionSource = remember { MutableInteractionSource() }
                    val sendPressed by sendInteractionSource.collectIsPressedAsState()
                    val sendScale by animateFloatAsState(
                        targetValue = if (sendPressed) 0.9f else 1f,
                        animationSpec = MuseMotion.tween(MuseAnimation.FAST_MS),
                        label = "sendScale",
                    )
                    val canSend = text.isNotBlank() || pendingImages.isNotEmpty() || pendingDocuments.isNotEmpty() || pendingVideo != null
                    Box(
                        modifier = Modifier
                            .size(MuseIconSizes.touchTarget)
                            .clickable(
                                interactionSource = sendInteractionSource,
                                indication = null,
                                enabled = canSend,
                                onClick = {
                                    lastSendUptimeMs = android.os.SystemClock.uptimeMillis()
                                    MuseHaptics.medium(hapticFeedback)
                                    onSend()
                                },
                            ),
                        contentAlignment = Alignment.Center,
                    ) {
                        Box(
                            modifier =
                            Modifier
                                // v2.4.5 (参考图对齐): 发送键视觉圆收小到与右侧键一致。
                                .size(MuseIconSizes.stopButton)
                                .graphicsLayer {
                                    scaleX = sendScale
                                    scaleY = sendScale
                                }
                                .clip(CircleShape)
                                .background(
                                    // UI-FIX A: 可发送=实心，不可发送=不透明中性底（不再用 38% 半透明主色）
                                    if (canSend) {
                                        MuseActionColors.container
                                    } else {
                                        MuseActionColors.neutralContainer
                                    },
                                ),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                // v2.6.4: 发送键改回纸飞机（用户反馈：上箭头不是要的效果）。
                                imageVector = MuseIcons.send,
                                contentDescription = stringResource(R.string.action_send),
                                tint = if (canSend) MuseActionColors.content else MuseActionColors.mutedContent,
                                modifier = Modifier.size(MuseIconSizes.iconSmall),
                            )
                        }
                    }
                }
            }
        }

        // 录音/识别/取消状态提示条
        // v1.91: Stopping(收尾中)显示 loading;isRecording 含 Connecting/Listening/Stopping/Reconnecting,
        // 但 Stopping/Reconnecting 优先匹配到 LoadingDots,Listening/Connecting 才走波形分支
        if (isRecording || asrStatus == ASRStatus.Stopping ||
            (asrStatus == ASRStatus.Error && !asrErrorMessage.isNullOrBlank()) || showCancelledHint
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = MusePaddings.tightGap),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                when {
                    asrStatus == ASRStatus.Stopping -> LoadingDots(text = stringResource(R.string.voice_recognizing))
                    // 任务 1: Reconnecting(断网重连中)显示"网络异常,正在重连…",提示用户网络问题
                    asrStatus == ASRStatus.Reconnecting -> LoadingDots(text = stringResource(R.string.voice_reconnecting))
                    // v1.0.4 (P2): Connecting 阶段尚未开始录音,显示"正在连接识别服务…"而不是空白波形
                    // (isRecording 包含 Connecting,必须先短路匹配 Connecting 才能落到正确的分支)
                    asrStatus == ASRStatus.Connecting -> LoadingDots(text = stringResource(R.string.voice_connecting))
                    asrStatus == ASRStatus.Error -> Text(
                        text = asrErrorMessage ?: stringResource(R.string.chat_recording_start_failed),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                    isRecording -> {
                        RecordingWaveform(amplitudes = recordingAmplitudes)
                        Spacer(modifier = Modifier.width(MusePaddings.contentGap))
                        Text(
                            text = stringResource(R.string.voice_release_to_recognize),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    showCancelledHint -> Text(
                        text = stringResource(R.string.chat_cancelled),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

/**
 * 录音波形条:把最近振幅历史渲染成竖条。
 * v1.91: 振幅改为归一化 Float(0-1f),无需再除以 32768。
 */
/**
 * v0.52: @mention 高亮转换。
 *
 * 知识库选中后输入框插入 "@文档名" 纯文本(见 ChatScreen 知识库 sheet),
 * 此 VisualTransformation 在显示层把 "@文档名" 染为 primary 色 + 中粗体,
 * 作为引用知识库的视觉提示。不改动底层文本(发送内容不变)。
 *
 * 匹配规则:`@` 后跟中文/英文/数字/下划线序列。
 */
internal class MentionHighlightTransformation(
    private val highlightColor: Color,
) : VisualTransformation {
    override fun filter(text: AnnotatedString): TransformedText {
        // v1.79 (L-I5): 收紧正则,仅匹配 @后跟中文/英文/数字/下划线,避免误高亮邮箱等
        // v1.131: Regex 提为文件级常量 MENTION_HIGHLIGHT_REGEX,避免每次 filter 重组都新建。
        if (!text.text.contains('@')) {
            return TransformedText(text, OffsetMapping.Identity)
        }
        val builder = AnnotatedString.Builder(text.text)
        MENTION_HIGHLIGHT_REGEX.findAll(text.text).forEach { match ->
            builder.addStyle(
                SpanStyle(color = highlightColor, fontWeight = FontWeight.Medium),
                match.range.first,
                match.range.last + 1,
            )
        }
        return TransformedText(builder.toAnnotatedString(), OffsetMapping.Identity)
    }
}

/**
 * 视频时长格式化:毫秒 → "M:SS"(超过 1 小时则 "H:MM:SS")。
 * 仅用于 UI 预览,无业务逻辑依赖。
 */
private fun formatVideoDuration(durationMs: Long): String {
    if (durationMs <= 0L) return "0:00"
    val totalSec = durationMs / 1000
    val h = totalSec / 3600
    val m = (totalSec % 3600) / 60
    val s = totalSec % 60
    return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%d:%02d".format(m, s)
}

/**
 * v2.6.13: 附件芯片的副标题。
 *
 * 普通附件已改为「原件落工作区 + 消息里一行引用」，正文不再读进来，所以优先显示
 * 文件大小；纯文本附件（读到了正文）才显示字数，两者都没有时退到引用路径末段。
 */
@Composable
private fun docChipSubtitle(doc: io.zer0.muse.ui.chat.PendingDocument): String {
    val subtitle = when {
        doc.charCount > 0 -> stringResource(R.string.chat_doc_char_count, doc.charCount)
        doc.sizeBytes > 0 -> io.zer0.common.FileSizeFormatter.format(doc.sizeBytes)
        else -> doc.workspacePath.orEmpty()
    }
    return subtitle
}

/**
 * v1.0.47 P5-4: 消息输入框子组件 — 渲染隔离。
 *
 * 从 [InputBar] 抽取的独立 Composable,封装:
 *  - 草稿标记
 *  - TextField(含 @mention 高亮、回车发送、箭头历史导航)
 *  - 长文本粘贴检测 + 转文件对话框
 *  - 展开按钮(全屏输入)
 *  - Token 计数按钮(仅 tokenEstimateEnabled 时)
 *
 * 渲染隔离原理:
 *  - Compose 编译器对参数稳定的 Composable 生成 skippable 代码
 *  - 当 InputBar 其他参数变化(如 toolCallCompleted/isStreaming)时,
 *    只要 MessageInputField 的参数未变,它不会被重新组合
 *  - 反之,当 text 变化时,只有本组件重组,InputBar 中的工具 Sheet/
 *    图片预览/文档芯片等(已抽取为独立 Composable 或 if 块)不受影响
 *
 * 内部状态(粘贴检测)随组件生命周期管理,切会话时随 InputBar 重组自动重置。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun RowScope.MessageInputField(
    text: String,
    isStreaming: Boolean,
    isDrawMode: Boolean,
    enterToSend: Boolean,
    showExpandButton: Boolean,
    focusRequester: FocusRequester,
    mentionTransform: VisualTransformation,
    pasteAsFileEnabled: Boolean,
    pasteAsFileThreshold: Int,
    onTextChanged: (String) -> Unit,
    onSend: () -> Unit,
    onNavigateInputHistory: (Int) -> Unit,
    onAddPastedTextAsDocument: (String) -> Unit,
    onExpand: () -> Unit,
) {
    // ── 长文本粘贴检测状态 ──────────────────────────────────────────
    // v1.0.47 P5-2: 记录上一次输入文本,用于判断是否为大段粘贴
    var prevInputText by remember { mutableStateOf(text) }
    // 待确认的粘贴内容(newText=完整新文本, inserted=提取出的粘贴片段)
    var pendingPaste by remember { mutableStateOf<Pair<String, String>?>(null) }

    /**
     * 输入变化处理,拦截大段粘贴。
     * 检测到粘贴(新增字符数 >= [pasteAsFileThreshold])时暂存待确认,弹窗让用户选择
     * 「作为文件附加」或「直接粘贴」,而非直接塞入输入框。
     */
    fun handleInputChange(newText: String) {
        // v1.0.74 fix: 超过上限静默丢弃,用户以为打字没反应;改为截断继续写入
        if (newText.length > INPUT_TEXT_MAX_LENGTH) {
            val truncated = newText.take(INPUT_TEXT_MAX_LENGTH)
            if (truncated == prevInputText) return
            prevInputText = truncated
            onTextChanged(truncated)
            return
        }
        val delta = newText.length - prevInputText.length
        if (pasteAsFileEnabled && delta >= pasteAsFileThreshold && pendingPaste == null) {
            val inserted = extractInsertedSegment(prevInputText, newText)
            if (inserted.length >= pasteAsFileThreshold) {
                pendingPaste = newText to inserted
                return // 不立即更新 text,等用户选择
            }
        }
        prevInputText = newText
        onTextChanged(newText)
    }

    // 外部清空输入(发送/切会话/历史导航)时同步 prevInputText,避免误判
    LaunchedEffect(text) {
        if (pendingPaste == null) prevInputText = text
    }

    // ── 草稿标记 ─────────────────────────────────────────────────────
    // v2.6.7: 已删除。草稿只负责「关应用/切会话不丢」，不在界面上留任何痕迹。
    // 用户要求：不要任何提示，也不要做特意的回复，把输入框持久化就行。

    // ── TextField ────────────────────────────────────────────────────
    // 回车键发送(enterToSend 开启时,Enter 发送,Shift+Enter 换行)
    MuseTextField(
        value = text,
        onValueChange = { handleInputChange(it) },
        // v1.0.72: 输入框背景透明 — 岛背景就是容器,避免输入框实色块叠成"白块"
        containerColor = androidx.compose.ui.graphics.Color.Transparent,
        modifier = Modifier
            .weight(1f)
            .heightIn(min = MuseIconSizes.inputMinHeight, max = MusePaddings.maxMessageFieldHeight)
            .focusRequester(focusRequester)
            .onKeyEvent { event ->
                if (enterToSend && event.nativeKeyEvent.keyCode == KeyEvent.KEYCODE_ENTER &&
                    event.nativeKeyEvent.action == KeyEvent.ACTION_DOWN &&
                    (event.nativeKeyEvent.metaState and KeyEvent.META_SHIFT_ON) == 0
                ) {
                    if (text.isNotBlank() && !isStreaming) {
                        onSend()
                    }
                    true
                } else if (event.nativeKeyEvent.action == KeyEvent.ACTION_DOWN &&
                    event.nativeKeyEvent.keyCode == KeyEvent.KEYCODE_DPAD_UP &&
                    // 审计修复 (8.6): 多行文本时放行给光标移动,不劫持为历史导航
                    !text.contains('\n')
                ) {
                    // 上箭头 → 输入历史向更旧移动(仅单行输入场景)
                    onNavigateInputHistory(-1)
                    true
                } else if (event.nativeKeyEvent.action == KeyEvent.ACTION_DOWN &&
                    event.nativeKeyEvent.keyCode == KeyEvent.KEYCODE_DPAD_DOWN &&
                    // 审计修复 (8.6): 同上,多行时不劫持
                    !text.contains('\n')
                ) {
                    // 下箭头 → 输入历史向更新移动
                    onNavigateInputHistory(1)
                    true
                } else {
                    false
                }
            },
        placeholder = {
            // 空输入框必须给出可输入提示：此前完全空白，新用户不知道这里能打字。
            // 文案用短句，且有内容时自动消失，不会长期占用横向空间。
            Text(
                text = if (isDrawMode) {
                    stringResource(R.string.chat_placeholder_draw)
                } else {
                    stringResource(R.string.chat_placeholder_simple)
                },
                color = MaterialTheme.colorScheme.outline,
                style = MaterialTheme.typography.bodyLarge,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        },
        keyboardOptions = KeyboardOptions(
            imeAction = if (enterToSend) ImeAction.Send else ImeAction.Default,
        ),
        keyboardActions = KeyboardActions(
            onSend = {
                if (text.isNotBlank() && !isStreaming) {
                    onSend()
                }
            },
        ),
        visualTransformation = mentionTransform,
    )

    // ── 展开按钮(全屏输入) ──────────────────────────────────────────
    if (showExpandButton && !isStreaming) {
        MuseTactileButton(
            icon = MuseIcons.maximize,
            onClick = onExpand,
            contentDescription = stringResource(R.string.chat_expand_input_cd),
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            size = MuseIconSizes.touchTarget,
            iconSize = MuseIconSizes.iconMedium,
        )
    }

    // ── 大段粘贴确认对话框 ──────────────────────────────────────────
    val pending = pendingPaste
    if (pending != null) {
        val (fullText, inserted) = pending
        val charCount = inserted.length
        MuseDialog(
            onDismissRequest = {
                // 取消:不粘贴也不转文件,保持原输入
                pendingPaste = null
            },
            title = stringResource(R.string.chat_paste_as_file_title),
            content = {
                Text(
                    stringResource(R.string.chat_paste_as_file_msg, charCount),
                    style = MaterialTheme.typography.bodyMedium,
                )
            },
            confirmText = stringResource(R.string.chat_paste_as_file_attach),
            onConfirm = {
                onAddPastedTextAsDocument(inserted)
                prevInputText = fullText.removeRange(
                    fullText.indexOf(inserted),
                    fullText.indexOf(inserted) + inserted.length,
                )
                pendingPaste = null
            },
            dismissText = stringResource(R.string.chat_paste_as_file_paste),
            onDismiss = {
                prevInputText = fullText
                onTextChanged(fullText)
                pendingPaste = null
            },
        )
    }
}

/**
 * F-3: 快捷工具栏单项按钮(圆角小方块,激活态用 primary 色高亮)。
 */
@Composable
private fun QuickBarAction(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    contentDescription: String,
    active: Boolean,
    onClick: () -> Unit,
) {
    // v2.x: 交互动效 — 按压缩放 + 激活态颜色过渡(自绘反馈,无涟漪)
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val pressScale by animateFloatAsState(
        targetValue = if (pressed) 0.92f else 1f,
        animationSpec = MuseMotion.tween(MuseAnimation.FAST_MS),
        label = "quickBarPress",
    )
    val bgColor by animateColorAsState(
        targetValue = if (active) {
            MaterialTheme.colorScheme.primary.copy(alpha = 0.15f)
        } else {
            MaterialTheme.colorScheme.surfaceVariant
        },
        animationSpec = MuseMotion.tween(MuseAnimation.TACTILE_MS),
        label = "quickBarBg",
    )
    val fgColor by animateColorAsState(
        targetValue = if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
        animationSpec = MuseMotion.tween(MuseAnimation.TACTILE_MS),
        label = "quickBarFg",
    )
    Box(
        modifier = Modifier
            .graphicsLayer {
                scaleX = pressScale
                scaleY = pressScale
            }
            .size(40.dp)
            .clip(RoundedCornerShape(MuseCornerRadius.BUTTON.dp))
            .background(bgColor)
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                onClick = onClick,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            tint = fgColor,
            modifier = Modifier.size(MuseIconSizes.iconMedium),
        )
    }
}

/**
 * v2.4.5: 斜杠命令内联补全 — 输入 `/` 开头(未含空格)时在输入岛上方浮出候选。
 *
 * 此前 [io.zer0.muse.ui.chat.SlashCommand.allCommandNames] 只定义、从未被任何 UI 调用,
 * 用户输入 `/` 看不到任何提示;这里把命令表接回输入栏。
 * 命令描述复用既有 `slash_command_*` 资源(零新增翻译)。
 */
@Composable
private fun SlashCommandSuggestions(
    commands: List<io.zer0.muse.ui.chat.SlashCommand>,
    onPick: (io.zer0.muse.ui.chat.SlashCommand) -> Unit,
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MuseShapes.medium,
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.96f),
        tonalElevation = 2.dp,
    ) {
        Column(modifier = Modifier.padding(vertical = MusePaddings.tightGap)) {
            commands.take(6).forEach { cmd ->
                Row(
                    modifier =
                    Modifier
                        .fillMaxWidth()
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            onClick = { onPick(cmd) },
                        )
                        .padding(horizontal = MusePaddings.screen, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = stringResource(cmd.descriptionResId),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}
