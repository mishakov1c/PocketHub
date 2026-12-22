package dev.mishakov.pockethub.model

import java.time.LocalDateTime

/** Monday is bit 0, Sunday is bit 6. Quiet hours are start-inclusive, end-exclusive. */
object ReminderScheduleFilter {
    const val WEEKDAYS = 31
    const val WEEKENDS = 96
    const val ALL_DAYS = 127

    fun weekdayMask(rule: RepeatRule, customMask: Int?): Int? = when (rule) {
        RepeatRule.WEEKDAYS -> WEEKDAYS
        RepeatRule.WEEKENDS -> WEEKENDS
        RepeatRule.CUSTOM_WEEKDAYS -> customMask ?: 0
        else -> null
    }

    fun validWeekdays(mask: Int): Boolean = mask in 1..ALL_DAYS

    fun includesDay(mask: Int, date: LocalDateTime): Boolean =
        validWeekdays(mask) && (mask and (1 shl (date.dayOfWeek.value - 1))) != 0

    fun validQuietHours(start: Int, end: Int): Boolean =
        start in 0..23 && end in 0..23 && start != end

    fun isQuiet(hour: Int, start: Int, end: Int): Boolean {
        require(validQuietHours(start, end))
        return if (start < end) hour >= start && hour < end
        else hour >= start || hour < end
    }

    fun hasAllowedHourlySlot(anchor: LocalDateTime, interval: Int, start: Int, end: Int): Boolean {
        if (interval !in 1..24 || !validQuietHours(start, end)) return false
        return (0 until 24).any { !isQuiet((anchor.hour + it * interval) % 24, start, end) }
    }

    fun aroundWeekdays(anchor: LocalDateTime, mask: Int, now: LocalDateTime): SurroundingOccurrences {
        if (!validWeekdays(mask)) return SurroundingOccurrences(null, null)
        val day = maxOf(anchor.toLocalDate(), now.toLocalDate())
        val candidate = day.atTime(anchor.toLocalTime())
        val latest = (0L..7L).asSequence().map { candidate.minusDays(it) }
            .firstOrNull { !it.isBefore(anchor) && !it.isAfter(now) && includesDay(mask, it) }
        val next = (0L..7L).asSequence().map { candidate.plusDays(it) }
            .firstOrNull { !it.isBefore(anchor) && it.isAfter(now) && includesDay(mask, it) }
        return SurroundingOccurrences(latest, next)
    }
}
