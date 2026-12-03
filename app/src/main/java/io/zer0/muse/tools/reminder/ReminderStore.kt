package io.zer0.muse.tools.reminder

import android.content.Context
import io.zer0.common.AppJson
import io.zer0.common.Logger
import io.zer0.muse.R
import io.zer0.muse.notification.MuseNotificationManager
import io.zer0.muse.notification.MuseNotificationTarget
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer

/**
 * v1.136: 本地定时提醒存储。
 *
 * 使用 JSON 文件持久化提醒列表,配合 [ReminderAlarmReceiver] + AlarmManager 在指定时间触发通知。
 * 提醒在触发后自动从存储中移除。
 *
 * v2.6.x: 除了「用户设的提醒」本身，条目还记录了闹钟是否真的排上了、用的是不是精确闹钟、
 * 上次排期失败的原始原因。这样 [io.zer0.muse.tools.ReminderToolsRegistrar] 的 `list_reminders`
 * 才能如实告诉用户「这条闹钟没排上，可能不会响」，而不是不管闹钟在不在都当成「未触发」列出。
 */
class ReminderStore(private val context: Context) {

    private val file by lazy { java.io.File(context.filesDir, "reminders/reminders.json") }

    /** 读改写共享锁：开机重排与前台重排可能并发，避免把文件写坏。 */
    private val ioLock get() = sharedIoLock

    @Volatile
    private var lastError: String? = null

    /** 消费最近一次损坏提示(UI 展示后调用)。 */
    fun consumeError(): String? {
        val e = lastError
        lastError = null
        return e
    }

    /** 读取全部提醒。 */
    fun list(): List<ReminderEntry> {
        return readAll()
    }

    /** 根据 id 获取单个提醒。 */
    fun get(id: String): ReminderEntry? {
        return readAll().find { it.id == id }
    }

    /**
     * 添加一条提醒并持久化（此时尚未排期，`alarmScheduledAt == 0`）。
     *
     * @return 提醒 id
     */
    fun add(
        title: String,
        message: String,
        triggerAtMillis: Long,
        id: String? = null,
        targetType: String = ReminderAlarmReceiver.TARGET_HOME,
        targetId: String = "",
    ): String {
        val entry = ReminderEntry(
            id = id?.takeIf { it.isNotBlank() } ?: java.util.UUID.randomUUID().toString(),
            title = title,
            message = message,
            triggerAtMillis = triggerAtMillis,
            createdAtMillis = System.currentTimeMillis(),
            targetType = targetType,
            targetId = targetId,
        )
        synchronized(ioLock) {
            val all = readAll().toMutableList().apply { add(entry) }
            writeAll(all)
        }
        return entry.id
    }

    /**
     * 记录一次投递结果。成功时由调用方决定是否移除；
     * 失败时保留条目，让用户在 `list_reminders` 中能看到并手动补发或标记处理。
     */
    fun markDelivery(id: String, delivered: Boolean, atMillis: Long = System.currentTimeMillis()): Boolean =
        synchronized(ioLock) {
            val all = readAll().toMutableList()
            val idx = all.indexOfFirst { it.id == id }
            if (idx >= 0) {
                all[idx] = all[idx].copy(
                    lastTriggerAtMillis = atMillis,
                    deliveryFailed = !delivered,
                )
                writeAll(all)
            }
            idx >= 0
        }

    /** 删除指定 id 的提醒。 */
    fun remove(id: String): Boolean = synchronized(ioLock) {
        val all = readAll().toMutableList()
        val removed = all.removeIf { it.id == id }
        if (removed) writeAll(all)
        removed
    }

    /** 记录一次成功排期（供 `list_reminders` 判定「已排期」）。 */
    fun markScheduled(id: String, exact: Boolean, atMillis: Long) = synchronized(ioLock) {
        val all = readAll().toMutableList()
        val idx = all.indexOfFirst { it.id == id }
        if (idx >= 0) {
            all[idx] = all[idx].copy(
                alarmScheduledAt = atMillis,
                scheduledExact = exact,
                scheduleError = null,
            )
            writeAll(all)
        }
    }

    /** 记录一次排期失败（供 `list_reminders` 判定「可能不会响」）。 */
    fun markScheduleFailed(id: String, error: String) = synchronized(ioLock) {
        val all = readAll().toMutableList()
        val idx = all.indexOfFirst { it.id == id }
        if (idx >= 0) {
            all[idx] = all[idx].copy(alarmScheduledAt = 0L, scheduleError = error)
            writeAll(all)
        }
    }

