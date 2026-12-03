package io.zer0.muse.ui.assist

import android.accessibilityservice.AccessibilityService
import android.app.KeyguardManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Build
import android.provider.Settings
import android.view.Display
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import androidx.annotation.RequiresApi
import io.zer0.common.Logger
import io.zer0.muse.automation.core.ScreenInfo
import io.zer0.muse.automation.executors.MuseAccessibilityService
import io.zer0.muse.ui.chat.encodeChatImage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

internal object OverlayScreenCapture {
    sealed interface Result {
        data class Captured(val snapshot: AssistSnapshot) : Result
        enum class Failure : Result { UNSUPPORTED, ACCESSIBILITY_OFF, PROTECTED, WINDOW_CHANGED, UNAVAILABLE }
    }

    private data class Target(val id: Int, val packageName: String, val bounds: Rect, val shareable: Boolean)

    suspend fun capture(context: Context): Result {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return Result.Failure.UNSUPPORTED
        val service = MuseAccessibilityService.instance?.takeIf { it.isAccessibilityServiceEnabled() }
            ?: return Result.Failure.ACCESSIBILITY_OFF
        if (!service.canTakeScreenshot()) return Result.Failure.UNAVAILABLE
        return withTimeoutOrNull(CAPTURE_TIMEOUT_MS) {
            if (!canShare(context)) return@withTimeoutOrNull Result.Failure.PROTECTED
            val target = withContext(Dispatchers.IO) { inspectTarget(service) }
                ?: return@withTimeoutOrNull Result.Failure.UNAVAILABLE
            if (!target.shareable) return@withTimeoutOrNull Result.Failure.PROTECTED
            val result = screenshot(service, target)
            if (result !is Result.Captured) return@withTimeoutOrNull result
            if (!canShare(context) || MuseAccessibilityService.instance !== service || !service.isAccessibilityServiceEnabled()) {
                return@withTimeoutOrNull Result.Failure.PROTECTED
            }
            val current = withContext(Dispatchers.IO) { inspectTarget(service) }
            if (current == target) result else Result.Failure.WINDOW_CHANGED
        } ?: Result.Failure.UNAVAILABLE
    }

    private fun canShare(context: Context): Boolean = Settings.canDrawOverlays(context) &&
        context.getSystemService(KeyguardManager::class.java)?.let { !it.isDeviceLocked && !it.isKeyguardLocked } == true

    @RequiresApi(34)
    private fun inspectTarget(service: MuseAccessibilityService): Target? = runCatching {
        val candidates = service.windows.filter {
            it.displayId == Display.DEFAULT_DISPLAY && it.type == AccessibilityWindowInfo.TYPE_APPLICATION && !it.isInPictureInPictureMode
        }
        val selected = candidates.singleOrNull { it.isFocused } ?: candidates.singleOrNull { it.isActive } ?: candidates.singleOrNull()
            ?: return@runCatching null
        val root = selected.root ?: return@runCatching null
        val packageName = root.packageName?.toString()?.takeIf(String::isNotBlank) ?: return@runCatching null
        val bounds = Rect().also(selected::getBoundsInScreen)
        val shareable = root.isVisibleToUser && !ScreenInfo(packageName = packageName).requiresUserAction() && ShareScan().allows(root)
        Target(selected.id, packageName, bounds, shareable)
    }.onFailure { Logger.w(TAG, "无法核对当前窗口：${it.javaClass.simpleName}") }.getOrNull()

    @RequiresApi(34)
    private class ShareScan {
        private var visited = 0

        fun allows(node: AccessibilityNodeInfo, depth: Int = 0): Boolean {
            if (++visited > MAX_NODES || depth >= MAX_DEPTH) return false
            if (!node.isVisibleToUser) return true
            if (node.isPassword || node.isAccessibilityDataSensitive) return false
            for (index in 0 until node.childCount) {
                val child = node.getChild(index) ?: return false
                if (!allows(child, depth + 1)) return false
            }
            return true
        }
    }

    @RequiresApi(34)
    private suspend fun screenshot(service: MuseAccessibilityService, target: Target): Result =
        suspendCancellableCoroutine { continuation ->
            try {
                service.takeScreenshotOfWindow(
                    target.id,
                    Dispatchers.Default.asExecutor(),
                    object : AccessibilityService.TakeScreenshotCallback {
                        override fun onSuccess(screenshot: AccessibilityService.ScreenshotResult) {
                            screenshot.hardwareBuffer.use { buffer ->
                                if (!continuation.isActive) return
                                val image = runCatching {
                                    val bitmap = Bitmap.wrapHardwareBuffer(buffer, screenshot.colorSpace) ?: return@runCatching ""
                                    try {
                                        encodeChatImage(bitmap)
                                    } finally {
                                        bitmap.recycle()
                                    }
                                }.onFailure { Logger.w(TAG, "无法准备窗口截图：${it.javaClass.simpleName}") }.getOrDefault("")
                                val result = if (image.isBlank()) Result.Failure.UNAVAILABLE else Result.Captured(
                                    AssistSnapshot(packageName = target.packageName, imageBase64 = image),
                                )
                                if (continuation.isActive) continuation.resume(result)
                            }
                        }

                        override fun onFailure(errorCode: Int) {
                            Logger.d(TAG, "窗口截图未取得：$errorCode")
                            val result = if (errorCode == AccessibilityService.ERROR_TAKE_SCREENSHOT_SECURE_WINDOW) {
                                Result.Failure.PROTECTED
                            } else {
                                Result.Failure.UNAVAILABLE
                            }
                            if (continuation.isActive) continuation.resume(result)
                        }
                    },
                )
            } catch (exception: RuntimeException) {
                Logger.w(TAG, "无法请求窗口截图：${exception.javaClass.simpleName}")
                if (continuation.isActive) continuation.resume(Result.Failure.UNAVAILABLE)
            }
        }

    private const val TAG = "OverlayScreenCapture"
    private const val CAPTURE_TIMEOUT_MS = 2_500L
    private const val MAX_NODES = 2_000
    private const val MAX_DEPTH = 80
}
