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
        quietEndHour: Int? = null
    ): SurroundingOccurrences {
        var range = around(anchor, rule, hourInterval, now.toLocalDateTime(), repeatWeekdays, quietStartHour, quietEndHour)
        while (range.nextDue?.atZone(now.zone)?.toInstant()?.let { !it.isAfter(now.toInstant()) } == true) {
            range = around(anchor, rule, hourInterval, requireNotNull(range.nextDue), repeatWeekdays, quietStartHour, quietEndHour)
        }
        while (range.latestDue?.atZone(now.zone)?.toInstant()?.isAfter(now.toInstant()) == true) {
            range = around(anchor, rule, hourInterval, requireNotNull(range.latestDue).minusNanos(1), repeatWeekdays, quietStartHour, quietEndHour)
        }
        return range
    }

    fun around(
        anchor: LocalDateTime,
        rule: RepeatRule,
        hourInterval: Int?,
        now: LocalDateTime,
        repeatWeekdays: Int? = null,
        quietStartHour: Int? = null,
        quietEndHour: Int? = null
    ): SurroundingOccurrences {
        val mask = when (rule) {
            RepeatRule.WEEKDAYS -> ReminderScheduleFilter.WEEKDAYS
            RepeatRule.WEEKENDS -> ReminderScheduleFilter.WEEKENDS
            RepeatRule.CUSTOM_WEEKDAYS -> repeatWeekdays ?: 0
            else -> null
        }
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
                        LocalDate.of(month.year, month.monthValue, minOf(anchor.dayOfMonth, month.lengthOfMonth())),
                        anchor.toLocalTime()
                    )
                }
                RepeatRule.YEARLY -> {
                    val year = anchor.year + i.toInt()
                    val month = YearMonth.of(year, anchor.monthValue)
                    LocalDateTime.of(
                        LocalDate.of(year, anchor.monthValue, minOf(anchor.dayOfMonth, month.lengthOfMonth())),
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

    fun isUnseen(lastHandledLocal: String?, slot: LocalDateTime): Boolean {
        val last = lastHandledLocal?.let(ReminderDates::parseStorage) ?: return true
        return last.isBefore(slot)
    }
}
