package io.zer0.muse.tools

import android.Manifest
import android.content.ContentResolver
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.provider.CalendarContract.Calendars
import android.provider.CalendarContract.Events
import android.provider.CalendarContract.Instances
import androidx.annotation.StringRes
import io.zer0.common.Logger
import io.zer0.common.Result
import io.zer0.common.resultOf
import io.zer0.muse.R
import io.zer0.muse.tools.CalendarSemantics.EventTime
import io.zer0.muse.tools.CalendarSemantics.EventWindow
import io.zer0.muse.tools.CalendarSemantics.MutationRejection
import io.zer0.muse.tools.CalendarSemantics.RecurrenceScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale

class CalendarToolsRegistrar(
    private val context: Context,
    private val toolRegistry: ToolRegistry,
) {
    private val calendarWrites = Mutex()

    init {
        registerAll()
    }

    fun registerAll() {
        toolRegistry.registerOutcome(
            ToolRegistry.ToolDef(
                name = "calendar_today",
                description = "读取可见日历中的事件及重复实例。后续按 occurrence_time 指定单次实例时使用回传的精确时间。",
                parameters = mapOf(
                    "date" to "起始日期 YYYY-MM-DD，默认今天",
                    "days" to "从起始日再查几天（0–365），默认 0",
                ),
                parameterTypes = mapOf("days" to "integer"),
                riskLevel = ToolRiskLevel.NORMAL,
            ),
            ::readEvents,
        )
        toolRegistry.registerOutcome(
            ToolRegistry.ToolDef(
                name = "add_calendar_event",
                description = "向可写的系统日历添加单条日程。",
                parameters = eventFields + ("calendar_id" to "目标日历 ID，有多个可写日历时需要指定"),
                required = setOf("title", "start_time"),
                riskLevel = ToolRiskLevel.HIGH,
            ),
            ::addEvent,
        )
        toolRegistry.registerOutcome(
            ToolRegistry.ToolDef(
                name = "update_calendar_event",
                description = "修改指定日程。重复系列需要明确 scope=all。只改开始时保留现有时长。",
                parameters = eventFields + mutationFields,
                required = setOf("event_id"),
                riskLevel = ToolRiskLevel.HIGH,
            ),
            ::updateEvent,
        )
        toolRegistry.registerOutcome(
            ToolRegistry.ToolDef(
                name = "delete_calendar_event",
                description = "删除日程。重复系列需要明确 scope=all 或 scope=this。scope=this 只取消指定实例。",
                parameters = mutationFields,
                required = setOf("event_id"),
                riskLevel = ToolRiskLevel.HIGH,
            ),
            ::deleteEvent,
        )
    }

    private suspend fun readEvents(args: Map<String, String>): ToolOutcome = withCalendar(write = false) { cr ->
        val zone = ZoneId.systemDefault()
        val day = args["date"]?.let { CalendarSemantics.date(it) ?: return@withCalendar invalid("date") }
            ?: LocalDate.now(zone)
        val days = args["days"]?.let { value ->
            value.trim().toIntOrNull()?.takeIf { it in 0..CalendarSemantics.MAX_DAYS_AHEAD }
                ?: return@withCalendar invalid("days")
        } ?: 0
        val window = CalendarSemantics.ReadWindow(day, days, zone)
        val formatter = DateTimeFormatter.ofLocalizedDateTime(FormatStyle.SHORT).withLocale(Locale.getDefault()).withZone(zone)
        val output = StringBuilder(
            context.getString(
                R.string.tool_calendar_header,
                day.toString(),
                if (days == 0) "" else context.getString(R.string.tool_calendar_days_suffix, days + 1),
            ),
        )
        var count = 0
        val cursor = cr.query(
            CalendarSemantics.instancesUri(window.queryStart, window.queryEnd),
            CalendarSemantics.INSTANCE_PROJECTION,
            "${Calendars.VISIBLE} = 1 AND (${Events.STATUS} IS NULL OR ${Events.STATUS} <> ?)",
            arrayOf(Events.STATUS_CANCELED.toString()),
            "${Instances.BEGIN} ASC",
        ) ?: return@withCalendar failedRead()
        cursor.use {
            val title = it.getColumnIndexOrThrow(Instances.TITLE)
            val start = it.getColumnIndexOrThrow(Instances.BEGIN)
            val end = it.getColumnIndexOrThrow(Instances.END)
            val location = it.getColumnIndexOrThrow(Instances.EVENT_LOCATION)
            val id = it.getColumnIndexOrThrow(Instances.EVENT_ID)
            val allDay = it.getColumnIndexOrThrow(Instances.ALL_DAY)
            while (it.moveToNext()) {
                val startMs = it.getLong(start)
                val endMs = if (it.isNull(end)) startMs else it.getLong(end)
                val allDayEvent = it.getInt(allDay) == 1
                if (!window.includes(startMs, endMs, allDayEvent)) continue
                if (count == CalendarSemantics.MAX_INSTANCES) {
                    output.appendLine(context.getString(R.string.tool_calendar_result_limit, count))
                    break
                }
                val name = it.getString(title) ?: context.getString(R.string.tool_no_title)
                val place = it.getString(location)?.takeIf(String::isNotBlank)?.let { value -> " @$value" }.orEmpty()
                val range = instanceLabel(startMs, endMs, allDayEvent, formatter)
                output.appendLine("  - $range $name$place (id=${it.getLong(id)}, occurrence_time=${Instant.ofEpochMilli(startMs)})")
                count++
            }
        }
        ToolOutcome.ok(if (count == 0) context.getString(R.string.tool_no_calendar_events) else output.toString().trimEnd())
    }

    private fun instanceLabel(start: Long, end: Long, allDay: Boolean, clock: DateTimeFormatter): String {
        if (allDay) {
            val first = Instant.ofEpochMilli(start).atOffset(ZoneOffset.UTC).toLocalDate()
            val last = Instant.ofEpochMilli(if (end > start) end - 1 else start).atOffset(ZoneOffset.UTC).toLocalDate()
            val days = if (first == last) first.toString() else "$first ~ $last"
            return context.getString(R.string.tool_calendar_all_day, days)
        }
        val begin = clock.format(Instant.ofEpochMilli(start))
        return if (end > start) "$begin ~ ${clock.format(Instant.ofEpochMilli(end))}" else begin
    }

    private suspend fun addEvent(args: Map<String, String>): ToolOutcome = withCalendar(write = true) { cr ->
        val title = args["title"]?.trim()?.takeIf(String::isNotEmpty) ?: return@withCalendar invalid("title")
        val zone = ZoneId.systemDefault()
        val allDay = args["all_day"]?.let { parseBoolean(it) ?: return@withCalendar invalid("all_day") } ?: false
        val start = args["start_time"]?.let { CalendarSemantics.parseTime(it, zone, allDay) }
            ?: return@withCalendar invalid("start_time")
        val end = args["end_time"]?.let {
            CalendarSemantics.parseTime(it, zone, allDay) ?: return@withCalendar invalid("end_time")
        }
        val window = CalendarSemantics.createWindow(start, end, allDay) ?: return@withCalendar invalidRange()
        val requestedCalendar = args["calendar_id"]?.let { positiveId(it) ?: return@withCalendar invalid("calendar_id") }
        val calendars = listWritableCalendars(cr) ?: return@withCalendar failedRead()
        val calendarId = when (val choice = CalendarSemantics.chooseCalendar(calendars, requestedCalendar)) {
            is CalendarSemantics.CalendarChoice.Chosen -> choice.id
            is CalendarSemantics.CalendarChoice.Ambiguous -> return@withCalendar failure(
                R.string.tool_calendar_choose_required,
                "calendar_selection_required",
                choice.candidates.joinToString(", ") { "${it.second} (id=${it.first})" },
            )
            is CalendarSemantics.CalendarChoice.UnknownId -> return@withCalendar failure(
                R.string.tool_calendar_unknown_id, "calendar_unavailable", choice.id.toString(),
            )
            CalendarSemantics.CalendarChoice.None -> return@withCalendar failure(R.string.tool_no_calendar_account, "calendar_unavailable")
        }
        val values = ContentValues().apply {
            put(Events.CALENDAR_ID, calendarId)
            put(Events.TITLE, title)
            args["description"]?.let { put(Events.DESCRIPTION, it) }
            args["location"]?.let { put(Events.EVENT_LOCATION, it) }
            putTime(window, zone.id, recurringDuration = null)
        }
        val uri = cr.insert(Events.CONTENT_URI, values) ?: return@withCalendar failedWrite()
        val eventId = positiveId(uri.lastPathSegment)
            ?: return@withCalendar failure(R.string.tool_calendar_write_unconfirmed, "write_unconfirmed")
        ToolOutcome.ok(context.getString(R.string.tool_calendar_added_with_id, title, eventId.toString()))
    }

    private suspend fun updateEvent(args: Map<String, String>): ToolOutcome = withCalendar(write = true) { cr ->
        val id = positiveId(args["event_id"]) ?: return@withCalendar invalid("event_id")
        val scope = RecurrenceScope.parse(args["scope"]) ?: return@withCalendar invalid("scope")
        val deviceZone = ZoneId.systemDefault()
        val occurrence = args["occurrence_time"]?.let { CalendarSemantics.parseTime(it, deviceZone, allowDateOnly = true) }
        val rejected = CalendarSemantics.checkUpdate(id, scope, args.keys.any(eventFields::containsKey), occurrence?.epochMillis)
        if (rejected != null) {
            return@withCalendar when (rejected) {
                MutationRejection.INVALID_ID -> invalid("event_id")
                MutationRejection.NOTHING_TO_UPDATE -> failure(R.string.tool_calendar_nothing_to_update, "missing_changes")
                MutationRejection.THIS_SCOPE_NEEDS_OCCURRENCE_TIME ->
                    failure(R.string.tool_calendar_this_needs_occurrence, "invalid_arguments")
                MutationRejection.THIS_SCOPE_UPDATE_UNSUPPORTED ->
                    failure(R.string.tool_calendar_this_update_unsupported, "unsupported_scope")
            }
        }
        val event = readEvent(cr, id) ?: return@withCalendar eventNotFound(id)
        validateWriteTarget(event, args["scope"])?.let { return@withCalendar it }

        val values = ContentValues()
        args["title"]?.let {
            val title = it.trim().takeIf(String::isNotEmpty) ?: return@withCalendar invalid("title")
            values.put(Events.TITLE, title)
        }
        args["description"]?.let { values.put(Events.DESCRIPTION, it) }
        args["location"]?.let { values.put(Events.EVENT_LOCATION, it) }
        if (args.keys.any { it in timeFields }) {
            val original = event.window ?: return@withCalendar invalidRange()
            val allDay = args["all_day"]?.let { parseBoolean(it) ?: return@withCalendar invalid("all_day") } ?: event.allDay
            val start = args["start_time"]?.let {
                CalendarSemantics.parseTime(it, deviceZone, allDay) ?: return@withCalendar invalid("start_time")
            }
            val end = args["end_time"]?.let {
                CalendarSemantics.parseTime(it, deviceZone, allDay) ?: return@withCalendar invalid("end_time")
            }
            val window = CalendarSemantics.changeWindow(original, start, end, allDay, deviceZone)
                ?: return@withCalendar invalidRange()
            val duration = if (event.recurring) window.recurringDuration() ?: return@withCalendar invalidRange() else null
            val timeZone = event.timeZone?.takeUnless { event.allDay != allDay } ?: deviceZone.id
            values.putTime(window, timeZone, duration)
        }
        if (cr.update(eventUri(id), values, null, null) != 1) return@withCalendar failedWrite()
        ToolOutcome.ok(context.getString(R.string.tool_calendar_updated, id.toString()))
    }

    private suspend fun deleteEvent(args: Map<String, String>): ToolOutcome = withCalendar(write = true) { cr ->
        val id = positiveId(args["event_id"]) ?: return@withCalendar invalid("event_id")
        val scope = RecurrenceScope.parse(args["scope"]) ?: return@withCalendar invalid("scope")
        val rawTime = args["occurrence_time"]
        if (scope == RecurrenceScope.THIS && rawTime.isNullOrBlank()) {
            return@withCalendar failure(R.string.tool_calendar_this_needs_occurrence, "invalid_arguments")
        }
        val event = readEvent(cr, id) ?: return@withCalendar eventNotFound(id)
        validateWriteTarget(event, args["scope"])?.let { return@withCalendar it }
        if (scope == RecurrenceScope.THIS) {
            val time = rawTime?.let { CalendarSemantics.parseTime(it, ZoneId.systemDefault(), event.allDay) }
                ?: return@withCalendar invalid("occurrence_time")
            if (event.recurring) return@withCalendar cancelSeriesInstance(cr, id, time)
            if (time.epochMillis != event.start) return@withCalendar invalidOccurrence()
        }
        if (event.isException) {
            if (!event.canceled) {
                val values = ContentValues().apply { put(Events.STATUS, Events.STATUS_CANCELED) }
                if (cr.update(eventUri(id), values, null, null) != 1) return@withCalendar failedWrite()
            }
            return@withCalendar ToolOutcome.ok(context.getString(R.string.tool_calendar_canceled_this, id.toString()))
        }
        if (cr.delete(eventUri(id), null, null) != 1) return@withCalendar failedWrite()
        ToolOutcome.ok(context.getString(R.string.tool_calendar_deleted, id.toString()))
    }

    private fun cancelSeriesInstance(cr: ContentResolver, id: Long, time: EventTime): ToolOutcome {
        val start = time.epochMillis
        val args = arrayOf(id.toString(), start.toString(), Events.STATUS_CANCELED.toString())
        val existing = cr.query(
            Events.CONTENT_URI,
            arrayOf(Events._ID),
            "${Events.ORIGINAL_ID} = ? AND ${Events.ORIGINAL_INSTANCE_TIME} = ? AND ${Events.STATUS} = ? AND ${Events.DELETED} = 0",
            args,
            null,
        ) ?: return failedRead()
        if (existing.use { it.moveToFirst() }) {
            return ToolOutcome.ok(context.getString(R.string.tool_calendar_canceled_this, id.toString()))
        }
        val instances = cr.query(
            CalendarSemantics.instancesUri(start, start + 1),
            arrayOf(Instances.EVENT_ID),
            "${Instances.EVENT_ID} = ? AND ${Instances.BEGIN} = ?",
            args.copyOfRange(0, 2),
            null,
        ) ?: return failedRead()
        if (!instances.use { it.moveToFirst() }) return invalidOccurrence()
        val values = ContentValues().apply {
            put(Events.ORIGINAL_INSTANCE_TIME, start)
            put(Events.STATUS, Events.STATUS_CANCELED)
        }
        val uri = cr.insert(ContentUris.withAppendedId(Events.CONTENT_EXCEPTION_URI, id), values)
            ?: return failedWrite()
        if (positiveId(uri.lastPathSegment) == null) {
            return failure(R.string.tool_calendar_write_unconfirmed, "write_unconfirmed")
        }
        return ToolOutcome.ok(context.getString(R.string.tool_calendar_canceled_this, id.toString()))
    }

    private fun validateWriteTarget(event: StoredCalendarEvent, rawScope: String?): ToolOutcome? = when {
        event.access < Calendars.CAL_ACCESS_CONTRIBUTOR -> failure(R.string.tool_calendar_read_only, "calendar_read_only")
        event.recurring && rawScope.isNullOrBlank() -> failure(R.string.tool_calendar_scope_required, "scope_required")
        else -> null
    }

    private data class StoredCalendarEvent(
        val start: Long,
        val end: Long?,
        val allDay: Boolean,
        val timeZone: String?,
        val recurring: Boolean,
        val isException: Boolean,
        val canceled: Boolean,
        val access: Int,
    ) {
        val window: EventWindow? get() = end?.let { CalendarSemantics.eventWindow(start, it, allDay) }
    }

    private fun readEvent(cr: ContentResolver, id: Long): StoredCalendarEvent? {
        val cursor = cr.query(
            Events.CONTENT_URI,
            eventProjection,
            "${Events._ID} = ? AND ${Events.DELETED} = 0",
            arrayOf(id.toString()),
            null,
        ) ?: throw CalendarProviderUnavailable()
        return cursor.use {
            if (!it.moveToFirst()) return@use null
            val start = it.getLong(0)
            val duration = CalendarSemantics.durationMillis(it.getString(2))
            val originalId = if (it.isNull(7)) null else it.getLong(7)
            StoredCalendarEvent(
                start = start,
                end = if (!it.isNull(1)) it.getLong(1) else duration?.let { millis -> Math.addExact(start, millis) },
                allDay = it.getInt(3) == 1,
                timeZone = it.getString(4),
                recurring = !it.getString(5).isNullOrBlank() || !it.getString(6).isNullOrBlank(),
                isException = originalId != null && originalId > 0 || !it.getString(8).isNullOrBlank(),
                canceled = it.getInt(9) == Events.STATUS_CANCELED,
                access = it.getInt(10),
            )
        }
    }

    private fun listWritableCalendars(cr: ContentResolver): List<Pair<Long, String>>? = cr.query(
        Calendars.CONTENT_URI,
        arrayOf(Calendars._ID, Calendars.CALENDAR_DISPLAY_NAME),
        "${Calendars.VISIBLE} = 1 AND ${Calendars.CALENDAR_ACCESS_LEVEL} >= ?",
        arrayOf(Calendars.CAL_ACCESS_CONTRIBUTOR.toString()),
        "${Calendars._ID} ASC",
    )?.use { cursor ->
        buildList {
            while (cursor.moveToNext()) {
                val id = cursor.getLong(0)
                add(id to (cursor.getString(1) ?: id.toString()))
            }
        }
    }

    private fun ContentValues.putTime(window: EventWindow, zone: String, recurringDuration: String?) {
        put(Events.DTSTART, window.start)
        put(Events.ALL_DAY, if (window.allDay) 1 else 0)
        put(Events.EVENT_TIMEZONE, if (window.allDay) "UTC" else zone)
        if (recurringDuration == null) {
            put(Events.DTEND, window.end)
        } else {
            putNull(Events.DTEND)
            put(Events.DURATION, recurringDuration)
        }
    }

    private suspend fun withCalendar(write: Boolean, block: (ContentResolver) -> ToolOutcome): ToolOutcome = withContext(Dispatchers.IO) {
        if (write) calendarWrites.withLock { accessCalendar(write, block) } else accessCalendar(write, block)
    }

    private fun accessCalendar(write: Boolean, block: (ContentResolver) -> ToolOutcome): ToolOutcome {
        missingPermission(write)?.let { return it }
        return when (val result = resultOf { block(context.contentResolver) }) {
            is Result.Success -> result.data
            is Result.Error -> {
                val cause = result.throwable
                Logger.w("CalendarTools", "Calendar provider action failed: ${cause?.javaClass?.simpleName}")
                missingPermission(write) ?: if (!write || cause is CalendarProviderUnavailable) failedRead() else failedWrite()
            }
        }
    }

    private fun missingPermission(write: Boolean): ToolOutcome? = when {
        context.checkSelfPermission(Manifest.permission.READ_CALENDAR) != PackageManager.PERMISSION_GRANTED ->
            failure(R.string.tool_calendar_no_permission, "calendar_read_permission")
        write && context.checkSelfPermission(Manifest.permission.WRITE_CALENDAR) != PackageManager.PERMISSION_GRANTED ->
            failure(R.string.tool_calendar_write_permission_required, "calendar_write_permission")
        else -> null
    }

    private fun eventUri(id: Long) = ContentUris.withAppendedId(Events.CONTENT_URI, id)

    private fun eventNotFound(id: Long) = failure(R.string.tool_calendar_event_not_found, "event_not_found", id.toString())
    private fun invalid(field: String) = failure(R.string.tool_calendar_invalid_value, "invalid_arguments", field)
    private fun invalidRange() = failure(R.string.tool_calendar_invalid_range, "invalid_time_range")
    private fun invalidOccurrence() = failure(R.string.tool_calendar_occurrence_not_found, "occurrence_not_found")
    private fun failedRead() = failure(R.string.tool_calendar_read_failed, "calendar_read_failed")
    private fun failedWrite() = failure(R.string.tool_calendar_write_failed, "calendar_write_failed")

    private fun failure(@StringRes resource: Int, code: String, vararg values: String): ToolOutcome =
        ToolOutcome.error(context.getString(resource, *values), mapOf("errorType" to code))

    private class CalendarProviderUnavailable : IllegalStateException()

    private companion object {
        fun positiveId(input: String?): Long? = input?.trim()?.toLongOrNull()?.takeIf { it > 0 }
        fun parseBoolean(input: String): Boolean? = when (input.trim().lowercase()) {
            "true" -> true
            "false" -> false
            else -> null
        }

        val timeFields = setOf("start_time", "end_time", "all_day")
        val eventFields = mapOf(
            "title" to "日程标题",
            "start_time" to "开始时间，ISO 8601 或 yyyy-MM-dd HH:mm。全天日程也可用 YYYY-MM-DD",
            "end_time" to "结束时间。新增默认一小时或一天。全天只填日期时，该日期不包含在日程内",
            "all_day" to "true/false，是否全天",
            "description" to "备注",
            "location" to "地点",
        )
        val mutationFields = mapOf(
            "event_id" to "查询结果中返回的事件 ID",
            "scope" to "all 为整个系列，this 为这一次。修改仅支持 all",
            "occurrence_time" to "scope=this 时使用查询结果返回的精确开始时间",
        )
        val eventProjection = arrayOf(
            Events.DTSTART, Events.DTEND, Events.DURATION, Events.ALL_DAY, Events.EVENT_TIMEZONE,
            Events.RRULE, Events.RDATE, Events.ORIGINAL_ID, Events.ORIGINAL_SYNC_ID, Events.STATUS,
            Calendars.CALENDAR_ACCESS_LEVEL,
        )
    }
}
