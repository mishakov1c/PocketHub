package dev.mishakov.pockethub.model

import java.time.LocalDate
import java.time.LocalDateTime
import java.time.YearMonth
import java.time.ZonedDateTime
import java.time.temporal.ChronoUnit

data class SurroundingOccurrences(
    val latestDue: LocalDateTime?,
    val nextDue: LocalDateTime?
)

/**
 * All repetitions derive from the original dueLocal anchor. A late delivery must not
 * move the schedule; monthly 31st / annual February 29th must not drift.
 *
 * Times are local wall-clock values. DST gaps/overlaps are resolved by Android's
 * default time-zone conversion when the next system alarm is scheduled.
 */
object ReminderRecurrence {
    // During a DST overlap the first occurrence of a local time is used, just
    // like atZone when setting the alarm. In a gap atZone shifts it forward.
    // Compare instants as well as local time so a resumed app uses the same rule.
    fun around(
        anchor: LocalDateTime,
        rule: RepeatRule,
        hourInterval: Int?,
        now: ZonedDateTime,
        repeatWeekdays: Int? = null,
        quietStartHour: Int? = null,
        quietEndHour: Int? = null,
        lastHandled: LocalDateTime? = null,
        repeatDay: Int? = null,
        repeatMonth: Int? = null
    ): SurroundingOccurrences {
        val mask = ReminderScheduleFilter.weekdayMask(rule, repeatWeekdays)
        val instant = now.toInstant()
        fun rangeAt(time: LocalDateTime) =
            around(anchor, rule, hourInterval, time, repeatWeekdays, quietStartHour, quietEndHour, repeatDay, repeatMonth)

        fun allowedAtResolvedTime(slot: ZonedDateTime): Boolean {
            val local = slot.toLocalDateTime()
            return (mask == null || ReminderScheduleFilter.includesDay(mask, local)) &&
                (rule != RepeatRule.HOURLY || quietStartHour == null || quietEndHour == null ||
                    !ReminderScheduleFilter.isQuiet(local.hour, quietStartHour, quietEndHour))
        }
        val range = rangeAt(now.toLocalDateTime())
        var latest = range.latestDue
        var next = range.nextDue
        // In the second copy of an overlapped hour, a later wall-clock slot may already be due.
        while (next != null && !next.atZone(now.zone).toInstant().isAfter(instant)) {
            latest = next
            next = rangeAt(next).nextDue
        }
        // In a gap, retain a future shifted slot as a candidate for the next alarm.
        while (latest != null) {
            val resolved = latest.atZone(now.zone)
            if (allowedAtResolvedTime(resolved)) {
                if (!resolved.toInstant().isAfter(instant)) break
                if (next == null || !resolved.toInstant().isAfter(next.atZone(now.zone).toInstant())) {
                    next = latest
                }
            }
            latest = rangeAt(latest.minusNanos(1)).latestDue
        }
        // A clock rollback must not schedule an already handled local slot.
        if (next != null && lastHandled != null && !next.isAfter(lastHandled)) {
            next = rangeAt(lastHandled).nextDue
        }
        while (next != null) {
            val resolved = next.atZone(now.zone)
            if (resolved.toInstant().isAfter(instant) && allowedAtResolvedTime(resolved)) break
            next = rangeAt(next).nextDue
        }
        return SurroundingOccurrences(latest, next)
    }

