package io.zer0.muse.ui.chat

import android.content.Context
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import io.zer0.common.Logger
import io.zer0.muse.R
import io.zer0.muse.ui.common.feedback.MuseToast
import io.zer0.muse.ui.common.form.MuseBottomSheet
import io.zer0.muse.ui.common.icons.MuseIcons
import io.zer0.muse.ui.theme.MuseAnimation
import io.zer0.muse.ui.theme.MuseHaptics
import io.zer0.muse.ui.theme.MuseIconSizes
import io.zer0.muse.ui.theme.MuseMotion
import io.zer0.muse.ui.theme.MusePaddings
import io.zer0.muse.ui.theme.MuseShapes
import io.zer0.muse.ui.theme.MuseSpringTier
import io.zer0.muse.ui.theme.bodyMediumStrong
import io.zer0.muse.ui.theme.pill
import io.zer0.muse.util.launchSafely
import java.io.File

/** B7-07: 加号工具面板的数据驱动条目。 */
internal data class ToolEntry(
    val icon: ImageVector,
    val title: String,
    val subtitle: String? = null,
    val isActive: Boolean = false,
    val showArrow: Boolean = true,
    val onClick: () -> Unit,
    val onLongClick: (() -> Unit)? = null,
    val titleRes: Int? = null,
)

internal fun List<ToolEntry>.findToolEntry(titleRes: Int): ToolEntry? = firstOrNull { it.titleRes == titleRes }

/**
 * v1.0.72: 输入栏加号工具面板(浮层式重写)。
 *
 * 布局(从下往上):
 *  - 顶部媒体区提供相机预览和系统照片选择器。
 *  - 功能 tab 行:相册 / 文件 / 文章(知识库) / 技能 / 委托 / 绘图(横向图标+文字)。
 *  - 工具列表:保留原有数据驱动 entries(联网搜索/深度思考/重启上下文等)。
 *
 * 相机权限:预览需要 CAMERA 权限;未授权时第一格显示相机图标,点击请求权限。
 * 拍照:点击预览格 → TakePicture contract 调系统相机,拍完图片加入待发送。
 */
