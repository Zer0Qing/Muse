package io.zer0.muse.schedule

import java.time.LocalTime

internal object DailyScheduleTimes {
    const val PREFIX = "daily:"
    private val clockTime = Regex("[0-9]{2}:[0-9]{2}")
    private val legacyDaily = Regex("""([0-9]{1,2})\s+([0-9]{1,2})\s+\*\s+\*\s+\*""")

    fun encode(times: List<LocalTime>): String =
        if (times.isEmpty()) "" else times.distinct().sorted().joinToString(",", prefix = PREFIX)

    fun parse(expression: String): List<LocalTime> {
        require(expression.startsWith(PREFIX))
        val timeList = expression.removePrefix(PREFIX)
        require(timeList.length <= 6 * 24 * 60)
        return timeList.split(',').map { time ->
            require(clockTime.matches(time)) { "daily schedules require HH:mm times" }
            val hour = time.take(2).toInt()
            val minute = time.takeLast(2).toInt()
            require(hour in 0..23 && minute in 0..59) { "daily schedule time is out of range" }
            LocalTime.of(hour, minute)
        }.distinct().sorted()
    }

    fun editableTimes(expression: String): List<LocalTime>? {
        val trimmed = expression.trim()
        if (trimmed.isBlank()) return emptyList()
        if (trimmed.startsWith(PREFIX)) return runCatching { parse(trimmed) }.getOrNull()
        val legacy = legacyDaily.matchEntire(trimmed) ?: return null
        val minute = legacy.groupValues[1].toInt()
        val hour = legacy.groupValues[2].toInt()
        if (hour !in 0..23 || minute !in 0..59) return null
        return listOf(LocalTime.of(hour, minute))
    }
}
