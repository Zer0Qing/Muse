package io.zer0.muse.notification

import android.app.Notification
import android.content.Context
import android.os.Process
import android.service.notification.StatusBarNotification
import androidx.test.core.app.ApplicationProvider
import io.zer0.muse.data.notification.NotificationHistoryStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class NotificationHistoryPrivacyTest {
    @Test
    fun revokingPackageAccessHidesPreviouslyCapturedRecord() {
        val packageName = "com.eg.android.AlipayGphone"
        val record = NotificationRecord(packageName, "private title", "private content", 1L)
        MuseNotificationListenerService.setPackageUnlocked(packageName, true)
        assertEquals(record, MuseNotificationListenerService.visibleRecord(record))

        MuseNotificationListenerService.setPackageUnlocked(packageName, false)

        val visible = MuseNotificationListenerService.visibleRecord(record)
        assertFalse(visible.title.contains("private title"))
        assertFalse(visible.text.contains("private content"))
        assertEquals("private content", record.text)
    }

    @Test
    fun sensitiveNotificationIsRecordedOnceWithoutItsBody() {
        val context: Context = ApplicationProvider.getApplicationContext()
        val file = File(context.filesDir, NotificationHistoryStore.FILE_NAME)
        val controller = Robolectric.buildService(MuseNotificationListenerService::class.java).create()
        val service = controller.get()
        val notification = Notification.Builder(context, "test")
            .setContentTitle("private title")
            .setContentText("private content")
            .build()
        val item = StatusBarNotification(
            "com.eg.android.AlipayGphone", "com.eg.android.AlipayGphone", 1, null, 1000, 0, 0,
            notification, Process.myUserHandle(), System.currentTimeMillis(),
        )
        MuseNotificationListenerService.setPackageUnlocked(item.packageName, false)
        service.onNotificationPosted(item)
        val ignored = StatusBarNotification(
            "com.android.systemui", "com.android.systemui", 2, null, 1000, 0, 0,
            notification, Process.myUserHandle(), System.currentTimeMillis(),
        )
        service.onNotificationPosted(ignored)
        val store = NotificationHistoryStore(file)
        repeat(100) {
            if (store.recent().isEmpty()) Thread.sleep(10)
        }
        val entries = store.recent()
        assertEquals(1, entries.size)
        assertFalse(entries.single().title.contains("private title"))
        assertFalse(entries.single().text.contains("private content"))
        controller.destroy()
    }
}
