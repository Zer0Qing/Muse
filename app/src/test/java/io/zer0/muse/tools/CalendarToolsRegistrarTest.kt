package io.zer0.muse.tools

import android.Manifest
import android.content.ContentResolver
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.PackageManager
import android.database.MatrixCursor
import android.net.Uri
import android.provider.CalendarContract.Calendars
import android.provider.CalendarContract.Events
import android.provider.CalendarContract.Instances
import androidx.test.core.app.ApplicationProvider
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.Instant
import java.util.concurrent.atomic.AtomicBoolean

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class CalendarToolsRegistrarTest {
    private val resolver = mockk<ContentResolver>()
    private val permissions = mutableSetOf(Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR)
    private lateinit var registry: ToolRegistry

    @Before
    fun setUp() {
        val context = object : ContextWrapper(ApplicationProvider.getApplicationContext<Context>()) {
            override fun getContentResolver(): ContentResolver = resolver

            override fun checkSelfPermission(permission: String): Int = if (permission in permissions) {
                PackageManager.PERMISSION_GRANTED
            } else {
                PackageManager.PERMISSION_DENIED
            }
        }
        registry = ToolRegistry(context)
        CalendarToolsRegistrar(context, registry)
    }

    @Test
    fun `revoked permission and unavailable provider return errors instead of empty results or writes`() = runBlocking {
        permissions.remove(Manifest.permission.WRITE_CALENDAR)
        val deniedWrite = registry.execute("delete_calendar_event", mapOf("event_id" to "9"))
        assertTrue(deniedWrite.isError)
        assertEquals("calendar_write_permission", deniedWrite.details["errorType"])
        permissions.remove(Manifest.permission.READ_CALENDAR)
        val deniedRead = registry.execute("calendar_today", emptyMap())
        assertEquals("calendar_read_permission", deniedRead.details["errorType"])
        verify(exactly = 0) { resolver.query(any<Uri>(), any(), any(), any(), any()) }

        permissions.add(Manifest.permission.READ_CALENDAR)
        every { resolver.query(any<Uri>(), any(), any(), any(), any()) } returns null
        val unavailable = registry.execute("calendar_today", emptyMap())
        assertTrue(unavailable.isError)
        assertEquals("calendar_read_failed", unavailable.details["errorType"])
    }

    @Test
    fun `creating all day events uses an available calendar and the provider UTC contract`() = runBlocking {
        every {
            resolver.query(Calendars.CONTENT_URI, any(), any(), any(), any())
        } answers {
            MatrixCursor(secondArg<Array<String>>()).apply { addRow(arrayOf<Any?>(5L, "Personal")) }
        }
        val inserted = slot<ContentValues>()
        every { resolver.insert(Events.CONTENT_URI, capture(inserted)) } returns
            ContentUris.withAppendedId(Events.CONTENT_URI, 11L)
        val arguments = mapOf(
            "title" to "Holiday",
            "all_day" to "true",
            "start_time" to "2026-03-08",
        )
        val added = registry.execute("add_calendar_event", arguments)
        assertFalse(added.isError)
        assertEquals("UTC", inserted.captured.getAsString(Events.EVENT_TIMEZONE))
        assertEquals(Instant.parse("2026-03-08T00:00:00Z").toEpochMilli(), checkNotNull(inserted.captured.getAsLong(Events.DTSTART)))
        assertEquals(Instant.parse("2026-03-09T00:00:00Z").toEpochMilli(), checkNotNull(inserted.captured.getAsLong(Events.DTEND)))
        assertEquals(5L, checkNotNull(inserted.captured.getAsLong(Events.CALENDAR_ID)))
        assertTrue(registry.execute("add_calendar_event", arguments + ("end_time" to "2026-02-30")).isError)
        assertTrue(registry.execute("add_calendar_event", arguments + ("calendar_id" to "unknown")).isError)
        verify(exactly = 1) { resolver.insert(Events.CONTENT_URI, any()) }
    }

    @Test
    fun `a recurring occurrence is verified and concurrent retries create one exception`() = runBlocking {
        val occurrence = "2026-11-02T09:15:00Z"
        val start = Instant.parse(occurrence).toEpochMilli()
        val canceled = AtomicBoolean(false)
        every { resolver.query(Events.CONTENT_URI, any(), any(), any(), any()) } answers {
            MatrixCursor(secondArg<Array<String>>()).apply {
                if (columnCount > 1) {
                    addRow(
                        arrayOf<Any?>(start, null, "PT1H", 0, "UTC", "FREQ=WEEKLY", null, null, null, 1, 700),
                    )
                } else if (canceled.get()) {
                    addRow(arrayOf(44L))
                }
            }
        }
        every { resolver.query(CalendarSemantics.instancesUri(start, start + 1), any(), any(), any(), any()) } answers {
            MatrixCursor(secondArg<Array<String>>()).apply { addRow(arrayOf(42L)) }
        }
        val exceptionUri = ContentUris.withAppendedId(Events.CONTENT_EXCEPTION_URI, 42)
        val cancellation = slot<ContentValues>()
        every { resolver.insert(exceptionUri, capture(cancellation)) } answers {
            canceled.set(true)
            ContentUris.withAppendedId(Events.CONTENT_URI, 44)
        }
        val unscoped = registry.execute("delete_calendar_event", mapOf("event_id" to "42"))
        assertEquals("scope_required", unscoped.details["errorType"])
        val args = mapOf("event_id" to "42", "scope" to "this", "occurrence_time" to occurrence)
        val results = List(2) { async { registry.execute("delete_calendar_event", args) } }.awaitAll()
        assertTrue(results.all { !it.isError })
        assertEquals(Events.STATUS_CANCELED, checkNotNull(cancellation.captured.getAsInteger(Events.STATUS)))
        assertEquals(start, checkNotNull(cancellation.captured.getAsLong(Events.ORIGINAL_INSTANCE_TIME)))
        assertFalse(cancellation.captured.containsKey(Events.DTEND))
        verify(exactly = 1) { resolver.insert(exceptionUri, any()) }
        verify(exactly = 0) { resolver.delete(any<Uri>(), any(), any()) }
    }
}