@Composable
internal fun MuseToolSheet(
    context: Context,
    hapticFeedback: HapticFeedback,
    onPickImage: (Boolean) -> Unit,
    onPickGalleryImage: (Uri) -> Unit,
    entries: List<ToolEntry>,
    onDismiss: () -> Unit,
    featuredTitleRes: List<Int> = listOf(R.string.chat_web_search_cd, R.string.chat_deep_thinking_cd),
) {
    MuseBottomSheet(
        onDismissRequest = onDismiss,
        maxHeightFraction = 0.78f,
        horizontalPadding = MusePaddings.screen,
        bottomContentSpacing = 0.dp,
    ) {
        Text(
            text = stringResource(R.string.chat_tools_pick_content),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.outline,
        )

        Spacer(Modifier.height(MusePaddings.contentGap))

        // 相机预览不使用相册权限。
        val cameraPermission = android.Manifest.permission.CAMERA
        val hasCameraPermission = remember {
            ContextCompat.checkSelfPermission(context, cameraPermission) ==
                android.content.pm.PackageManager.PERMISSION_GRANTED
        }
        var cameraGranted by remember { mutableStateOf(hasCameraPermission) }
        val cameraPermissionLauncher = rememberLauncherForActivityResult(
            ActivityResultContracts.RequestPermission(),
        ) { granted -> cameraGranted = granted }

        // 拍照:系统相机 intent(TakePicture 不需要 CAMERA 权限,FileProvider 保存)
        var pendingCameraUri by remember { mutableStateOf<Uri?>(null) }
        val takePictureLauncher = rememberLauncherForActivityResult(
            ActivityResultContracts.TakePicture(),
        ) { success ->
            val uri = pendingCameraUri
            if (success && uri != null) {
                onPickGalleryImage(uri)
            }
            pendingCameraUri = null
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(AttachmentPickerTileSize)
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(MusePaddings.contentGap),
        ) {
            if (cameraGranted) {
                Box(
                    modifier = Modifier
                        .size(AttachmentPickerTileSize)
                        .clip(MuseShapes.extraLarge),
                ) {
                    CameraLivePreviewBox(
                        modifier = Modifier.fillMaxSize(),
                        onTap = {
                            MuseHaptics.light(hapticFeedback)
                            runCatching {
                                val file = File.createTempFile("muse_capture_", ".jpg", context.cacheDir)
                                val uri = FileProvider.getUriForFile(
                                    context,
                                    "${context.packageName}.fileprovider",
                                    file,
                                )
                                pendingCameraUri = uri
                                takePictureLauncher.launch(uri)
                            }.onFailure { error ->
                                Logger.w("MuseToolSheet", "启动拍照失败: ${error.message}", error)
                                MuseToast.show(context.getString(R.string.chat_camera_unavailable_hint))
                            }
                        },
                    )
                }
            } else {
                ToolMediaCard(
                    icon = MuseIcons.camera,
                    label = stringResource(R.string.chat_tool_camera),
                    modifier = Modifier.size(AttachmentPickerTileSize),
                    onClick = {
                        cameraPermissionLauncher.launchSafely(cameraPermission, context)
                    },
                )
            }

            ToolMediaCard(
                icon = MuseIcons.image,
                label = stringResource(R.string.chat_tool_photo),
                modifier = Modifier.size(AttachmentPickerTileSize),
                onClick = {
                    MuseHaptics.light(hapticFeedback)
                    onPickImage(false)
                },
            )
        }

        // v2.x: 面板内分区间距对齐设置页新标准(cardGap 20)—— 媒体区 / 工具开关 / 附件
        // 三个分区之间拉开同级的"组间距",组内仍用 contentGap 保持紧凑。
        Spacer(Modifier.height(MusePaddings.cardGap))

        // ── 第二行:核心主操作双胶囊（默认联网搜索 + 深度思考，支持调用方自定义主入口） ──
        val featuredEntries = featuredTitleRes.mapNotNull { entries.findToolEntry(it) }
        val featuredTitles = featuredEntries.map { it.title }.toSet()
        if (featuredEntries.isNotEmpty()) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(MusePaddings.contentGap),
            ) {
                featuredEntries.forEach { entry ->
                    QuickAttachTab(
                        icon = entry.icon,
                        label = entry.title,
                        isActive = entry.isActive,
                        onClick = entry.onClick,
                        onLongClick = entry.onLongClick,
                        compact = true,
                        dense = true,
                        modifier = Modifier.weight(1f),
                    )
                }
            }

            Spacer(Modifier.height(MusePaddings.cardGap))
        }

        // ── 第三行:相册、附件、引用知识库及其余杂项，保持小胶囊并横向滚动 ──
        val miscEntries = buildList {
            entries.findToolEntry(R.string.chat_tool_attachment)?.let { entry ->
                add(QuickAttachEntry(entry.icon, entry.title, onClick = entry.onClick))
            }
            entries.findToolEntry(R.string.chat_tool_knowledge)?.let { entry ->
                add(QuickAttachEntry(entry.icon, entry.title, onClick = entry.onClick))
            }
            // 第三层容纳所有剩余杂项：提示词、技能、绘图、委托、重启上下文等。
            // 只排除第二层的核心入口，以及已经放入本行的入口，避免重复。
            val usedTitles = map { it.label }.toSet()
            entries
                .filter { it.title !in usedTitles }
                .filter { it.title !in featuredTitles }
                .forEach { entry ->
                    add(
                        QuickAttachEntry(
                            icon = entry.icon,
                            label = entry.title,
                            isActive = entry.isActive,
                            onClick = entry.onClick,
                            onLongClick = entry.onLongClick,
                        ),
                    )
                }
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(MusePaddings.contentGap),
        ) {
            miscEntries.forEach { entry ->
                QuickAttachTab(
                    icon = entry.icon,
                    label = entry.label,
                    isActive = entry.isActive,
                    onClick = entry.onClick,
                    onLongClick = entry.onLongClick,
                    compact = true,
                    modifier = Modifier
                        .wrapContentWidth()
                        .widthIn(min = 82.dp),
                )
            }
        }
    }
}

/** v1.0.72: 功能 tab 行条目(带可选激活态 + 长按)。 */
private data class QuickAttachEntry(
    val icon: ImageVector,
    val label: String,
    val isActive: Boolean = false,
    val onClick: () -> Unit,
    val onLongClick: (() -> Unit)? = null,
)

