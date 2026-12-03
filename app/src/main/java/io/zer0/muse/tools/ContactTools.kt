package io.zer0.muse.tools

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.provider.ContactsContract.CommonDataKinds.Phone
import android.provider.ContactsContract.Contacts
import androidx.annotation.StringRes
import io.zer0.common.Logger
import io.zer0.common.resultOf
import io.zer0.muse.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal class ContactTools(private val context: Context) {
    suspend fun count(args: Map<String, String>): ToolOutcome = read(R.string.tool_contacts_read_failed) {
        val filter = args["filter"]?.takeIf(String::isNotBlank)
        val count = context.contentResolver.query(
            Contacts.CONTENT_URI,
            arrayOf(Contacts._ID),
            filter?.let { nameSelection },
            filter?.let(::nameArgs),
            null,
        )?.use { it.count } ?: return@read failure(R.string.tool_contacts_read_failed)
        val summary = if (filter == null) {
            context.getString(R.string.tool_contacts_count, count)
        } else {
            context.getString(R.string.tool_contacts_count_filtered, filter, count)
        }
        ToolOutcome.ok(summary, mapOf("count" to count))
    }

    suspend fun list(args: Map<String, String>): ToolOutcome = read(R.string.tool_contacts_list_read_failed) {
        val limit = args["limit"]?.let {
            it.trim().toIntOrNull()?.takeIf { value -> value in 1..100 } ?: return@read invalid("limit")
        } ?: 20
        val includePhone = args["include_phone"]?.let {
            it.trim().lowercase().toBooleanStrictOrNull() ?: return@read invalid("include_phone")
        } ?: true
        val filter = args["filter"]?.takeIf(String::isNotBlank)
        val defaultName = context.getString(R.string.tool_no_name)
        val contacts = context.contentResolver.query(
            Contacts.CONTENT_URI,
            arrayOf(Contacts._ID, Contacts.DISPLAY_NAME, Contacts.HAS_PHONE_NUMBER),
            filter?.let { nameSelection },
            filter?.let(::nameArgs),
            "${Contacts.DISPLAY_NAME} ASC, ${Contacts._ID} ASC",
        )?.use { cursor ->
            // 多取一条用于判断是否被截断，所以上界是 limit + 1。
            val rows = mutableListOf<Contact>()
            while (rows.size <= limit && cursor.moveToNext()) {
                rows += Contact(cursor.getLong(0), cursor.getString(1) ?: defaultName, cursor.getInt(2) > 0)
            }
            rows
        } ?: return@read failure(R.string.tool_contacts_list_read_failed)
        val visible = contacts.take(limit)
        val phoneIds = if (includePhone) visible.filter { it.hasPhone }.map { it.id } else emptyList()
        val numbers = if (phoneIds.isEmpty()) {
            emptyMap()
        } else {
            readPhoneNumbers(phoneIds) ?: return@read failure(R.string.tool_contacts_list_read_failed)
        }
        val summary = when {
            visible.isNotEmpty() -> visible.joinToString("\n") {
                if (includePhone) "${it.name} | ${numbers[it.id].orEmpty()}" else it.name
            }
            filter != null -> context.getString(R.string.tool_contacts_not_found_filtered, filter)
            else -> context.getString(R.string.tool_contacts_empty)
        }
        ToolOutcome.ok(summary, mapOf("count" to visible.size, "truncated" to (contacts.size > limit)))
    }

    private fun readPhoneNumbers(ids: List<Long>): Map<Long, String>? = context.contentResolver.query(
        Phone.CONTENT_URI,
        arrayOf(Phone.CONTACT_ID, Phone.NUMBER),
        "${Phone.CONTACT_ID} IN (${ids.joinToString(",") { "?" }})",
        ids.map(Long::toString).toTypedArray(),
        "${Phone.IS_SUPER_PRIMARY} DESC, ${Phone.IS_PRIMARY} DESC, ${Phone._ID} ASC",
    )?.use { cursor ->
        buildMap {
            while (size < ids.size && cursor.moveToNext()) {
                val number = cursor.getString(1)?.takeIf(String::isNotBlank) ?: continue
                val id = cursor.getLong(0)
                if (id !in this) put(id, number)
            }
        }
    }

    private suspend fun read(@StringRes failedMessage: Int, action: () -> ToolOutcome): ToolOutcome =
        withContext(Dispatchers.IO) {
            if (!canRead()) return@withContext missingPermission()
            val result = resultOf(action).onError { _, cause ->
                Logger.w("ContactTools", "Contacts provider query failed: ${cause?.javaClass?.simpleName}")
            }.getOrNull()
            if (!canRead()) return@withContext missingPermission()
            result ?: failure(failedMessage)
        }

    private fun canRead() = context.checkSelfPermission(Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED

    private fun missingPermission() = ToolOutcome.error(
        context.getString(R.string.tool_contacts_no_permission),
        mapOf("errorType" to "contacts_read_permission"),
    )

    private fun failure(@StringRes message: Int) =
        ToolOutcome.error(context.getString(message), mapOf("errorType" to "contacts_read_failed"))

    private fun invalid(parameter: String) = ToolOutcome.error(
        context.getString(R.string.err_invalid_argument),
        mapOf("errorType" to "invalid_arguments", "parameter" to parameter),
    )

    private data class Contact(val id: Long, val name: String, val hasPhone: Boolean)

    private companion object {
        val nameSelection = "${Contacts.DISPLAY_NAME} LIKE ? ESCAPE '\\'"

        fun nameArgs(name: String): Array<String> {
            val escaped = name.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")
            return arrayOf("%$escaped%")
        }
    }
}
