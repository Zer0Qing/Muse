package io.zer0.muse.notification

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.os.Build
import android.os.SystemClock
import androidx.compose.ui.graphics.toArgb
import androidx.core.app.NotificationCompat
import coil.Coil
import coil.request.ImageRequest
import coil.request.SuccessResult
import io.zer0.common.Logger
import io.zer0.common.resultOf
import io.zer0.muse.MainActivity
import io.zer0.muse.R
import io.zer0.muse.data.assistant.AssistantEntity
import io.zer0.muse.proactive.ProactiveDismissProtocol
import io.zer0.muse.proactive.ProactiveDismissReceiver
import io.zer0.muse.ui.theme.presets.WarmPaperTheme
import io.zer0.muse.util.GlobalCoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

internal fun isMuseProactiveNotificationId(id: Int): Boolean = MuseNotificationIdPolicy.isProactiveId(id)

/**
 * Phase 8.10: 消息生成通知管理器。
 *
 * 3 个通知渠道:
 *  - [CHANNEL_CHAT_COMPLETED]: 后台流式生成完成时弹出(应用在后台)
 *  - [CHANNEL_CHAT_LIVE_UPDATE]: 流式生成中的实时更新通知(前台进度条/后台可见)
 *  - [CHANNEL_WEB_SERVER]: Phase 8.11 Web 服务器运行状态通知(常驻)
 *
 * 设计:
 *  - 所有渠道 LOW importance(不发声,仅状态栏 + 横幅)
 *  - 渠道在 [MuseApp.onCreate] 通过 [ensureChannels] 一次性创建
 *  - PendingIntent 始终指向 [MainActivity],再按通知目标进入对应功能
 *  - 前台时不发 chat_completed 通知(避免干扰),仅后台生成完成才发
 *
 * 权限:
 *  - Android 13+ 需 POST_NOTIFICATIONS 运行时权限(由调用方在 UI 层申请)
 *  - Android 12- 不需要运行时权限,直接通知
 */
class MuseNotificationManager(private val context: Context) {

    private val nm: NotificationManager =
        context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    // v2.0: 流式进度通知节流 — 主线程只写入最新请求,真正的 notify 在 IO 协程里
    // 合并发送(最多 1 次/秒),避免高频通知更新拖慢聊天页。
    private data class LiveProgressRequest(
        val sessionTitle: String,
        val currentChars: Int,
        val isStreaming: Boolean,
        val target: MuseNotificationTarget,
    )

    private val liveProgressRequests = MutableStateFlow<LiveProgressRequest?>(null)
    private val liveProgressScope = CoroutineScope(SupervisorJob() + Dispatchers.IO + GlobalCoroutineExceptionHandler)
    private var lastLiveProgressSentAt = 0L

    init {
        liveProgressScope.launch {
            liveProgressRequests.collect { request ->
                if (request == null) return@collect
                if (!request.isStreaming) {
                    lastLiveProgressSentAt = SystemClock.elapsedRealtime()
                    resultOf { nm.cancel(NOTIF_ID_LIVE_UPDATE) }
                    return@collect
                }
                // 节流:未到间隔先等待;等待期间新状态会覆盖,始终发送最新值
                val elapsed = SystemClock.elapsedRealtime() - lastLiveProgressSentAt
                if (elapsed < LIVE_PROGRESS_MIN_INTERVAL_MS) {
                    delay(LIVE_PROGRESS_MIN_INTERVAL_MS - elapsed)
                }
                val latest = liveProgressRequests.value ?: return@collect
                if (!latest.isStreaming) {
                    lastLiveProgressSentAt = SystemClock.elapsedRealtime()
                    resultOf { nm.cancel(NOTIF_ID_LIVE_UPDATE) }
                    return@collect
                }
                lastLiveProgressSentAt = SystemClock.elapsedRealtime()
                val notif = buildGenerationNotification(latest.sessionTitle, latest.currentChars, latest.target)
                resultOf { nm.notify(NOTIF_ID_LIVE_UPDATE, notif) }
                    .onError { msg, t ->
                        Logger.w(TAG, "updateLiveProgress failed: $msg")
                        // 权限被拒不是普通失败:记下来,让前台界面在合适的时机提出授权请求
                        if (t is SecurityException) NotificationPermissionBus.needed.value = true
                    }
            }
        }
    }

