package io.zer0.muse.tools.reminder

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** M03 行为验证：同一 ID 的投递前后状态、未确认保留与成功计数。 */
class ReminderDeliveryLedgerTest {

    private fun entry(id: String = "r1") = ReminderDeliveryLedger.Record(
        id = id,
        notificationId = id.hashCode(),
        plannedAtMs = 1_000L,
        triggeredAtMs = 0L,
        phase = ReminderDeliveryLedger.Phase.UNCONFIRMED,
        attempts = 0,
        lastEventAtMs = 0L,
    )

    @Test
    fun `pending delivery is not removable before system confirmation`() {
        val pending = ReminderDeliveryLedger.beginDelivery(entry(), nowMs = 2_000L)

        assertEquals(ReminderDeliveryLedger.Phase.PENDING_DELIVERY, pending.phase)
        assertEquals(1, pending.attempts)
        assertFalse(ReminderDeliveryLedger.isRemovable(pending))
    }

    @Test
    fun `unconfirmed delivery stays recorded and retry advances attempts`() {
        val pending = ReminderDeliveryLedger.beginDelivery(entry(), nowMs = 2_000L)
        val failed = ReminderDeliveryLedger.confirm(pending, delivered = false, nowMs = 3_000L)
        val retry = ReminderDeliveryLedger.beginDelivery(failed, nowMs = 4_000L)

        assertEquals(ReminderDeliveryLedger.Phase.UNCONFIRMED, failed.phase)
        assertEquals(2, retry.attempts)
        assertFalse(ReminderDeliveryLedger.isRemovable(failed))
    }

    @Test
    fun `delivered is the only removable state`() {
        val delivered = ReminderDeliveryLedger.confirm(
            ReminderDeliveryLedger.beginDelivery(entry(), nowMs = 2_000L),
            delivered = true,
            nowMs = 3_000L,
        )

        assertTrue(ReminderDeliveryLedger.isRemovable(delivered))
    }
}