    fun around(
        anchor: LocalDateTime,
        rule: RepeatRule,
        hourInterval: Int?,
        now: LocalDateTime,
        repeatWeekdays: Int? = null,
        quietStartHour: Int? = null,
        quietEndHour: Int? = null,
        repeatDay: Int? = null,
        repeatMonth: Int? = null
    ): SurroundingOccurrences {
        if (!validCalendarAnchor(anchor, rule, repeatDay, repeatMonth))
            return SurroundingOccurrences(null, null)
        val mask = ReminderScheduleFilter.weekdayMask(rule, repeatWeekdays)
        if (mask != null) return ReminderScheduleFilter.aroundWeekdays(anchor, mask, now)
        if (rule == RepeatRule.HOURLY && (quietStartHour != null || quietEndHour != null)) {
            if (hourInterval == null || quietStartHour == null || quietEndHour == null ||
                !ReminderScheduleFilter.hasAllowedHourlySlot(anchor, hourInterval, quietStartHour, quietEndHour))
                return SurroundingOccurrences(null, null)
            val raw = around(anchor, rule, hourInterval, now)
            val latest = raw.latestDue?.let { slot ->
                (0L..23L).asSequence().map { slot.minusHours(it * hourInterval) }
                    .firstOrNull { !it.isBefore(anchor) && !ReminderScheduleFilter.isQuiet(it.hour, quietStartHour, quietEndHour) }
            }
            val next = raw.nextDue?.let { slot ->
                (0L..23L).asSequence().map { slot.plusHours(it * hourInterval) }
                    .firstOrNull { !ReminderScheduleFilter.isQuiet(it.hour, quietStartHour, quietEndHour) }
            }
            return SurroundingOccurrences(latest, next)
        }
        if (rule == RepeatRule.HOURLY && (hourInterval == null || hourInterval !in 1..24)) {
            return SurroundingOccurrences(null, null)
        }
        if (anchor.isAfter(now)) return SurroundingOccurrences(null, anchor)
        if (rule == RepeatRule.ONCE) return SurroundingOccurrences(anchor, null)

        val index = when (rule) {
            RepeatRule.HOURLY -> ChronoUnit.MINUTES.between(anchor, now) / (hourInterval!! * 60L)
            RepeatRule.DAILY -> ChronoUnit.DAYS.between(anchor.toLocalDate(), now.toLocalDate())
            RepeatRule.WEEKLY -> ChronoUnit.DAYS.between(anchor.toLocalDate(), now.toLocalDate()) / 7L
            RepeatRule.MONTHLY -> ChronoUnit.MONTHS.between(
                YearMonth.from(anchor), YearMonth.from(now)
            )
            RepeatRule.YEARLY -> (now.year - anchor.year).toLong()
            RepeatRule.ONCE, RepeatRule.WEEKDAYS, RepeatRule.WEEKENDS, RepeatRule.CUSTOM_WEEKDAYS -> error("Handled above")
        }

        fun occurrence(i: Long): LocalDateTime {
            return when (rule) {
                RepeatRule.HOURLY -> anchor.plusHours(i * hourInterval!!)
                RepeatRule.DAILY -> anchor.plusDays(i)
                RepeatRule.WEEKLY -> anchor.plusWeeks(i)
                RepeatRule.MONTHLY -> {
                    val month = YearMonth.from(anchor).plusMonths(i)
                    LocalDateTime.of(
                        LocalDate.of(month.year, month.monthValue, minOf(repeatDay ?: anchor.dayOfMonth, month.lengthOfMonth())),
                        anchor.toLocalTime()
                    )
                }
                RepeatRule.YEARLY -> {
                    val year = anchor.year + i.toInt()
                    val month = YearMonth.of(year, repeatMonth ?: anchor.monthValue)
                    LocalDateTime.of(
                        LocalDate.of(year, anchor.monthValue, minOf(repeatDay ?: anchor.dayOfMonth, month.lengthOfMonth())),
                        anchor.toLocalTime()
                    )
                }
                RepeatRule.ONCE, RepeatRule.WEEKDAYS, RepeatRule.WEEKENDS, RepeatRule.CUSTOM_WEEKDAYS -> error("Handled above")
            }
        }

        var candidateIndex = index
        var candidate = occurrence(candidateIndex)
        if (candidate.isAfter(now)) {
            candidateIndex--
            candidate = if (candidateIndex >= 0) occurrence(candidateIndex) else anchor
        }
        val latest = if (candidateIndex >= 0) candidate else null
        val next = occurrence(candidateIndex + 1)
        return SurroundingOccurrences(latest, next)
    }

    /** A clamped cursor imported from Windows can retain a larger calendar day. */
    internal fun validCalendarAnchor(
        anchor: LocalDateTime, rule: RepeatRule, repeatDay: Int?, repeatMonth: Int?
    ): Boolean {
        if (rule != RepeatRule.MONTHLY && rule != RepeatRule.YEARLY) return true
        val day = repeatDay ?: anchor.dayOfMonth
        if (day !in 1..31) return false
        if (rule == RepeatRule.YEARLY) {
            val month = repeatMonth ?: anchor.monthValue
            if (month !in 1..12 || month != anchor.monthValue ||
                day > YearMonth.of(2000, month).lengthOfMonth()) return false
        }
        return anchor.dayOfMonth == minOf(day, YearMonth.from(anchor).lengthOfMonth())
    }

    fun isUnseen(lastHandledLocal: String?, slot: LocalDateTime): Boolean {
        val last = lastHandledLocal?.let(ReminderDates::parseStorage) ?: return true
        return last.isBefore(slot)
    }
}
