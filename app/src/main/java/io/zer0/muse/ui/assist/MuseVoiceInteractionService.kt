package io.zer0.muse.ui.assist

import android.app.KeyguardManager
import android.app.assist.AssistContent
import android.app.assist.AssistStructure
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.service.voice.VoiceInteractionService
import android.service.voice.VoiceInteractionSession
import android.service.voice.VoiceInteractionSessionService
import android.text.InputType
import android.view.View
import androidx.annotation.RequiresApi
import io.zer0.common.Logger
import io.zer0.muse.ui.chat.encodeChatImage
import io.zer0.muse.util.GlobalCoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 系统交付的内容先放到预览，避免屏幕信息在用户确认前进入聊天。
 */
class MuseVoiceInteractionService : VoiceInteractionService()

/** 会话工厂：系统每次唤起助理都会要一个新会话。 */
class MuseVoiceInteractionSessionService : VoiceInteractionSessionService() {
    override fun onNewSession(args: Bundle?): VoiceInteractionSession = MuseVoiceInteractionSession(this)
}

class MuseVoiceInteractionSession(context: Context) : VoiceInteractionSession(context) {
    private val handler = Handler(Looper.getMainLooper())
    // 系统助理会话是长生命周期作用域：没接全局处理器时，后台失败会直接冒泡到线程默认处理器。
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate + GlobalCoroutineExceptionHandler)
    private val keyguard = context.getSystemService(KeyguardManager::class.java)
    private var capture: AssistCapture<Bitmap>? = null
    private var captureId = 0L
    private var encoding: Job? = null
    private var showing = false
    private val finishOnTimeout = Runnable { finishCapture(timedOut = true) }

    override fun onShow(args: Bundle?, showFlags: Int) {
        val overlapping = showing
        clearCapture()
        showing = true
        captureId = AssistInbox.beginCapture()
        val expectText = showFlags and SHOW_WITH_ASSIST != 0
        // 截图回调没有唤起标识，重叠请求只能使用焦点窗口的文字。
        val expectImage = !overlapping && Build.VERSION.SDK_INT >= 29 &&
            showFlags and SHOW_WITH_SCREENSHOT != 0 && screenshotUnlocked()
        capture = AssistCapture(expectText, expectImage)
        handler.postDelayed(finishOnTimeout, if (expectText) CAPTURE_TIMEOUT_MS else 0L)
    }

    override fun onHandleScreenshot(screenshot: Bitmap?) {
        capture?.acceptImage(screenshot)
        finishCapture()
    }

    override fun onHide() {
        showing = false
        clearCapture()
    }

    override fun onDestroy() {
        clearCapture()
        scope.cancel()
        super.onDestroy()
    }

    private fun clearCapture() {
        handler.removeCallbacks(finishOnTimeout)
        capture = null
        encoding?.cancel()
        encoding = null
    }

    @RequiresApi(29)
    override fun onHandleAssist(state: AssistState) {
        if (state.isFocused) handleFocusedAssist(state.assistStructure, state.assistContent, singleActivity = state.count == 1)
        else if (state.index < 0) handleFocusedAssist(null, null)
    }

    @Suppress("OVERRIDE_DEPRECATION")
    override fun onHandleAssist(data: Bundle?, structure: AssistStructure?, content: AssistContent?) {
        handleFocusedAssist(structure, content)
    }

    private fun handleFocusedAssist(structure: AssistStructure?, content: AssistContent?, singleActivity: Boolean = false) {
        val current = capture ?: return
        val (snapshot, allowScreenshot) = runCatching {
            // 无可读窗口时不回退到应用自带的内容，以便尊重受保护的屏幕。
            if (structure == null || structure.windowNodeCount == 0) return@runCatching AssistSnapshot() to false
            val component = structure.activityComponent
            val blocked = (0 until structure.windowNodeCount).any { structure.getWindowNodeAt(it).rootViewNode.isAssistBlocked }
            val scan = scanStructure(structure)
            val allowImage = singleActivity && structure.windowNodeCount == 1 && !blocked && scan.allVisibleNodesShareable
            AssistSnapshot(
                packageName = component?.packageName,
                activityName = component?.className,
                visibleText = scan.text.toString().trim(),
                contentText = content?.takeIf { !blocked && scan.allVisibleNodesShareable }?.let { readable ->
                    readable.webUri?.host?.takeIf { it.isNotBlank() }
                        ?: readable.intent?.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()
                }?.take(AssistHandoff.MAX_TEXT_CHARS),
            ) to allowImage
        }.onFailure { Logger.w(TAG, "读取 Assist 上下文失败: ${it.message}") }
            .getOrDefault(AssistSnapshot() to false)

        current.acceptText(snapshot, allowScreenshot)
        finishCapture()
    }

    private fun finishCapture(timedOut: Boolean = false) {
        val result = capture?.takeResult(timedOut) ?: return
        val id = captureId
        capture = null
        handler.removeCallbacks(finishOnTimeout)
        encoding = scope.launch {
            val screenshot = result.image?.takeIf { screenshotUnlocked() }?.let { image ->
                withContext(Dispatchers.Default) {
                    runCatching { encodeChatImage(image) }
                        .onFailure { Logger.w(TAG, "无法准备截图：${it.javaClass.simpleName}") }
                        .getOrNull()?.takeIf(String::isNotBlank)
                }
            }
            val snapshot = result.snapshot.copy(imageBase64 = screenshot?.takeIf { screenshotUnlocked() })
            openAssistPreview(context, id, snapshot)
            // 结束这次系统会话，让晚到的图像回调留在原来的会话实例。
            finish()
        }
    }

    private fun screenshotUnlocked(): Boolean = keyguard?.let { !it.isDeviceLocked && !it.isKeyguardLocked } == true

    /**
     * 从 AssistStructure 里按顺序收集可见文字。
     *
     * 有节点上限：某些列表页的节点数能到几千，全遍历会拖慢助理唤起。
     */
    private class ScreenScan {
        val text = StringBuilder()
        var allVisibleNodesShareable = true
        var visited = 0
    }

    private fun scanStructure(structure: AssistStructure): ScreenScan {
        val scan = ScreenScan()
        for (index in 0 until structure.windowNodeCount) {
            val root = structure.getWindowNodeAt(index).rootViewNode
            if (root.visibility != View.VISIBLE) scan.allVisibleNodesShareable = false
            walk(root, scan, depth = 0)
        }
        return scan
    }

    private fun walk(node: AssistStructure.ViewNode, scan: ScreenScan, depth: Int) {
        if (scan.visited >= MAX_NODES || depth >= MAX_DEPTH) {
            scan.allVisibleNodesShareable = false
            return
        }
        scan.visited++
        if (node.visibility != View.VISIBLE) return
        if (node.isAssistBlocked || isSensitive(node)) {
            scan.allVisibleNodesShareable = false
            return
        }
        appendVisibleText(scan.text, node.text)
        appendVisibleText(scan.text, node.contentDescription)
        for (index in 0 until node.childCount) {
            if (scan.visited >= MAX_NODES) {
                scan.allVisibleNodesShareable = false
                return
            }
            walk(node.getChildAt(index), scan, depth + 1)
        }
    }

    private fun appendVisibleText(builder: StringBuilder, text: CharSequence?) {
        val room = AssistHandoff.MAX_TEXT_CHARS - builder.length
        if (room <= 0 || text.isNullOrBlank()) return
        builder.append(text.take(room))
        if (builder.length < AssistHandoff.MAX_TEXT_CHARS) builder.appendLine()
    }

    private fun isSensitive(node: AssistStructure.ViewNode): Boolean {
        val variation = node.inputType and InputType.TYPE_MASK_VARIATION
        val password = when (node.inputType and InputType.TYPE_MASK_CLASS) {
            InputType.TYPE_CLASS_NUMBER -> variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD
            InputType.TYPE_CLASS_TEXT -> variation in PASSWORD_TEXT_VARIATIONS
            else -> false
        }
        return password || node.autofillHints.orEmpty().any { it.lowercase() in SENSITIVE_HINTS }
    }

    private companion object {
        const val TAG = "MuseAssist"
        const val MAX_NODES = 2_000
        const val MAX_DEPTH = 80
        const val CAPTURE_TIMEOUT_MS = 750L
        val PASSWORD_TEXT_VARIATIONS = setOf(
            InputType.TYPE_TEXT_VARIATION_PASSWORD,
            InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD,
            InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD,
        )
        val SENSITIVE_HINTS = setOf("password", "newpassword", "otp", "smsotpcode", "creditcardnumber", "creditcardsecuritycode")
    }
}
