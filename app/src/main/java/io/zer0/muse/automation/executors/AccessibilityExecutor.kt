package io.zer0.muse.automation.executors

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Path
import android.os.Build
import android.util.DisplayMetrics
import android.view.accessibility.AccessibilityNodeInfo
import io.zer0.common.Logger
import io.zer0.muse.accessibility.AccessibilityPathUtils
import io.zer0.muse.automation.core.AutomationExecutor
import io.zer0.muse.automation.core.PermissionLevel
import io.zer0.muse.automation.core.ScreenInfo
import io.zer0.muse.automation.core.UiNode
import io.zer0.muse.automation.core.screenReadIssue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import kotlin.coroutines.resume

/**
 * 无障碍执行器 —— 第一层 UI 自动化。
 *
 * 通过 [MuseAccessibilityService] 读取控件树 + dispatchGesture 注入手势。
 * 这是三层里门槛最低的一层(用户只需在系统设置里开启无障碍开关)。
 *
 * 局限:
 * - 自定义 Canvas/WebView 内的控件读不到(此时上层会降级到截屏+视觉模型)
 * - 手势是坐标级的,需要调用方结合 [ScreenInfo] 算出坐标
 */
class AccessibilityExecutor(
    private val context: Context,
) : AutomationExecutor {

    override val level = PermissionLevel.ACCESSIBILITY

    private val service: MuseAccessibilityService? get() = MuseAccessibilityService.instance

    override suspend fun isAvailable(): Boolean = service?.isAccessibilityServiceEnabled() == true

    /**
     * v2.7: 同步可用性探测（不挂起）—— 供工具预检等需要“当下真实状态”的场景使用。
     *
     * 无障碍可用性只是读一个 @Volatile 字段，无需挂起；拆出同步版本后，
     * 工具预检可在非协程路径直接调用，不依赖启动时的缓存快照。
     */
    fun isAvailableSync(): Boolean = service?.isAccessibilityServiceEnabled() == true

    // ── 屏幕读取 ──────────────────────────────────────────────

    @Suppress("ReturnCount", "TooGenericExceptionCaught") // Screenshot is a best-effort platform boundary.
    override suspend fun screenshot(): ByteArray? {
        // Android 14+ 的 AccessibilityService.takeScreenshot 不需要 MediaProjection、Shizuku 或 Root。
        // 低版本仍返回 null,由 AutomationManager 继续尝试 Shell/Root。
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return null
        val svc = service ?: return null
        return withContext(Dispatchers.IO) {
            val file = File(context.cacheDir, "a11y-shot-${System.nanoTime()}.jpg")
            try {
                if (!svc.takeScreenshot(file.absolutePath, "JPEG")) return@withContext null
                file.takeIf { it.isFile }?.readBytes()
            } catch (error: Exception) {
                Logger.w(TAG, "accessibility screenshot failed: ${error.message}")
                null
            } finally {
                runCatching { file.delete() }
            }
        }
    }

    override suspend fun readScreen(): ScreenInfo {
        val svc = service ?: return ScreenInfo(source = "accessibility(unavailable)")
        val root = svc.rootInActiveWindow ?: return ScreenInfo(
            packageName = svc.getCurrentActivityName().substringBefore('/').takeIf { it.isNotBlank() },
            source = "accessibility(no-root)",
        )
        val nodes = mutableListOf<UiNode>()
        val metrics = getScreenMetrics()
        val pkg = root.packageName?.toString()?.takeIf { it.isNotBlank() }
            ?: svc.getCurrentActivityName().substringBefore('/').takeIf { it.isNotBlank() }
        val activity = svc.getCurrentActivityName().ifBlank { root.className?.toString().orEmpty() }
        val seenRoots = mutableListOf<AccessibilityNodeInfo>()
        try {
            val collectState = CollectState()
            var collectError: String? = null
            try {
                collectNodes(root, nodes, depth = 0, collectState)
                val extraWindows = runCatching { svc.windows }.getOrNull().orEmpty()
                for (win in extraWindows) {
                    if (win.id == root.windowId) continue
                    val wRoot = runCatching { win.root }.getOrNull() ?: continue
                    seenRoots.add(wRoot)
                    collectNodes(wRoot, nodes, depth = 0, collectState)
                }
            } catch (e: Exception) {
                collectError = e.message ?: e.javaClass.simpleName
                Logger.w(TAG, "readScreen collectNodes 中断(返回部分结果): ${e.message}")
            }
            return ScreenInfo(
                packageName = pkg,
                activityName = activity,
                nodes = nodes,
                screenWidth = metrics.widthPixels,
                screenHeight = metrics.heightPixels,
                source = "accessibility",
                incompleteReason = screenReadIssue(
                    depthTruncated = collectState.depthTruncated,
                    error = collectError,
                    collected = nodes.size,
                    maxDepth = MAX_TREE_DEPTH,
                ),
            )
        } finally {
            seenRoots.forEach { recycleNode(it, TAG) }
            recycleNode(root, TAG)
        }
    }

    override suspend fun currentPackage(): String? {
        val svc = service ?: return null
        return try {
            svc.rootInActiveWindow?.packageName?.toString()
        } catch (_: Exception) {
            null
        }
    }

    // ── 输入动作 ──────────────────────────────────────────────

    override suspend fun tap(x: Int, y: Int): Boolean = dispatchClick(x, y)

    override suspend fun longPress(x: Int, y: Int, durationMs: Long): Boolean = dispatchLongPress(x, y, durationMs)

    override suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long): Boolean = dispatchSwipe(x1, y1, x2, y2, durationMs)

    override suspend fun pinch(centerX: Int, centerY: Int, startDistance: Int, endDistance: Int, durationMs: Long): Boolean =
        dispatchPinch(centerX, centerY, startDistance, endDistance, durationMs)

    override suspend fun swipePath(points: List<Pair<Int, Int>>, durationMs: Long): Boolean = dispatchSwipePath(points, durationMs)

    override suspend fun inputText(text: String): Boolean {
        val svc = service ?: return false
        return try {
            // Strategy 1: directly set text via ACTION_SET_TEXT on focused editable node.
            val root = svc.rootInActiveWindow
            val focused = root?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            try {
                if (focused != null) {
                    val args = android.os.Bundle()
                    args.putCharSequence(
                        AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                        text,
                    )
                    val ok = focused.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
                    if (ok) return true
                    // Fallback 2: main-thread clipboard write + native ACTION_PASTE.
                    Logger.d(TAG, "ACTION_SET_TEXT failed, trying ACTION_PASTE fallback")
                    return pasteText(focused, text)
                } else {
                    return pasteText(null, text)
                }
            } finally {
                recycleNode(focused, TAG)
                recycleNode(root, TAG)
            }
        } catch (e: Exception) {
            Logger.w(TAG, "inputText failed: ${e.message}")
            false
        }
    }

    override suspend fun pressKey(keyCode: Int): Boolean {
        val svc = service ?: return false
        return when (keyCode) {
            4 -> svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
            3 -> svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
            187 -> svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_RECENTS)
            66 -> {
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return false
                val root = svc.rootInActiveWindow ?: return false
                val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                try {
                    focused?.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id) == true
                } finally {
                    recycleNode(focused, TAG)
                    recycleNode(root, TAG)
                }
            }
            else -> false
        }
    }

    override suspend fun launchApp(packageName: String): Boolean {
        return try {
            val intent = context.packageManager.getLaunchIntentForPackage(packageName) ?: return false
            intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
            true
        } catch (e: Exception) {
            Logger.w(TAG, "launchApp failed: ${e.message}")
            false
        }
    }

    override suspend fun openNotifications(): Boolean =
        service?.performGlobalAction(AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS) == true

    override suspend fun openQuickSettings(): Boolean =
        service?.performGlobalAction(AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS) == true

    // ── 内部实现 ──────────────────────────────────────────────

    /** 遍历过程的状态：深度上限有没有把控件截掉（丢弃本身是静默的，得记下来）。 */
    private class CollectState {
        var depthTruncated = false
    }

    private fun collectNodes(node: AccessibilityNodeInfo, out: MutableList<UiNode>, depth: Int, state: CollectState) {
        if (depth > MAX_TREE_DEPTH) {
            // 以前这里静默 return：模型看到的是「一棵完整的树」，
            // 于是把「没读到」当成「屏幕上没有」，找不到控件或误点。
            state.depthTruncated = true
            return
        }
        val protectedInput = isProtectedInput(node)
        val rawText = if (protectedInput) null else AccessibilityPathUtils.textForModel(node.text, false)
        val description = if (protectedInput) null else AccessibilityPathUtils.textForModel(node.contentDescription, false)
        val hasUsefulInfo = protectedInput || !rawText.isNullOrBlank() ||
            !description.isNullOrBlank() ||
            node.isClickable || node.isEditable || node.isScrollable
        if (hasUsefulInfo) {
            val rect = android.graphics.Rect()
            node.getBoundsInScreen(rect)
            if (rect.width() > 0 && rect.height() > 0) {
                val effectiveText = if (!protectedInput && rawText.isNullOrBlank() && description.isNullOrBlank() && node.isClickable) {
                    firstDescendantLabel(node)
                } else {
                    rawText
                }
                out.add(
                    UiNode(
                        text = effectiveText,
                        contentDescription = description,
                        className = node.className?.toString(),
                        viewIdResourceName = node.viewIdResourceName,
                        boundsLeft = rect.left,
                        boundsTop = rect.top,
                        boundsRight = rect.right,
                        boundsBottom = rect.bottom,
                        isClickable = node.isClickable,
                        isEditable = node.isEditable,
                        isScrollable = node.isScrollable,
                        isChecked = if (node.isCheckable) node.isChecked else null,
                        isEnabled = node.isEnabled,
                        isProtectedInput = protectedInput,
                        packageName = node.packageName?.toString(),
                    ),
                )
            }
        }
        if (protectedInput) return
        for (i in 0 until node.childCount) {
            node.getChild(i)?.let { child ->
                try {
                    collectNodes(child, out, depth + 1, state)
                } finally {
                    child.recycle()
                }
            }
        }
    }

    private fun isProtectedInput(node: AccessibilityNodeInfo): Boolean =
        node.isPassword || (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && node.isAccessibilityDataSensitive)

    /**
     * B-33: 安全回收节点。无障碍控件树是高动态对象,节点可能在遍历/查询期间被系统自动回收
     * (新版本由系统托管),显式 recycle 失败仅记日志,不阻断业务返回。
     */
    private fun recycleNode(node: AccessibilityNodeInfo?, tag: String) {
        if (node == null) return
        try {
            node.recycle()
        } catch (e: Exception) {
            Logger.d(tag, "node.recycle 失败(可能已被系统回收): ${e.message}")
        }
    }

    private fun getScreenMetrics(): DisplayMetrics {
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as android.view.WindowManager
        val dm = DisplayMetrics()
        @Suppress("DEPRECATION")
        wm.defaultDisplay.getRealMetrics(dm)
        return dm
    }

    private suspend fun dispatchClick(x: Int, y: Int): Boolean {
        val svc = service ?: return false
        val path = Path().apply { moveTo(x.toFloat(), y.toFloat()) }
        val stroke = GestureDescription.StrokeDescription(path, 0, 50)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        return dispatchGesture(svc, gesture)
    }

    private suspend fun dispatchLongPress(x: Int, y: Int, durationMs: Long): Boolean {
        val svc = service ?: return false
        val path = Path().apply { moveTo(x.toFloat(), y.toFloat()) }
        val stroke = GestureDescription.StrokeDescription(path, 0, durationMs)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        return dispatchGesture(svc, gesture)
    }

    private suspend fun dispatchSwipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long): Boolean {
        val svc = service ?: return false
        val path = Path().apply {
            moveTo(x1.toFloat(), y1.toFloat())
            lineTo(x2.toFloat(), y2.toFloat())
        }
        val stroke = GestureDescription.StrokeDescription(path, 0, durationMs)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        return dispatchGesture(svc, gesture)
    }

    /** v2.x: 双指缩放 — 两指沿水平方向对称开合(同手势两条 stroke,起点时间一致)。 */
    private suspend fun dispatchPinch(centerX: Int, centerY: Int, startDistance: Int, endDistance: Int, durationMs: Long): Boolean {
        val svc = service ?: return false
        val startHalf = (startDistance / 2).coerceAtLeast(1).toFloat()
        val endHalf = (endDistance / 2).coerceAtLeast(1).toFloat()
        val cy = centerY.toFloat()
        val cx = centerX.toFloat()
        val left = Path().apply {
            moveTo(cx - startHalf, cy)
            lineTo(cx - endHalf, cy)
        }
        val right = Path().apply {
            moveTo(cx + startHalf, cy)
            lineTo(cx + endHalf, cy)
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(left, 0, durationMs))
            .addStroke(GestureDescription.StrokeDescription(right, 0, durationMs))
            .build()
        return dispatchGesture(svc, gesture)
    }

    /** v2.x: 多段滑动 — 单指沿路径点逐个 lineTo(解锁图案/复杂拖拽)。 */
    private suspend fun dispatchSwipePath(points: List<Pair<Int, Int>>, durationMs: Long): Boolean {
        val svc = service ?: return false
        if (points.size < 2) return false
        val path = Path().apply {
            moveTo(points[0].first.toFloat(), points[0].second.toFloat())
            for (i in 1 until points.size) {
                lineTo(points[i].first.toFloat(), points[i].second.toFloat())
            }
        }
        val stroke = GestureDescription.StrokeDescription(path, 0, durationMs)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        return dispatchGesture(svc, gesture)
    }

    /**
     * 手势所有笔画并集的外接框越界时的原因。
     *
     * 屏幕尺寸未知（0）时**放行**：把"没量到"当成"全都越界"会让自动化彻底点不动，
     * 那是把保护变成故障（与 `boundsIssue` 同一判据）。
     */
    private fun gestureBoundsIssue(gesture: GestureDescription, width: Int, height: Int): String? {
        if (width <= 0 || height <= 0) return null
        val union = android.graphics.RectF()
        var seen = false
        for (i in 0 until gesture.strokeCount) {
            val box = android.graphics.RectF()
            gesture.getStroke(i).path.computeBounds(box, true)
            // 空路径（没有可测量的点）不参与判定，也不拦 —— 交给系统去拒收
            if (box.isEmpty) continue
            if (!seen) {
                union.set(box)
                seen = true
            } else {
                union.union(box)
            }
        }
        if (!seen) return null
        if (union.left < 0f || union.top < 0f || union.right > width - 1 || union.bottom > height - 1) {
            return "手势范围 (${union.left.toInt()},${union.top.toInt()})→" +
                "(${union.right.toInt()},${union.bottom.toInt()}) 超出屏幕 ${width}x$height"
        }
        return null
    }

    /**
     * 手势注入**必须有超时**：`dispatchGesture` 的完成回调由系统发起，
     * 服务被回收 / 输入法抢占 / 系统异常时可能永远不回调。这个 suspend 函数一旦挂住，
     * 外层 `AutomationManager.mutex` 就被永久占用 —— 所有后续点击读屏全部排队等死。
     */
    private suspend fun dispatchGesture(svc: MuseAccessibilityService, gesture: GestureDescription): Boolean {
        // 兜底闸（所有手势都汇流到这里，所以一处就覆盖工具/工作流/UI 技能三条入口）：
        // 越界时 Android 直接拒收、不回调，上层只看到"手势未被接受"而查不到原因。
        // 这里先判一次：省掉一次注定失败的手势，并把具体坐标问题落到日志。
        val metrics = getScreenMetrics()
        gestureBoundsIssue(gesture, metrics.widthPixels, metrics.heightPixels)?.let { issue ->
            Logger.w(TAG, "手势被拒绝: $issue")
            return false
        }
        val result = withTimeoutOrNull(gestureTimeoutMs) {
            suspendCancellableCoroutine { cont ->
                val accepted = runCatching {
                    svc.dispatchGesture(
                        gesture,
                        object : AccessibilityService.GestureResultCallback() {
                            override fun onCompleted(g: GestureDescription?) {
                                if (cont.isActive) cont.resume(true)
                            }

                            override fun onCancelled(g: GestureDescription?) {
                                if (cont.isActive) cont.resume(false)
                            }
                        },
                        null,
                    )
                }.getOrDefault(false)
                // 系统直接拒收时不会有任何回调，这里立即结束，别等超时。
                if (!accepted && cont.isActive) cont.resume(false)
            }
        }
        if (result == null) {
            Logger.w(TAG, "手势注入超时(${gestureTimeoutMs}ms) — 按失败处理，避免卡住自动化锁")
            return false
        }
        return result
    }

    /** 手势完成等待上限；要覆盖最长手势（滑动时长上限 5s）并留余量。internal 便于测试调小。 */
    internal var gestureTimeoutMs: Long = 12_000L

    private fun firstDescendantLabel(node: AccessibilityNodeInfo, depth: Int = 0): String? {
        if (depth >= 2) return null
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            try {
                if (isProtectedInput(child)) continue
                val label = AccessibilityPathUtils.textForModel(child.text, false)
                    ?: AccessibilityPathUtils.textForModel(child.contentDescription, false)
                if (!label.isNullOrBlank()) return label.take(40)
                firstDescendantLabel(child, depth + 1)?.let { return it }
            } finally {
                recycleNode(child, TAG)
            }
        }
        return null
    }

    private suspend fun pasteText(focused: AccessibilityNodeInfo?, text: String): Boolean {
        if (focused == null) return false
        return try {
            withContext(Dispatchers.Main) {
                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("auto_input", text))
            }
            focused.performAction(AccessibilityNodeInfo.ACTION_PASTE)
        } catch (e: Exception) {
            Logger.d(TAG, "pasteText failed: ${e.message}")
            false
        }
    }

    companion object {
        private const val TAG = "AccessibilityExec"
        private const val MAX_TREE_DEPTH = 30
    }
}