    /**
     * 重启后重新排期，并按原 ID 补发过期提醒。
     *
     * 每次投递仅更新当前文件里的对应条目，避免覆盖其他失败记录或并发新增内容。
     * 系统确认成功才移除该条；失败或确认前中断时保留原 ID，供后续继续核对。
     */
    fun rescheduleAll(now: Long = System.currentTimeMillis()): RescheduleSummary {
        // 开机广播与冷启动可能同时触发重排；用进程内互斥避免对同一批过期提醒重复补发。
        if (!rescheduleGuard.compareAndSet(false, true)) {
            Logger.i(TAG, "已有重排在执行，跳过本次")
            return RescheduleSummary(
                rescheduled = 0,
                catchUpNotified = 0,
                failed = 0,
                exact = ReminderAlarmScheduler.canScheduleExact(context),
            )
        }
        try {
            return rescheduleAllLocked(now)
        } finally {
            rescheduleGuard.set(false)
        }
    }

    private fun rescheduleAllLocked(now: Long): RescheduleSummary {
        val snapshot = synchronized(ioLock) { readAll() }
        if (snapshot.isEmpty()) {
            return RescheduleSummary(
                rescheduled = 0,
                catchUpNotified = 0,
                failed = 0,
                exact = ReminderAlarmScheduler.canScheduleExact(context),
            )
        }
        var rescheduled = 0
        var caughtUp = 0
        var failed = 0
        val remaining = mutableListOf<ReminderEntry>()
        val overdue = mutableListOf<ReminderEntry>()
        for (entry in snapshot) {
            if (entry.triggerAtMillis <= now) {
                // 已过期：只收集，不在这里发通知（不加入 remaining）。
                overdue.add(entry)
                caughtUp++
            } else {
                val res = ReminderAlarmScheduler.schedule(
                    context = context,
                    id = entry.id,
                    title = entry.title,
                    message = entry.message,
                    triggerAtMillis = entry.triggerAtMillis,
                    targetType = entry.targetType,
                    targetId = entry.targetId,
                )
                if (res.scheduled) {
                    rescheduled++
                    remaining.add(
                        entry.copy(alarmScheduledAt = now, scheduledExact = res.exact, scheduleError = null),
                    )
                } else {
                    failed++
                    remaining.add(entry.copy(alarmScheduledAt = 0L, scheduleError = res.error ?: "alarm_schedule_failed"))
                }
            }
        }
        synchronized(ioLock) {
            val updates = remaining.associateBy { it.id }
            writeAll(readAll().map { current -> updates[current.id]?.takeIf {
                snapshot.firstOrNull { old -> old.id == current.id } == current
            } ?: current })
        }
        var deliveredCount = 0
        overdue.forEach { entry ->
            // 保留原条目直到取得投递结果，后续条目的回写不能覆盖本条失败状态。
            if (synchronized(ioLock) { readAll().none { it == entry } }) return@forEach
            val pending = ReminderDeliveryLedger.beginDelivery(null, now)
            val title = context.getString(R.string.tool_reminder_catchup_title, entry.title)
            val delivered = postReminderNotification(title, entry)
            val confirmed = ReminderDeliveryLedger.confirm(pending, delivered, now)
            synchronized(ioLock) {
                val all = readAll().toMutableList()
                val idx = all.indexOfFirst { it.id == entry.id }
                if (idx >= 0 && all[idx] == entry) {
                    if (ReminderDeliveryLedger.isRemovable(confirmed)) all.removeAt(idx)
                    else all[idx] = all[idx].copy(
                        lastTriggerAtMillis = now,
                        deliveryFailed = !ReminderDeliveryLedger.isRemovable(confirmed),
                    )
                }
                writeAll(all)
            }
            if (delivered) deliveredCount++
            Logger.i(TAG, "补发错过的提醒: id=${entry.id}, title=${entry.title}, delivered=$delivered")
        }
        Logger.i(
            TAG,
            "提醒重排完成: 成功=$rescheduled, 补发=$caughtUp, 失败=$failed",
        )
        return RescheduleSummary(
            rescheduled = rescheduled,
            catchUpNotified = caughtUp,
            failed = failed,
            exact = ReminderAlarmScheduler.canScheduleExact(context),
            delivered = deliveredCount,
        )
    }

