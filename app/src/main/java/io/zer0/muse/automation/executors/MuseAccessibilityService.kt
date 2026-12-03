package io.zer0.muse.automation.executors

import android.view.accessibility.AccessibilityEvent
import io.zer0.common.Logger
import io.zer0.muse.data.agentbot.AgentTeachRecorder
import io.zer0.muse.data.agentbot.TeachAppVersionReader
import io.zer0.muse.data.agentbot.TeachEventSanitizer
import org.koin.core.context.GlobalContext

/**
 * Muse 无障碍服务的主 App 组件。
 *
 * 组件名保持在 [io.zer0.muse.automation.executors.MuseAccessibilityService],
 * 这样已经在系统设置中开启过旧版本服务的用户可以继续沿用同一个授权项。
 * 具体读屏、手势和输入实现统一继承自 :accessibility 模块,避免主 App 与库模块
 * 各注册一份服务导致“系统已开启但应用检查的是另一份实例”。
 */
class MuseAccessibilityService : io.zer0.muse.accessibility.MuseAccessibilityService() {

    /**
     * 示范录制器（Koin 单例）。
     *
     * 服务与 ViewModel 必须拿到同一个实例，否则界面上的录制状态永远不变。
     */
    @Volatile
    private var teachRecorder: AgentTeachRecorder? = null
    private val appVersions by lazy { TeachAppVersionReader.installed(applicationContext) }

    override fun onServiceConnected() {
        super.onServiceConnected()
        teachRecorder = runCatching { GlobalContext.getOrNull()?.get<AgentTeachRecorder>() }
            .onFailure { error ->
                Logger.w(TAG, "示范录制器获取失败，Teach Mode 事件捕获关闭: ${error.message}", error)
            }
            .getOrNull()
    }

    /**
     * 示范录制只在 recording == true 时工作；空闲路径只做一次引用与状态读取，不创建事件对象。
     */
    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        super.onAccessibilityEvent(event)
        if (event == null) return
        val recorder = teachRecorder ?: return
        val state = recorder.state.value
        if (!state.recording) return
        val rawEvent = event.toTeachRawEvent()
        val decision = TeachEventSanitizer.decide(
            event = rawEvent,
            recordedSteps = state.steps.size,
            startedAt = state.startedAt,
            now = System.currentTimeMillis(),
        )
        when (decision) {
            is TeachEventSanitizer.Decision.Record -> recorder.recordStructuredStep(
                action = decision.action,
                targetApp = decision.targetApp,
                targetPackage = decision.targetPackage,
                targetText = decision.targetText,
                contentDesc = decision.contentDesc,
                resourceIdHint = decision.resourceIdHint,
                actionKind = decision.actionKind,
                appVersion = decision.targetPackage.takeIf(String::isNotBlank)?.let(appVersions::read),
                selectorMatchCount = if (decision.actionKind == "click" && decision.resourceIdHint.isNotBlank() &&
                    rawEvent.viewId.substringAfterLast('/') == decision.resourceIdHint
                ) {
                    countRecordedSelectorMatches(event.windowId, decision.targetPackage, rawEvent.viewId)
                } else {
                    null
                },
            )
            is TeachEventSanitizer.Decision.Blocked -> Unit
            TeachEventSanitizer.Decision.Ignored -> Unit
        }
    }

    private fun countRecordedSelectorMatches(windowId: Int, packageName: String, viewId: String): Int? {
        val root = rootInActiveWindow ?: return null
        return try {
            // 点击可能已经切换页面，只有仍在同一窗口时的控件树可以作为试跑依据。
            if (root.windowId != windowId || root.packageName?.toString() != packageName) return null
            val matches = root.findAccessibilityNodeInfosByViewId(viewId)
            try {
                matches.count { it.isVisibleToUser && it.isEnabled && !it.isPassword }
            } finally {
                matches.forEach { it.recycle() }
            }
        } catch (error: RuntimeException) {
            Logger.w(TAG, "无法读取示范控件的匹配数", error)
            null
        } finally {
            root.recycle()
        }
    }

    private fun AccessibilityEvent.toTeachRawEvent(): TeachEventSanitizer.RawEvent {
        val sourceNode = source
        return try {
            TeachEventSanitizer.RawEvent(
                eventType = eventType,
                packageName = packageName?.toString().orEmpty(),
                className = className?.toString().orEmpty(),
                viewId = sourceNode?.viewIdResourceName.orEmpty(),
                text = text?.joinToString(separator = "") { chunk -> chunk?.toString().orEmpty() },
                contentDescription = contentDescription?.toString(),
                isEditable = sourceNode?.isEditable == true,
                isPassword = isPassword || sourceNode?.isPassword == true,
                timestamp = System.currentTimeMillis(),
            )
        } finally {
            sourceNode?.recycle()
        }
    }

    companion object {
        private const val TAG = "MuseA11yService"

        /** 当前主 App 无障碍服务实例;基类实例由系统生命周期负责维护。 */
        val instance: MuseAccessibilityService?
            get() = io.zer0.muse.accessibility.MuseAccessibilityService.instance as? MuseAccessibilityService

        /** 服务是否已经完成系统连接。 */
        fun isConnected(): Boolean = instance != null
    }
}