/** v1.0.72: 功能 tab(圆形图标 + 下方独立文字,不截断)。 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun QuickAttachTab(
    icon: ImageVector,
    label: String,
    isActive: Boolean = false,
    onClick: () -> Unit,
    onLongClick: (() -> Unit)? = null,
    compact: Boolean = false,
    dense: Boolean = false,
    modifier: Modifier = Modifier,
) {
    // v2.x: 交互动效重做 — 按压缩放 + 颜色弹性过渡(自绘反馈,无 ripple)
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val pressScale by animateFloatAsState(
        targetValue = if (pressed) 0.93f else 1f,
        animationSpec = MuseMotion.spring(MuseSpringTier.RESPONSIVE),
        label = "quickTabPress",
    )
    val containerColor by animateColorAsState(
        targetValue = if (isActive) {
            MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.78f)
        } else {
            MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f)
        },
        animationSpec = MuseMotion.tween(MuseAnimation.TACTILE_MS),
        label = "quickTabContainer",
    )
    val circleColor by animateColorAsState(
        targetValue = if (isActive) {
            MaterialTheme.colorScheme.primary.copy(alpha = 0.18f)
        } else {
            MaterialTheme.colorScheme.surface.copy(alpha = 0.72f)
        },
        animationSpec = MuseMotion.tween(MuseAnimation.TACTILE_MS),
        label = "quickTabCircle",
    )
    val contentColor by animateColorAsState(
        targetValue = if (isActive) {
            MaterialTheme.colorScheme.primary
        } else {
            MaterialTheme.colorScheme.onSurface
        },
        animationSpec = MuseMotion.tween(MuseAnimation.TACTILE_MS),
        label = "quickTabContent",
    )
    Row(
        modifier = modifier
            .graphicsLayer {
                scaleX = pressScale
                scaleY = pressScale
            }
            .heightIn(
                min = when {
                    dense -> 64.dp
                    compact -> 48.dp
                    else -> 72.dp
                },
            )
            .clip(if (compact) MuseShapes.pill else MuseShapes.large)
            // v2.x: 背景在 clickable 之前;按压反馈走缩放+颜色(自绘,与全局去 ripple 决策一致)
            .background(containerColor)
            .then(
                if (onLongClick != null) {
                    Modifier.combinedClickable(
                        interactionSource = interactionSource,
                        indication = null,
                        onClick = onClick,
                        onLongClick = onLongClick,
                    )
                } else {
                    Modifier.clickable(
                        interactionSource = interactionSource,
                        indication = null,
                        onClick = onClick,
                    )
                },
            )
            .padding(
                horizontal = when {
                    dense -> MusePaddings.tightGap
                    compact -> MusePaddings.itemGap
                    else -> MusePaddings.contentGap
                },
                vertical = when {
                    dense -> MusePaddings.tinyGap
                    compact -> MusePaddings.tinyGap
                    else -> MusePaddings.tightGap
                },
            ),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(
            if (dense) MusePaddings.tightGap else MusePaddings.contentGap,
        ),
    ) {
        Surface(
            shape = CircleShape,
            color = circleColor,
            modifier = Modifier.size(
                when {
                    dense -> 36.dp
                    compact -> 32.dp
                    else -> 48.dp
                },
            ),
        ) {
            Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = label,
                    tint = contentColor,
                    modifier = Modifier.size(
                        when {
                            dense -> MuseIconSizes.iconSmall
                            compact -> MuseIconSizes.iconSmall
                            else -> MuseIconSizes.icon
                        },
                    ),
                )
            }
        }
        Text(
            text = label,
            style = if (compact || dense) MaterialTheme.typography.labelLarge else MaterialTheme.typography.titleSmall,
            color = contentColor,
            maxLines = if (compact && !dense) 1 else 2,
            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
            modifier = if (compact && !dense) Modifier else Modifier.weight(1f),
        )
        if (isActive && !compact) {
            Icon(
                imageVector = MuseIcons.check,
                contentDescription = null,
                tint = contentColor,
                modifier = Modifier.size(MuseIconSizes.iconSmall),
            )
        } else if (!compact && onLongClick != null) {
            Icon(
                imageVector = MuseIcons.chevronRight,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(MuseIconSizes.iconSmall),
            )
        }
    }
}

/**
 * v1.0.72: 相机实时取景预览(CameraX)。
 *
 * 生命周期绑定 LocalLifecycleOwner,预览挂载到 PreviewView;
 * 点击预览格触发 [onTap](由调用方启动系统相机拍照)。
 */