    /** 投递一条提醒，返回系统是否确认通知已发出。 */
    private fun postReminderNotification(title: String, entry: ReminderEntry): Boolean {
        val target = if (
            entry.targetType == ReminderAlarmReceiver.TARGET_QUICK_NOTE && entry.targetId.isNotBlank()
        ) {
            MuseNotificationTarget.QuickNote(entry.targetId)
        } else {
            MuseNotificationTarget.Home
        }
        return MuseNotificationManager(context).notifyReminder(
            title = title,
            message = entry.message,
            notificationId = entry.id.hashCode(),
            target = target,
        )
    }

    /** 内部读取全部提醒(文件不存在时返回空列表)。 */
    private fun readAll(): List<ReminderEntry> {
        return try {
            if (!file.exists()) return emptyList()
            AppJson.decodeFromString(ListSerializer(ReminderEntry.serializer()), file.readText())
        } catch (e: Exception) {
            backupCorruptFile()
            lastError = "提醒列表文件损坏，已备份原文件并重建"
            Logger.e(TAG, "读取提醒列表失败，已备份坏文件: ${e.message}", e)
            emptyList()
        }
    }

    private fun backupCorruptFile() {
        runCatching {
            if (file.exists()) {
                val backup = java.io.File(file.parentFile, "${file.name}.bak-${System.currentTimeMillis()}")
                file.copyTo(backup, overwrite = true)
                Logger.w(TAG, "损坏文件已备份到 ${backup.absolutePath}")
            }
        }.onFailure { Logger.w(TAG, "备份损坏文件失败: ${it.message}") }
    }

    /** 内部写入全部提醒(先写临时文件再改名，避免写到一半崩溃留下损坏文件)。 */
    private fun writeAll(list: List<ReminderEntry>) {
        try {
            file.parentFile?.mkdirs()
            val payload = AppJson.encodeToString(ListSerializer(ReminderEntry.serializer()), list)
            val tmp = java.io.File(file.parentFile, "${file.name}.tmp")
            tmp.writeText(payload)
            if (!tmp.renameTo(file)) {
                // 部分文件系统 rename 到已存在目标会失败：退回覆盖写。
                file.writeText(payload)
                tmp.delete()
            }
        } catch (e: Exception) {
            Logger.w(TAG, "写入提醒列表失败: ${e.message}")
            throw e
        }
    }

    /** 重排结果统计。 */
    data class RescheduleSummary(
        val rescheduled: Int,
        val catchUpNotified: Int,
        val failed: Int,
        val exact: Boolean,
        val delivered: Int = 0,
    )

    companion object {
        private val sharedIoLock = Any()
        private const val TAG = "ReminderStore"

        /** 跨实例的重排互斥（Receiver 与 MuseApp 各自 new 一个 Store，需共享此标记）。 */
        private val rescheduleGuard = java.util.concurrent.atomic.AtomicBoolean(false)
    }
}

@Serializable
data class ReminderEntry(
    @SerialName("id") val id: String,
    @SerialName("title") val title: String,
    @SerialName("message") val message: String,
    @SerialName("trigger_at") val triggerAtMillis: Long,
    @SerialName("created_at") val createdAtMillis: Long,
    /** 通知点击后要跳转的目标类型（home / quick_note）。 */
    @SerialName("target_type") val targetType: String = ReminderAlarmReceiver.TARGET_HOME,
    /** 目标 id（快速记录时为笔记 id）。 */
    @SerialName("target_id") val targetId: String = "",
    /** 上次成功排期的时间戳；0 表示尚未排上（或排期失败）。 */
    @SerialName("alarm_scheduled_at") val alarmScheduledAt: Long = 0L,
    /** 上次排期用的是否为精确闹钟；false 表示已降级为非精确，可能延迟。 */
    @SerialName("scheduled_exact") val scheduledExact: Boolean = true,
    /** 上次排期失败的原始原因；null 表示没有失败记录。 */
    @SerialName("schedule_error") val scheduleError: String? = null,
    /** 最后一次到点触发的时间；0 表示尚未触发。 */
    @SerialName("last_trigger_at") val lastTriggerAtMillis: Long = 0L,
    /** 最后一次投递是否失败。失败时条目保留在列表中，供用户在应用内处理。 */
    @SerialName("delivery_failed") val deliveryFailed: Boolean = false,
) {
    /** 闹钟是否当前有效：已排期且未记录失败。 */
    val alarmLive: Boolean get() = alarmScheduledAt > 0L && scheduleError == null
}