    /** 一次性创建全部渠道(幂等,Android 8.0+ 必需)。 */
    fun ensureChannels() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val channels = listOf(
            NotificationChannel(
                CHANNEL_CHAT_COMPLETED,
                context.getString(R.string.notif_channel_chat_completed_name),
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = context.getString(R.string.notif_channel_chat_completed_desc)
                setShowBadge(false)
            },
            NotificationChannel(
                CHANNEL_CHAT_LIVE_UPDATE,
                context.getString(R.string.notif_channel_chat_live_update_name),
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = context.getString(R.string.notif_channel_chat_live_update_desc)
                setShowBadge(false)
            },
            NotificationChannel(
                CHANNEL_WEB_SERVER,
                context.getString(R.string.connection_service_title),
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = context.getString(R.string.connection_service_notification_desc)
                setShowBadge(false)
            },
            // 主动消息:IMPORTANCE_HIGH,有声音,因为这是"助手主动联系用户",要像收到即时消息一样吸引注意
            NotificationChannel(
                CHANNEL_PROACTIVE_MESSAGE,
                context.getString(R.string.notif_channel_proactive_message_name),
                NotificationManager.IMPORTANCE_HIGH,
            ).apply {
                description = context.getString(R.string.notif_channel_proactive_message_desc)
                setShowBadge(true)
            },
            // 常驻保活服务的前台通知渠道。前台服务必须挂一条有效通知，
            // 渠道缺失时系统会直接丢弃通知并抛 CannotPostForegroundServiceNotificationException。
            NotificationChannel(
                CHANNEL_KEEP_ALIVE,
                context.getString(R.string.keep_alive_notification_title),
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = context.getString(R.string.keep_alive_notification_text)
                setShowBadge(false)
            },
        )
        channels.forEach { nm.createNotificationChannel(it) }
        Logger.i(TAG, "Notification channels ensured")
    }

    /**
     * 显示"消息生成完成"通知(应用在后台时调用)。
     * @param sessionTitle 会话标题
     * @param preview 预览文本(消息前 50 字)
     */
    fun notifyChatCompleted(sessionTitle: String, preview: String, target: MuseNotificationTarget = MuseNotificationTarget.Chat) {
        val notif = NotificationCompat.Builder(context, CHANNEL_CHAT_COMPLETED)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(context.getString(R.string.notif_chat_completed_title, sessionTitle))
            .setContentText(preview.take(NOTIF_PREVIEW_MAX_LEN))
            .setStyle(NotificationCompat.BigTextStyle().bigText(preview))
            .setContentIntent(buildMainActivityPendingIntent(target))
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
        // M2-1: 改用 resultOf{}
        resultOf { nm.notify(NOTIF_ID_CHAT_COMPLETED, notif) }
            .onError { msg, t ->
                Logger.w(TAG, "notifyChatCompleted failed: $msg")
                // 权限被拒不是普通失败:记下来,让前台界面在合适的时机提出授权请求
                if (t is SecurityException) NotificationPermissionBus.needed.value = true
            }
    }

    /**
     * v2.0.1: "等待批准"通知 — 审批请求挂起且应用不在前台时提醒用户
     * （对齐 Meta Muse 的"需要批准时回来找你"；前台时静默，避免打扰）。
     */
    fun notifyChatPendingApproval(toolLabel: String) {
        if (isAppInForeground()) return
        val notif = NotificationCompat.Builder(context, CHANNEL_CHAT_COMPLETED)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(context.getString(R.string.notif_chat_pending_approval_title))
            .setContentText(context.getString(R.string.notif_chat_pending_approval_text, toolLabel))
            .setContentIntent(buildMainActivityPendingIntent(MuseNotificationTarget.Chat))
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .build()
        resultOf { nm.notify(NOTIF_ID_CHAT_PENDING_APPROVAL, notif) }
            .onError { msg, t ->
                Logger.w(TAG, "notifyChatPendingApproval failed: $msg")
                // 权限被拒不是普通失败:记下来,让前台界面在合适的时机提出授权请求
                if (t is SecurityException) NotificationPermissionBus.needed.value = true
            }
    }

    /** A task decision is a prompt, not a completion. Never expose its contents on the lock screen. */
    fun notifyAgentDecision(
        policy: String,
        target: MuseNotificationTarget.AgentDecision,
        title: String,
        text: String,
    ) {
        if (policy == "never") return
        val unlocked = context.getSystemService(android.app.KeyguardManager::class.java)?.isKeyguardLocked != true
        val interactive = context.getSystemService(android.os.PowerManager::class.java)?.isInteractive != false
        if (policy != "always" && unlocked && interactive && isAppInForeground()) return
        val notif = NotificationCompat.Builder(context, CHANNEL_CHAT_COMPLETED)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(buildMainActivityPendingIntent(target))
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .build()
        resultOf { nm.notify(target.requestKey, NOTIF_ID_CHAT_PENDING_APPROVAL, notif) }
            .onError { msg, t ->
                Logger.w(TAG, "notifyAgentDecision failed: $msg")
                if (t is SecurityException) NotificationPermissionBus.needed.value = true
            }
    }

    fun cancelAgentDecision(target: MuseNotificationTarget.AgentDecision) {
        resultOf { nm.cancel(target.requestKey, NOTIF_ID_CHAT_PENDING_APPROVAL) }
            .onError { msg, _ -> Logger.w(TAG, "cancelAgentDecision failed: $msg") }
    }

    /**
     * v0.32: 带策略的"回复完成"通知。
     *
     * 根据用户设置的通知策略决定是否发通知:
     *  - "never": 从不发通知
     *  - "when_unfocused": 应用不在前台时才发(默认行为,避免前台干扰)
     *  - "always": 总是发通知
     *
     * @param policy 通知策略字符串
     * @param sessionTitle 会话标题
     * @param preview 预览文本
     */
    fun notifyChatCompletedWithPolicy(
        policy: String,
        sessionTitle: String,
        preview: String,
        target: MuseNotificationTarget = MuseNotificationTarget.Chat,
    ) {
        when (policy) {
            "never" -> return
            "always" -> notifyChatCompleted(sessionTitle, preview, target)
            // when_unfocused 或未知值:默认 when_unfocused 行为(仅应用不在前台时通知)
            else -> {
                if (!isAppInForeground()) {
                    notifyChatCompleted(sessionTitle, preview, target)
                }
            }
        }
    }

    internal fun shouldPostCompletionNotice(policy: String): Boolean =
        policy != "never" && (policy == "always" || !isAppInForeground())

    internal fun postWorkflowCompletionNotice(
        policy: String,
        runId: String,
        target: MuseNotificationTarget,
        title: String,
    ): QueuedNotificationDelivery.PostResult {
        if (policy == "never") return QueuedNotificationDelivery.PostResult.HANDLED
        val tag = "routine-workflow:$runId"
        if (nm.activeNotifications.any { it.tag == tag && it.id == NOTIF_ID_CHAT_COMPLETED }) {
            return QueuedNotificationDelivery.PostResult.HANDLED
        }
        if (!shouldPostCompletionNotice(policy)) return QueuedNotificationDelivery.PostResult.DEFERRED
        val filter = nm.currentInterruptionFilter
        if (filter == NotificationManager.INTERRUPTION_FILTER_NONE || filter == NotificationManager.INTERRUPTION_FILTER_ALARMS) {
            return QueuedNotificationDelivery.PostResult.DEFERRED
        }
        val channel = nm.getNotificationChannel(CHANNEL_CHAT_COMPLETED)
        if (!nm.areNotificationsEnabled() || channel == null || channel.importance == NotificationManager.IMPORTANCE_NONE) {
            return QueuedNotificationDelivery.PostResult.RETRY
        }
        val notification = NotificationCompat.Builder(context, CHANNEL_CHAT_COMPLETED)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(title)
            .setContentIntent(buildMainActivityPendingIntent(target))
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .build()
        if (resultOf { nm.notify(tag, NOTIF_ID_CHAT_COMPLETED, notification) }
                .onError { _, error ->
                    if (error is SecurityException) NotificationPermissionBus.needed.value = true
                    Logger.w(TAG, "Workflow notification failed: ${error?.javaClass?.simpleName}")
                }.isSuccess
        ) {
            return QueuedNotificationDelivery.PostResult.HANDLED
        }
        return QueuedNotificationDelivery.PostResult.RETRY
    }

    /**
     * v0.32: 检查应用是否在前台(用 ActivityManager)。
     * 用于通知策略判断,避免在前台时打扰用户。
     */
    @android.annotation.SuppressLint("DiscouragedApi")
    private fun isAppInForeground(): Boolean {
        // M2-1: 改用 resultOf{}
        return resultOf {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                am.appTasks.firstOrNull()?.taskInfo?.topActivity?.packageName == context.packageName
            } else {
                @Suppress("DEPRECATION")
                am.runningAppProcesses.any {
                    it.importance == android.app.ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND &&
                        it.processName == context.packageName
                }
            }
        }.onError { msg, _ -> Logger.w(TAG, "isAppInForeground failed: $msg") }.getOrNull() ?: false
    }

    /**
     * 审查修复 (2.0 B-34): 暴露前台判定 — 主动消息/每日总结等 HIGH 发声渠道统一使用,
     * 避免"前台静默"逻辑在各调用方重复实现。
     */
    fun isAppForeground(): Boolean = isAppInForeground()

    /**
     * 显示"主动消息"通知(助手像真人一样主动给用户发消息时调用)。
     *
     * v0.44: 通知栏大图标改用助手头像(图片/Emoji/首字母),不再统一用 app 图标。
     * 头像加载失败或无头像时回退到默认小图标。
     *
     * 用 IMPORTANCE_HIGH 渠道,有声音 + 横幅,吸引像收到即时消息一样的注意。
     * 标题用"$assistantName 来消息了",正文是消息预览(截断 100 字),
     * BigTextStyle 展开完整内容;点击跳转 MainActivity 回到聊天页。
     *
     * @param assistant 助手实体(取 name + 头像)
     * @param preview 主动消息完整内容
     * @param outcomeId 这条消息在结果账里的 id：有它才能在通知上挂「这次不用」
     */
    suspend fun notifyProactiveMessage(
        assistant: AssistantEntity,
        preview: String,
        target: MuseNotificationTarget = MuseNotificationTarget.Chat,
        outcomeId: String? = null,
        notificationId: Int = outcomeId?.let { MuseNotificationIdPolicy.notificationIdForOutcome(it) }
            ?: MuseNotificationIdPolicy.notificationIdForOutcome(assistant.id),
    ): Boolean = notifyProactiveMessage(
        assistantName = assistant.name,
        avatarAssistant = assistant,
        preview = preview,
        target = target,
        outcomeId = outcomeId,
        notificationId = notificationId,
    )

    suspend fun notifyProactiveMessage(
        assistantName: String,
        preview: String,
        target: MuseNotificationTarget,
        outcomeId: String,
        notificationId: Int,
    ): Boolean = notifyProactiveMessage(
        assistantName = assistantName,
        avatarAssistant = null,
        preview = preview,
        target = target,
        outcomeId = outcomeId,
        notificationId = notificationId,
    )

    private suspend fun notifyProactiveMessage(
        assistantName: String,
        avatarAssistant: AssistantEntity?,
        preview: String,
        target: MuseNotificationTarget,
        outcomeId: String?,
        notificationId: Int,
    ): Boolean {
        // v1.0.80: 主动消息是"助手主动联系用户",即使前台也应走系统通知 —
        // 用户可能没盯着会话(在看别的页面/别的 app),即时消息式通知不能被前台判断拦截。
        // 原 B-15 前台拦截导致:设置页"测试主动消息"时 App 必然前台,通知永远不发,
        // 用户无法验证(反馈:主动消息有了但通知栏没有)。主动消息有每日上限+评分引擎,不会高频打扰。
        val safeAssistantName = assistantName.ifBlank { "muse" }
        val avatar = avatarAssistant?.let { loadAssistantAvatar(it) }
        val builder = NotificationCompat.Builder(context, CHANNEL_PROACTIVE_MESSAGE)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(context.getString(R.string.notif_proactive_message_title, safeAssistantName))
            .setContentText(preview.take(NOTIF_PREVIEW_MAX_LEN))
            .setStyle(NotificationCompat.BigTextStyle().bigText(preview))
            .setContentIntent(buildMainActivityPendingIntent(target))
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
        // v0.44: 头像加载成功才设 largeIcon,否则用默认小图标
        if (avatar != null) builder.setLargeIcon(avatar)
        // 「这次不用」：通知被划掉只是「现在不想看」，点这个按钮才是「这条不该发」。
        // 两者在结果账里是不同的信号，所以不能靠 setAutoCancel 顺带处理。
        if (outcomeId != null) {
            builder.addAction(
                R.drawable.ic_quick_capture_close,
                context.getString(R.string.notif_proactive_action_dismiss),
                buildDismissIntent(outcomeId, notificationId),
            )
        }
        val notif = builder.build()
        return try {
            nm.notify(notificationId, notif)
            true
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            val msg = e.message ?: e::class.java.simpleName
            // Android 13+ may reject notification posting when runtime permission is denied.
            if (e is SecurityException) {
                Logger.e(TAG, "notifyProactiveMessage denied (通知权限被拒, Android 13+ 需 POST_NOTIFICATIONS): $msg", e)
                NotificationPermissionBus.needed.value = true
            } else {
                Logger.w(TAG, "notifyProactiveMessage failed: $msg")
            }
            false
        }
    }

    /**
     * 主动消息通知会被系统拦下的原因;null 表示看不出拦裁项。
     *
     * 只回答「发了之后到底有没有可能显示」——不改变发送时机与内容。
     * 系统级拦截不会抛异常(notify 静默入队后被丢弃),调用方从返回值看不出来,
     * 所以主动消息链路用它把「没发通知」和「发了但系统会丢掉」分开记。
     */
    fun proactiveNotificationBlocker(): String? = when {
        !nm.areNotificationsEnabled() -> "系统通知权限已关闭"
        nm.getNotificationChannel(CHANNEL_PROACTIVE_MESSAGE)?.importance == NotificationManager.IMPORTANCE_NONE ->
            "主动消息通知渠道已被关闭"
        else -> null
    }

    /**
     * v0.44: 加载助手头像为 Bitmap(用于通知栏大图标)。
     *
     * 优先级:① 图片头像(avatarImageUrl,Coil 加载)→ ② Emoji 头像(Canvas 画)→ ③ 名称首字母(Canvas 画)。
     * 任一失败返回 null,调用方回退到默认小图标。
     *
     * 颜色取自默认暖纸主题(WarmPaperTheme.lightScheme)的 primary / surfaceVariant / onSurfaceVariant,
     * 通知栏不依赖 Compose 运行时,故直接取静态预设主题的色值。
     */
    private suspend fun loadAssistantAvatar(assistant: AssistantEntity): Bitmap? {
        // H2-1: 改用 resultOf{}(正确重抛 CancellationException,loader.execute 是 suspend)
        return resultOf {
            when {
                // ① 图片头像:用 Coil 加载为 Bitmap
                assistant.hasImageAvatar() -> {
                    val loader = Coil.imageLoader(context)
                    val req = ImageRequest.Builder(context)
                        .data(assistant.avatarImageUrl)
                        .size(AVATAR_SIZE)
                        .build()
                    val result = loader.execute(req)
                    (result as? SuccessResult)?.drawable?.let { d ->
                        (d as? android.graphics.drawable.BitmapDrawable)?.bitmap
                    }
                }
                // ② Emoji 头像:Canvas 画到 AVATAR_SIZE x AVATAR_SIZE,背景圆形 primary 色
                assistant.avatarEmoji.isNotBlank() -> renderTextAvatar(
                    text = assistant.avatarEmoji,
                    bgColor = WarmPaperTheme.lightScheme.primary.toArgb(),
                    textColor = WarmPaperTheme.lightScheme.onPrimary.toArgb(),
                )
                // ③ 名称首字母:Canvas 画到 AVATAR_SIZE x AVATAR_SIZE,背景圆形 surfaceVariant 色,文字 onSurfaceVariant 色
                else -> {
                    val initial = assistant.name.firstOrNull()?.toString()?.ifBlank { "A" } ?: "A"
                    renderTextAvatar(
                        text = initial,
                        bgColor = WarmPaperTheme.lightScheme.surfaceVariant.toArgb(),
                        textColor = WarmPaperTheme.lightScheme.onSurfaceVariant.toArgb(),
                    )
                }
            }
        }.onError { msg, _ -> Logger.w(TAG, "加载头像失败: $msg") }.getOrNull()
    }

    /**
     * v0.44: 用 Canvas 把文字(Emoji 或首字母)画到 96x96 圆形 Bitmap 上。
     *
     * @param text 要画的文字
     * @param bgColor 圆形背景色(Android int)
     * @param textColor 文字色(Android int)
     */
    private fun renderTextAvatar(text: String, bgColor: Int, textColor: Int): Bitmap {
        val size = AVATAR_SIZE
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = bgColor
            style = Paint.Style.FILL
        }
        canvas.drawCircle(size / 2f, size / 2f, size / 2f, paint)
        paint.color = textColor
        paint.textSize = size * TEXT_SIZE_RATIO
        paint.textAlign = Paint.Align.CENTER
        val baseline = size / 2f - (paint.fontMetrics.ascent + paint.fontMetrics.descent) / 2
        canvas.drawText(text, size / 2f, baseline, paint)
        return bmp
    }

    /**
     * 更新流式生成进度通知(可被同一 NOTIF_ID 反复更新)。
     * @param sessionTitle 会话标题
     * @param currentChars 当前已生成字符数
     * @param isStreaming 是否仍在生成(false 时取消通知)
     */
    fun updateLiveProgress(
        sessionTitle: String,
        currentChars: Int,
        isStreaming: Boolean,
        target: MuseNotificationTarget = MuseNotificationTarget.Chat,
    ) {
        // v2.0: 只入队最新状态并立即返回,实际通知由 IO 协程节流发送(≤1 次/秒)
        liveProgressRequests.value = LiveProgressRequest(sessionTitle, currentChars, isStreaming, target)
    }

    /**
     * v2.5.0: 立即取消进度通知(同步,不走节流队列)。
     * 供前台服务 stopForeground 前调用 —— startForeground 的通知无法被异步节流
     * 的 cancel 可靠移除,必须与 stopForeground 同步配合。
     */
    fun clearLiveProgress() {
        liveProgressRequests.value = null
        lastLiveProgressSentAt = 0L
        resultOf { nm.cancel(NOTIF_ID_LIVE_UPDATE) }
            .onError { msg, _ -> Logger.w(TAG, "clearLiveProgress failed: $msg") }
    }

    /**
     * v1.43: 构建前台服务使用的流式生成通知。
     *
     * 与 [updateLiveProgress] 共用同一渠道和 ID,保证服务启动与后续更新一致。
     */
    fun buildGenerationNotification(
        sessionTitle: String,
        currentChars: Int,
        target: MuseNotificationTarget = MuseNotificationTarget.Chat,
    ) = NotificationCompat.Builder(context, CHANNEL_CHAT_LIVE_UPDATE)
        .setSmallIcon(R.mipmap.ic_launcher)
        .setContentTitle(context.getString(R.string.notif_live_progress_title, sessionTitle))
        .setContentText(context.getString(R.string.notif_live_progress_text, currentChars))
        .setOngoing(true)
        .setOnlyAlertOnce(true)
        .setProgress(0, 0, true) // 不确定进度条
        .setContentIntent(buildMainActivityPendingIntent(target))
        .setPriority(NotificationCompat.PRIORITY_LOW)
        .build()

    /**
     * 工具阶段投影（对比清单 P2-03）：把"正在执行哪个工具"投到系统通知。
     *
     * 与流式进度共用同一个低优先级渠道，但用独立 ID —— 两者可以同时存在
     * （一边生成一边调工具），互相覆盖会让用户看到跳动的内容。
     *
     * **降级**：通知被系统或用户关掉时直接返回，不报错也不弹提示 ——
     * 这是"没有通知"而不是"任务失败"，静默跳过才符合预期。
     */
    fun updateTaskStage(text: String?, target: MuseNotificationTarget = MuseNotificationTarget.Chat) {
        if (text.isNullOrBlank()) {
            resultOf { nm.cancel(NOTIF_ID_TASK_STAGE) }
            return
        }
        if (!notificationsAllowed()) return
        val stopIntent = PendingIntent.getBroadcast(
            context,
            0,
            android.content.Intent(context, TaskStageActionReceiver::class.java)
                .setAction(TaskStageActionReceiver.ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val notif = NotificationCompat.Builder(context, CHANNEL_CHAT_LIVE_UPDATE)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(context.getString(R.string.notif_task_stage_title))
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setProgress(0, 0, true)
            .setContentIntent(buildMainActivityPendingIntent(target))
            .addAction(0, context.getString(R.string.notif_task_stage_stop), stopIntent)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
        resultOf { nm.notify(NOTIF_ID_TASK_STAGE, notif) }
            .onError { msg, t ->
                Logger.w(TAG, "updateTaskStage failed: $msg")
                // 权限被拒不是普通失败:记下来,让前台界面在合适的时机提出授权请求
                if (t is SecurityException) NotificationPermissionBus.needed.value = true
            }
    }

    private fun notificationsAllowed(): Boolean = runCatching { nm.areNotificationsEnabled() }.getOrDefault(false)

    /**
     * 显示/更新 Web 服务器运行状态通知(常驻,直到服务器停止)。
     * @param port 监听端口
     * @param isRunning true 显示"运行中",false 取消通知
     */
    fun updateWebServerStatus(port: Int, isRunning: Boolean, target: MuseNotificationTarget = MuseNotificationTarget.ConnectionService) {
        if (!isRunning) {
            nm.cancel(NOTIF_ID_WEB_SERVER)
            return
        }
        val notif = NotificationCompat.Builder(context, CHANNEL_WEB_SERVER)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(context.getString(R.string.connection_service_notification_title))
            .setContentText(context.getString(R.string.connection_service_notification_text, port))
            .setOngoing(true)
            .setContentIntent(buildMainActivityPendingIntent(target))
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
        // M2-1: 改用 resultOf{}
        resultOf { nm.notify(NOTIF_ID_WEB_SERVER, notif) }
            .onError { msg, t ->
                Logger.w(TAG, "updateWebServerStatus failed: $msg")
                // 权限被拒不是普通失败:记下来,让前台界面在合适的时机提出授权请求
                if (t is SecurityException) NotificationPermissionBus.needed.value = true
            }
    }

    /**
     * v1.136: 显示定时提醒通知。
     *
     * @param title 通知标题
     * @param message 通知正文
     * @param notificationId 通知 id(用提醒 id 的 hashCode,便于取消)
     */
    fun notifyReminder(
        title: String,
        message: String,
        notificationId: Int,
        target: MuseNotificationTarget = MuseNotificationTarget.Home,
    ): Boolean {
        val notif = NotificationCompat.Builder(context, CHANNEL_PROACTIVE_MESSAGE)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(title)
            .setContentText(message.take(NOTIF_PREVIEW_MAX_LEN))
            .setStyle(NotificationCompat.BigTextStyle().bigText(message))
            .setContentIntent(buildMainActivityPendingIntent(target))
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .build()
        return resultOf {
            nm.notify(notificationId, notif)
            val channelEnabled = Build.VERSION.SDK_INT < Build.VERSION_CODES.O ||
                nm.getNotificationChannel(CHANNEL_PROACTIVE_MESSAGE)?.let { it.importance > NotificationManager.IMPORTANCE_NONE } == true
            nm.areNotificationsEnabled() && channelEnabled
        }
            .onError { msg, t ->
                Logger.w(TAG, "notifyReminder failed: $msg")
                // 权限被拒不是普通失败:记下来,让前台界面在合适的时机提出授权请求
                if (t is SecurityException) NotificationPermissionBus.needed.value = true
            }
            .getOrNull() == true
    }

    /**
     * F-04: 自动备份结果提醒(按失败原因分类)。
     *
     * 由 [io.zer0.muse.schedule.CloudBackupScheduler] 在定时自动备份完成后调用:
     * 成功/失败各发一条通知(失败提醒尤为重要,避免用户长期不知道备份中断)。
     * 失败进一步区分写入失败 / 读回校验失败,正文给出可执行提示;
     * [io.zer0.muse.backup.BackupService.CloudBackupOutcome.NOT_CONFIGURED] 不发通知(未配置不打扰用户)。
     * 复用 [notifyReminder] 的通用渠道与点击进入云备份页行为,固定通知 ID 便于覆盖。
     */
    fun notifyAutoBackup(outcome: io.zer0.muse.backup.BackupService.CloudBackupOutcome) {
        if (outcome == io.zer0.muse.backup.BackupService.CloudBackupOutcome.NOT_CONFIGURED) return
        val (titleRes, textRes) = when (outcome) {
            io.zer0.muse.backup.BackupService.CloudBackupOutcome.SUCCESS ->
                R.string.notif_auto_backup_success_title to R.string.notif_auto_backup_success_text
            io.zer0.muse.backup.BackupService.CloudBackupOutcome.WRITE_FAILED ->
                R.string.notif_auto_backup_failed_title to R.string.notif_auto_backup_failed_write_text
            io.zer0.muse.backup.BackupService.CloudBackupOutcome.VERIFY_FAILED ->
                R.string.notif_auto_backup_failed_title to R.string.notif_auto_backup_failed_verify_text
            io.zer0.muse.backup.BackupService.CloudBackupOutcome.NOT_CONFIGURED ->
                // 不可达(上方已 return),保留分支以满足 when 穷尽
                return
            // B-9: 备份密码失效,复用失败提醒文案
            io.zer0.muse.backup.BackupService.CloudBackupOutcome.PASSWORD_UNAVAILABLE ->
                R.string.notif_auto_backup_failed_title to R.string.notif_auto_backup_failed_write_text
        }
        notifyReminder(
            context.getString(titleRes),
            context.getString(textRes),
            NOTIF_ID_AUTO_BACKUP,
            MuseNotificationTarget.CloudBackup,
        )
    }

    /** 取消所有 muse 发出的通知。 */
    fun cancelAll() {
        resultOf {
            nm.cancel(NOTIF_ID_CHAT_COMPLETED)
            nm.cancel(NOTIF_ID_CHAT_PENDING_APPROVAL)
            nm.cancel(NOTIF_ID_LIVE_UPDATE)
            nm.cancel(NOTIF_ID_WEB_SERVER)
            // 旧版本使用固定 ID,保留兼容清理。
            nm.cancel(NOTIF_ID_PROACTIVE_MESSAGE)
            nm.cancel(NOTIF_ID_AUTO_BACKUP)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                nm.activeNotifications
                    .filter { isMuseProactiveNotificationId(it.id) || it.tag?.startsWith("agent-decision:") == true }
                    .forEach { nm.cancel(it.tag, it.id) }
            }
        }.onError { msg, _ -> Logger.w(TAG, "cancelAll failed: $msg") }
    }

    /** 构建带受控深链目标的 MainActivity PendingIntent。 */
    fun buildMainActivityPendingIntent(target: MuseNotificationTarget): PendingIntent {
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            data = target.deepLink
        }
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }
        val requestCode = target.requestKey.hashCode() and Int.MAX_VALUE
        return PendingIntent.getActivity(context, requestCode, intent, flags)
    }

    /**
     * 构建通知上「这次不用」按钮的 PendingIntent。
     *
     * requestCode 用通知 id：每条主动消息一个按钮，若共用同一个 PendingIntent，
     * 后发的会覆盖前一条的 extra，用户点老通知却记到新消息头上。
     */
    private fun buildDismissIntent(outcomeId: String, notifId: Int): PendingIntent {
        val intent = Intent(context, ProactiveDismissReceiver::class.java).apply {
            action = ProactiveDismissProtocol.ACTION_DISMISS
            putExtra(ProactiveDismissProtocol.EXTRA_OUTCOME_ID, outcomeId)
            putExtra(ProactiveDismissProtocol.EXTRA_NOTIFICATION_ID, notifId)
        }
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        return PendingIntent.getBroadcast(context, notifId, intent, flags)
    }

    companion object {
        private const val TAG = "MuseNotifMgr"
        const val CHANNEL_CHAT_COMPLETED = "chat_completed"
        const val CHANNEL_CHAT_LIVE_UPDATE = "chat_live_update"
        const val CHANNEL_WEB_SERVER = "web_server"
        const val CHANNEL_PROACTIVE_MESSAGE = "proactive_message"
        const val CHANNEL_KEEP_ALIVE = "muse_keep_alive"
        private const val NOTIF_ID_CHAT_COMPLETED = 1001
        private const val NOTIF_ID_CHAT_PENDING_APPROVAL = 1005
        private const val NOTIF_ID_LIVE_UPDATE = 1002

        /** 工具阶段通知：与流式进度分开，避免互相覆盖。 */
        private const val NOTIF_ID_TASK_STAGE = 1005

        // v2.0: 流式进度通知最小发送间隔(毫秒)
        private const val LIVE_PROGRESS_MIN_INTERVAL_MS = 900L
        private const val NOTIF_ID_WEB_SERVER = 1003
        private const val NOTIF_ID_PROACTIVE_MESSAGE = 1004

        // Keep auto-backup separate from the pending-approval notification.
        private const val NOTIF_ID_AUTO_BACKUP = 1006

        private const val NOTIF_PREVIEW_MAX_LEN = 200

        // L2-1: 头像尺寸(像素),用于 Coil 加载与 Canvas 绘制
        private const val AVATAR_SIZE = 96

        // L2-2: 文字头像中文字字号占头像尺寸的比例
        private const val TEXT_SIZE_RATIO = 0.5f
    }
}
