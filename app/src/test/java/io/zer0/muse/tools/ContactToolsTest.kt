package io.zer0.muse.tools

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.ContentResolver
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageManager
import android.database.MatrixCursor
import android.provider.ContactsContract.CommonDataKinds.Phone
import android.provider.ContactsContract.Contacts
import android.provider.ContactsContract.Intents
import androidx.test.core.app.ApplicationProvider
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class ContactToolsTest {
    private val resolver = mockk<ContentResolver>()
    private var canRead = true
    private var canOpenForm = true
    private var openedForm: Intent? = null
    private lateinit var registry: ToolRegistry

    @Before
    fun setUp() {
        val context = object : ContextWrapper(ApplicationProvider.getApplicationContext<Context>()) {
            override fun getContentResolver(): ContentResolver = resolver

            override fun checkSelfPermission(permission: String): Int =
                if (canRead && permission == Manifest.permission.READ_CONTACTS) {
                    PackageManager.PERMISSION_GRANTED
                } else {
                    PackageManager.PERMISSION_DENIED
                }

            override fun startActivity(intent: Intent) {
                if (!canOpenForm) throw ActivityNotFoundException()
                openedForm = intent
            }
        }
        registry = ToolRegistry(context)
        PhoneToolsRegistrar(context, registry)
    }

    @Test
    fun `an empty address book differs from provider failure and revoked access`() = runBlocking {
        every { resolver.query(Contacts.CONTENT_URI, any(), any(), any(), any()) } returns null
        val unavailable = registry.execute("get_contacts_count", emptyMap())
        assertTrue(unavailable.isError)
        assertEquals("contacts_read_failed", unavailable.details["errorType"])
        val unavailableList = registry.execute("get_contacts_list", emptyMap())
        assertTrue(unavailableList.isError)
        assertEquals("contacts_read_failed", unavailableList.details["errorType"])

        every { resolver.query(Contacts.CONTENT_URI, any(), any(), any(), any()) } answers {
            MatrixCursor(secondArg<Array<String>>())
        }
        val empty = registry.execute("get_contacts_count", emptyMap())
        assertFalse(empty.isError)
        assertEquals(0, empty.details["count"])

        every { resolver.query(Contacts.CONTENT_URI, any(), any(), any(), any()) } answers {
            canRead = false
            MatrixCursor(secondArg<Array<String>>()).apply { addRow(arrayOf(1L)) }
        }
        val revoked = registry.execute("get_contacts_count", emptyMap())
        assertTrue(revoked.isError)
        assertEquals("contacts_read_permission", revoked.details["errorType"])
    }

    @Test
    fun `name only skips number access and filters wildcard characters literally`() = runBlocking {
        every { resolver.query(Contacts.CONTENT_URI, any(), any(), any(), any()) } answers {
            assertEquals("""%A\%\_\\%""", arg<Array<String>>(3).single())
            MatrixCursor(secondArg<Array<String>>()).apply {
                addRow(arrayOf<Any?>(10L, "A%_ contact", 1))
                addRow(arrayOf<Any?>(11L, "A%_ secondary", 1))
            }
        }
        val args = mapOf("filter" to "A%_\\", "include_phone" to "false", "limit" to "1")
        val result = registry.execute("get_contacts_list", args)
        assertFalse(result.isError)
        assertEquals("A%_ contact", result.content)
        assertEquals(true, result.details["truncated"])
        verify(exactly = 0) { resolver.query(Phone.CONTENT_URI, any(), any(), any(), any()) }
    }

    @Test
    fun `numbers are batched only for returned contacts and require a readable provider`() = runBlocking {
        every { resolver.query(Contacts.CONTENT_URI, any(), any(), any(), any()) } answers {
            MatrixCursor(secondArg<Array<String>>()).apply {
                addRow(arrayOf<Any?>(10L, "A", 1))
                addRow(arrayOf<Any?>(11L, "B", 1))
                addRow(arrayOf<Any?>(12L, "C", 1))
            }
        }
        every { resolver.query(Phone.CONTENT_URI, any(), any(), any(), any()) } answers {
            assertEquals(listOf("10", "11"), arg<Array<String>>(3).toList())
            assertTrue(arg<String>(4).startsWith("${Phone.IS_SUPER_PRIMARY} DESC, ${Phone.IS_PRIMARY} DESC"))
            MatrixCursor(secondArg<Array<String>>()).apply {
                addRow(arrayOf<Any?>(10L, "5550100"))
                addRow(arrayOf<Any?>(10L, "5550101"))
                addRow(arrayOf<Any?>(11L, "5550102"))
            }
        }
        val args = mapOf("limit" to "2")
        val result = registry.execute("get_contacts_list", args)
        assertEquals("A | 5550100\nB | 5550102", result.content)
        verify(exactly = 1) { resolver.query(Phone.CONTENT_URI, any(), any(), any(), any()) }

        every { resolver.query(Phone.CONTENT_URI, any(), any(), any(), any()) } returns null
        assertTrue(registry.execute("get_contacts_list", args).isError)
        assertTrue(registry.execute("get_contacts_list", mapOf("limit" to "101")).isError)
    }

    @Test
    fun `adding contacts opens the system form without claiming a saved contact`() = runBlocking {
        canRead = false
        val args = mapOf("name" to "Sample", "phone" to "5550100")
        val result = registry.execute("add_contact", args)
        assertFalse(result.isError)
        assertEquals("form_opened", result.details["state"])
        val intent = checkNotNull(openedForm)
        assertEquals(Intent.ACTION_INSERT, intent.action)
        assertEquals("Sample", intent.getStringExtra(Intents.Insert.NAME))
        assertEquals("5550100", intent.getStringExtra(Intents.Insert.PHONE))

        canOpenForm = false
        val failed = registry.execute("add_contact", args)
        assertTrue(failed.isError)
        assertEquals("contact_form_failed", failed.details["errorType"])
    }
}
