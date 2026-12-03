package io.zer0.muse.tools

import android.provider.CalendarContract
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.format.ResolverStyle
import java.util.TimeZone

/**
 * 日历的**语义层**：三件容易错、错了又很难被发现的事。
 *
 *  1. **重复日程要查 Instances**：`Events` 表里一条重复日程只有一行（首次的 DTSTART），
 *     查它会漏掉今天、明天以及之后的每一次 —— 用户看到的是"我的站会今天不见了"。
 *  2. **全天事件是 UTC 午夜**：CalendarContract 要求全天事件的 DTSTART/DTEND 落在 UTC 零点，
 *     DTEND 不含当日。用本地毫秒写入，东半球看着没事，西半球会整体前移一天。
 *  3. **写哪个日历必须明确**：用户有多个可写日历（工作/个人/家庭）时，
 *     静默写进"第一个"等于把内容放进了错误的日程表 —— 这比报错难查得多。
 */
object CalendarSemantics {
    internal const val MAX_DAYS_AHEAD = 365
    internal const val MAX_INSTANCES = 200
    private const val HOUR_MS = 3_600_000L
    private const val DAY_MS = 24 * HOUR_MS
    private val isoDate = Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}")
    private val legacyDuration = Regex("P[0-9]+S")
    private val weekDuration = Regex("P([0-9]+)W")
    private val legacyFormats = listOf("uuuu-MM-dd HH:mm:ss", "uuuu-MM-dd HH:mm", "uuuu/MM/dd HH:mm")
        .map { DateTimeFormatter.ofPattern(it).withResolverStyle(ResolverStyle.STRICT) }

    internal data class EventTime(val epochMillis: Long, val date: LocalDate, val time: LocalTime) {
        fun exclusiveDate(): LocalDate = if (time == LocalTime.MIDNIGHT) date else date.plusDays(1)

        fun isAfterOnCalendar(other: EventTime): Boolean =
            date > other.date || date == other.date && time > other.time
    }

    internal data class EventWindow(
        val start: Long,
        val end: Long,
        val allDay: Boolean,
    ) {
        fun recurringDuration(): String? {
            val millis = end - start
            return when {
                allDay -> "P${millis / DAY_MS}D"
                millis % 1_000 == 0L -> "PT${millis / 1_000}S"
                else -> null
            }
        }
    }

    internal data class ReadWindow(val date: LocalDate, val daysAhead: Int, val zone: ZoneId) {
        private val endDate = date.plusDays(daysAhead.toLong() + 1)
        private val localStart = date.atStartOfDay(zone).toInstant().toEpochMilli()
        private val localEnd = endDate.atStartOfDay(zone).toInstant().toEpochMilli()
        private val utcStart = utcMidnight(date)
        private val utcEnd = utcMidnight(endDate)
        val queryStart: Long get() = minOf(localStart, utcStart)
        val queryEnd: Long get() = maxOf(localEnd, utcEnd)

        fun includes(start: Long, end: Long, allDay: Boolean): Boolean {
            val low = if (allDay) utcStart else localStart
            val high = if (allDay) utcEnd else localEnd
            return if (end <= start) start in low until high else start < high && end > low
        }
    }

    internal fun date(raw: String): LocalDate? = raw.trim().takeIf(isoDate::matches)
        ?.let { runCatching { LocalDate.parse(it) }.getOrNull()?.takeIf { date -> date.year > 0 } }

    internal fun parseTime(raw: String, zone: ZoneId, allowDateOnly: Boolean = false): EventTime? {
        val text = raw.trim().takeIf { it.length in 1..64 } ?: return null
        if (allowDateOnly) {
            date(text)?.let { return EventTime(utcMidnight(it), it, LocalTime.MIDNIGHT) }
        }
        runCatching { OffsetDateTime.parse(text) }.getOrNull()?.takeIf { it.year in 1..9999 }?.let {
            return EventTime(it.toInstant().toEpochMilli(), it.toLocalDate(), it.toLocalTime())
        }
        val local = sequenceOf(DateTimeFormatter.ISO_LOCAL_DATE_TIME).plus(legacyFormats)
            .firstNotNullOfOrNull { runCatching { LocalDateTime.parse(text, it) }.getOrNull()?.takeIf { local -> local.year in 1..9999 } }
            ?: return null
        val offset = zone.rules.getValidOffsets(local).singleOrNull() ?: return null
        return EventTime(local.toInstant(offset).toEpochMilli(), local.toLocalDate(), local.toLocalTime())
    }

    internal fun utcMidnight(date: LocalDate): Long = date.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()

    internal fun createWindow(start: EventTime, end: EventTime?, allDay: Boolean): EventWindow? =
        if (allDay) {
            if (end != null && !end.isAfterOnCalendar(start)) null
            else allDayWindow(start.date, end?.exclusiveDate() ?: start.date.plusDays(1))
        } else {
            eventWindow(start.epochMillis, end?.epochMillis ?: (start.epochMillis + HOUR_MS), allDay = false)
        }

    internal fun changeWindow(
        original: EventWindow,
        start: EventTime?,
        end: EventTime?,
        allDay: Boolean,
        zone: ZoneId,
    ): EventWindow? {
        val originalZone = if (original.allDay) ZoneOffset.UTC else zone
        val originalStart = Instant.ofEpochMilli(original.start).atZone(originalZone)
        val originalEnd = Instant.ofEpochMilli(original.end).atZone(originalZone)
        if (allDay) {
            if (start != null && end != null && !end.isAfterOnCalendar(start)) return null
            val newStart = start?.date ?: originalStart.toLocalDate()
            val exclusiveDate = if (originalEnd.toLocalTime() == LocalTime.MIDNIGHT) {
                originalEnd.toLocalDate()
            } else {
                originalEnd.toLocalDate().plusDays(1)
            }
            val dayCount = (exclusiveDate.toEpochDay() - originalStart.toLocalDate().toEpochDay()).coerceAtLeast(1)
            val newEnd = end?.exclusiveDate() ?: newStart.plusDays(dayCount)
            return allDayWindow(newStart, newEnd)
        }
        val oldStart = if (original.allDay) originalStart.toLocalDate().atStartOfDay(zone).toInstant().toEpochMilli() else original.start
        val oldEnd = if (original.allDay) originalEnd.toLocalDate().atStartOfDay(zone).toInstant().toEpochMilli() else original.end
        val newStart = start?.epochMillis ?: oldStart
        val newEnd = end?.epochMillis ?: (newStart + (oldEnd - oldStart))
        return eventWindow(newStart, newEnd, allDay = false)
    }

    internal fun eventWindow(start: Long, end: Long, allDay: Boolean): EventWindow? =
        EventWindow(start, end, allDay).takeIf { end > start }

    private fun allDayWindow(start: LocalDate, end: LocalDate): EventWindow? =
        eventWindow(utcMidnight(start), utcMidnight(end), allDay = true)

    internal fun durationMillis(raw: String?): Long? {
        val value = raw?.takeIf { it.length in 1..32 } ?: return null
        val normalized = if (legacyDuration.matches(value)) "PT${value.drop(1)}" else value
        return runCatching {
            val weeks = weekDuration.matchEntire(normalized)?.groupValues?.get(1)?.toLong()
            if (weeks != null) Duration.ofDays(Math.multiplyExact(weeks, 7)).toMillis() else Duration.parse(normalized).toMillis()
        }.getOrNull()?.takeIf { it > 0 }
    }

    /** 实例查询列。带 EVENT_ID 是为了后续能按对象更新/删除。 */
    val INSTANCE_PROJECTION: Array<String> = arrayOf(
        CalendarContract.Instances.TITLE,
        CalendarContract.Instances.BEGIN,
        CalendarContract.Instances.END,
        CalendarContract.Instances.EVENT_LOCATION,
        CalendarContract.Instances.EVENT_ID,
        CalendarContract.Instances.ALL_DAY,
    )

    /**
     * 实例查询的 URI：把展开窗口编进路径（`instances/when/<begin>/<end>`）。
     *
     * 窗口必须显式给出，CalendarContract 不接受"无窗口"的实例查询。
     */
    fun instancesUri(startMs: Long, endMsExclusive: Long) = CalendarContract.Instances.CONTENT_URI.buildUpon()
        .appendPath(startMs.toString())
        .appendPath(endMsExclusive.toString())
        .build()

    /**
     * 全天事件的 UTC 归一化。
     *
     * @param startMs 用户意图中的开始（任意时刻，取其所在日期）
     * @param endMsExclusive 用户意图中的结束（不含），同样取其所在日期
     * @return (DTSTART, DTEND)，两者都是 UTC 零点，且 DTEND = 结束日 + 1 天（不含）
     */
    fun normalizeAllDay(startMs: Long, endMsExclusive: Long, zone: TimeZone = TimeZone.getDefault()): Pair<Long, Long> {
        val zoneId = zone.toZoneId()
        val startDate = LocalDate.ofInstant(Instant.ofEpochMilli(startMs), zoneId)
        // 结束时间按"最后一毫秒所属的那一天"算，避免 23:59:59.999 被判成次日
        val endDate = LocalDate.ofInstant(Instant.ofEpochMilli(endMsExclusive - 1), zoneId).plusDays(1)
        val startUtc = startDate.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
        val endUtc = endDate.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
        return startUtc to endUtc
    }

    /** 重复日程的作用域：整个系列，还是只这一次。 */
    enum class RecurrenceScope {
        ALL,
        THIS,
        ;

        companion object {
            fun parse(raw: String?): RecurrenceScope? = when (raw?.trim()?.lowercase()) {
                null, "", "all", "series" -> ALL
                "this", "instance", "single" -> THIS
                else -> null
            }
        }
    }

    /** 更新/删除被拒绝的原因。文案由调用方翻译，这里只给代号（保持纯函数可测）。 */
    enum class MutationRejection {
        INVALID_ID,
        NOTHING_TO_UPDATE,
        THIS_SCOPE_NEEDS_OCCURRENCE_TIME,
        THIS_SCOPE_UPDATE_UNSUPPORTED,
    }

    /**
     * 更新前的校验。
     *
     * `scope=THIS` 目前**只支持取消某一次**（走删除），不支持"只改这一次"：
     * 修改单个实例要写例外行并重算系列，做不对会把整个重复日程弄乱 ——
     * 与其半吊子支持，不如明确拒绝并给出可行替代。
     */
    fun checkUpdate(eventId: Long?, scope: RecurrenceScope?, hasAnyField: Boolean, occurrenceTime: Long?): MutationRejection? = when {
        eventId == null || eventId <= 0L -> MutationRejection.INVALID_ID
        !hasAnyField -> MutationRejection.NOTHING_TO_UPDATE
        scope == RecurrenceScope.THIS && occurrenceTime == null -> MutationRejection.THIS_SCOPE_NEEDS_OCCURRENCE_TIME
        scope == RecurrenceScope.THIS -> MutationRejection.THIS_SCOPE_UPDATE_UNSUPPORTED
        else -> null
    }

    /** 删除前的校验：单次取消必须给出该次的开始时间。 */
    fun checkDelete(eventId: Long?, scope: RecurrenceScope?, occurrenceTime: Long?): MutationRejection? = when {
        eventId == null || eventId <= 0L -> MutationRejection.INVALID_ID
        scope == RecurrenceScope.THIS && occurrenceTime == null -> MutationRejection.THIS_SCOPE_NEEDS_OCCURRENCE_TIME
        else -> null
    }

    /** 目标日历的选择结果。 */
    sealed interface CalendarChoice {
        data class Chosen(val id: Long, val displayName: String) : CalendarChoice

        /** 有多个可写日历而调用方没指定：**不能替用户猜**。 */
        data class Ambiguous(val candidates: List<Pair<Long, String>>) : CalendarChoice

        data class UnknownId(val id: Long) : CalendarChoice

        data object None : CalendarChoice
    }

    /**
     * 决定写进哪个日历。
     *
     * 规则很直白：指定了就必须存在；没指定且只有一个就选它；
     * 有多个就返回 [CalendarChoice.Ambiguous] 让调用方去问用户，而不是随便挑一个。
     */
    fun chooseCalendar(candidates: List<Pair<Long, String>>, requested: Long?): CalendarChoice = when {
        requested != null -> candidates.firstOrNull { it.first == requested }
            ?.let { CalendarChoice.Chosen(it.first, it.second) }
            ?: CalendarChoice.UnknownId(requested)
        candidates.isEmpty() -> CalendarChoice.None
        candidates.size == 1 -> CalendarChoice.Chosen(candidates[0].first, candidates[0].second)
        else -> CalendarChoice.Ambiguous(candidates)
    }
}
