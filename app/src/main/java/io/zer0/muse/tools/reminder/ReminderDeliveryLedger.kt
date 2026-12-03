package io.zer0.muse.tools.reminder

/**
 * 同一提醒 ID 的投递前后对账。
 *
 * 通知发出前先记 PENDING；收到系统确认才转 DELIVERED。
 * 失败或结果未知保持 UNCONFIRMED，条目不删，重启后仍能处理。
 */
internal object ReminderDeliveryLedger {

    enum class Phase { PENDING_DELIVERY, DELIVERED, UNCONFIRMED }

    data class Record(
        val id: String,
        val notificationId: Int,
        val plannedAtMs: Long,
        val triggeredAtMs: Long,
        val phase: Phase,
        val attempts: Int,
        val lastEventAtMs: Long,
    )

    fun beginDelivery(record: Record?, nowMs: Long): Record = Record(
        id = record?.id ?: "",
        notificationId = record?.notificationId ?: 0,
        plannedAtMs = record?.plannedAtMs ?: 0L,
        triggeredAtMs = nowMs,
        phase = Phase.PENDING_DELIVERY,
        attempts = (record?.attempts ?: 0) + 1,
        lastEventAtMs = nowMs,
    )

    fun confirm(record: Record, delivered: Boolean, nowMs: Long): Record = record.copy(
        phase = if (delivered) Phase.DELIVERED else Phase.UNCONFIRMED,
        lastEventAtMs = nowMs,
    )

    fun isRemovable(record: Record): Boolean = record.phase == Phase.DELIVERED
}