@Composable
private fun CameraLivePreviewBox(modifier: Modifier, onTap: () -> Unit) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val currentOnTap by rememberUpdatedState(onTap)
    // 持有 provider 引用;面板离开组合(onRelease)时解绑,避免相机在加号菜单关闭后
    // 仍绑定在 RESUMED Activity 上(指示灯常亮/耗电/阻塞其他相机应用)。
    val cameraProviderHolder = remember { arrayOfNulls<ProcessCameraProvider>(1) }
    // 2026-11-20(P0-2):相机不可用时不要留一块纯黑方块。
    // 真机审计「授权相机后摄像头入口变纯黑块」就是这条路径:入口渲染的是 PreviewView,
    // 而设备没有可用摄像头(模拟器无相机 / 被其它应用占用 / 绑定失败)时 PreviewView 不出帧,
    // 用户看到的是一块黑,既不知道这是什么,也不知道能不能点。
    // 现在:检查不到摄像头或绑定失败 → 退回带图标与文字的 ToolMediaCard,点击行为不变。
    var previewUnavailable by remember { mutableStateOf(false) }

    if (previewUnavailable) {
        ToolMediaCard(
            icon = MuseIcons.camera,
            label = stringResource(R.string.chat_tool_camera),
            modifier = modifier,
            onClick = { currentOnTap() },
        )
        return
    }

    AndroidView(
        factory = { ctx ->
            val previewView = PreviewView(ctx).apply {
                scaleType = PreviewView.ScaleType.FILL_CENTER
                setOnClickListener { currentOnTap() }
            }
            runCatching {
                val providerFuture = ProcessCameraProvider.getInstance(ctx)
                providerFuture.addListener({
                    runCatching {
                        val provider = providerFuture.get()
                        cameraProviderHolder[0] = provider
                        // 先确认真的有后置/前置摄像头,否则 bindToLifecycle 之后永远是黑帧。
                        val hasBack = provider.hasCamera(CameraSelector.DEFAULT_BACK_CAMERA)
                        val hasFront = provider.hasCamera(CameraSelector.DEFAULT_FRONT_CAMERA)
                        if (!hasBack && !hasFront) {
                            previewUnavailable = true
                            return@runCatching
                        }
                        val selector =
                            if (hasBack) {
                                CameraSelector.DEFAULT_BACK_CAMERA
                            } else {
                                CameraSelector.DEFAULT_FRONT_CAMERA
                            }
                        val preview = Preview.Builder().build().also {
                            it.setSurfaceProvider(previewView.surfaceProvider)
                        }
                        provider.unbindAll()
                        provider.bindToLifecycle(lifecycleOwner, selector, preview)
                    }.onFailure { e ->
                        Logger.w("MuseToolSheet", "相机预览绑定失败,降级为图标卡片", e)
                        previewUnavailable = true
                    }
                }, ContextCompat.getMainExecutor(ctx))
            }.onFailure { e ->
                Logger.w("MuseToolSheet", "相机预览初始化失败,降级为图标卡片", e)
                previewUnavailable = true
            }
            previewView
        },
        onRelease = {
            cameraProviderHolder[0]?.unbindAll()
            cameraProviderHolder[0] = null
        },
        modifier = modifier,
    )
}

/** B7-07: 工具菜单中的媒体快捷卡片。 */
@Composable
private fun ToolMediaCard(icon: ImageVector, label: String, modifier: Modifier = Modifier, onClick: () -> Unit) {
    Surface(
        shape = MuseShapes.extraLarge,
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.78f),
        modifier = modifier.clickable(onClick = onClick),
    ) {
        Column(
            modifier = Modifier.fillMaxSize(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Icon(
                imageVector = icon,
                contentDescription = label,
                modifier = Modifier.size(MuseIconSizes.iconLarge),
                tint = MaterialTheme.colorScheme.onSurface,
            )
            Spacer(Modifier.height(MusePaddings.auxGap))
            Text(
                text = label,
                style = MaterialTheme.typography.bodyMediumStrong,
                color = MaterialTheme.colorScheme.onSurface,
            )
        }
    }
}

/** B7-07: 工具菜单中的列表行。 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ToolListRow(
    icon: ImageVector,
    title: String,
    subtitle: String? = null,
    isActive: Boolean = false,
    showArrow: Boolean = true,
    onClick: () -> Unit,
    onLongClick: (() -> Unit)? = null,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .then(
                if (onLongClick != null) {
                    Modifier.combinedClickable(
                        onClick = onClick,
                        onLongClick = onLongClick,
                    )
                } else {
                    Modifier.clickable(onClick = onClick)
                },
            )
            // 原为 listRowVertical(14dp)，与 cardInner 的垂直 12dp 差 2dp，肉眼无差别，
            // 统一到 cardInner 的垂直值，少一个只此一处使用的令牌。
            .padding(vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(MusePaddings.screen),
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            modifier = Modifier.size(MuseIconSizes.icon),
            tint = MaterialTheme.colorScheme.onSurface,
        )
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurface,
            )
            if (!subtitle.isNullOrBlank()) {
                Spacer(Modifier.height(MusePaddings.tinyGap))
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.outline,
                )
            }
        }
        if (isActive) {
            Icon(
                imageVector = MuseIcons.check,
                contentDescription = null,
                modifier = Modifier.size(MuseIconSizes.iconMedium),
                tint = MaterialTheme.colorScheme.onSurface,
            )
        } else if (showArrow) {
            Icon(
                imageVector = MuseIcons.chevronRight,
                contentDescription = null,
                modifier = Modifier.size(MuseIconSizes.iconMedium),
                tint = MaterialTheme.colorScheme.outline,
            )
        }
    }
}

internal val AttachmentPickerTileSize = 128.dp
