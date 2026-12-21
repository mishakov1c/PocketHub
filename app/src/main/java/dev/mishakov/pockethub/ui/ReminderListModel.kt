package dev.mishakov.pockethub.ui

import dev.mishakov.pockethub.data.ReminderEntity
import dev.mishakov.pockethub.data.ReminderOccurrenceEntity
import dev.mishakov.pockethub.data.reminderListEntries
import dev.mishakov.pockethub.model.OccurrenceState
import dev.mishakov.pockethub.model.ReminderDates
import dev.mishakov.pockethub.model.RepeatRule
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

internal enum class ReminderTab(val label: String) {
    ALL("Все"), FAVORITES("Избранные"), DISABLED("Выключенные")
}

internal data class ReminderLine(
    val item: ReminderEntity,
    val time: LocalDateTime?,
    val state: OccurrenceState?,
    val overdue: Boolean
) {
    val completed get() = state == OccurrenceState.COMPLETED
    val disabled get() = !item.explicitlyActive || completed
    val repeatLabel get() = item.listRepeatLabel()

    fun matches(tab: ReminderTab, term: String = ""): Boolean =
        item.title.contains(term, ignoreCase = true) && when (tab) {
            ReminderTab.ALL -> true
            ReminderTab.FAVORITES -> item.favorite
            ReminderTab.DISABLED -> disabled
        }
}

// Keep the UI classification separate from the scheduler's local delivery flag.
// Closing one occurrence is not a request to disable a series across devices.
internal fun reminderLines(
    rows: List<ReminderEntity>, bySeries: Map<String, List<ReminderOccurrenceEntity>>, now: ZonedDateTime
): List<ReminderLine> = reminderListEntries(rows, bySeries, now).map { entry ->
    val item = entry.item
    val once = item.repeat == RepeatRule.ONCE.key
    val current = if (once) bySeries[item.id]?.firstOrNull { it.originalSlot == item.dueLocal } else entry.exception
    val completed = once && current?.stateValue() == OccurrenceState.COMPLETED
    val disabled = !item.explicitlyActive || completed
    val state = when {
        completed -> OccurrenceState.COMPLETED
        disabled -> null
        else -> current?.stateValue()
    }
    val time = when {
        // changedLocal is the only recorded action timestamp. Never pass a scheduled
        // or delivered time off as a completion time on older records.
        completed -> current.changedLocal?.let(ReminderDates::parseStorage)
        disabled -> ReminderDates.parseStorage(item.dueLocal)
        once -> current?.effectiveDateTime() ?: entry.shownTime
        else -> entry.shownTime
    }
    ReminderLine(item, time, state, !disabled && state != OccurrenceState.SKIPPED &&
        time != null && !time.atZone(now.zone).isAfter(now))
}.sortedWith(compareBy<ReminderLine>(
    { when { it.disabled -> 2; it.overdue -> 0; else -> 1 } },
    { if (it.disabled || it.state == OccurrenceState.SKIPPED) LocalDateTime.MAX else it.time ?: LocalDateTime.MAX },
    { it.item.title.lowercase() },
    { it.item.id }
))

private val displayTime = DateTimeFormatter.ofPattern("HH:mm", Locale.ROOT)
private val displayDate = DateTimeFormatter.ofPattern("dd.MM.uuuu, HH:mm", Locale.ROOT)

internal fun ReminderLine.dateLabel(today: LocalDate): String {
    if (time == null) return if (completed) "Время выполнения неизвестно" else "Нет ближайшего срабатывания"
    if (disabled && !completed && item.repeat != RepeatRule.ONCE.key) return time.format(displayTime)
    return if (time.toLocalDate() == today) "Сегодня, " + time.format(displayTime) else time.format(displayDate)
}

private val weekdayRepeats = listOf(
    "По понедельникам", "По вторникам", "По средам", "По четвергам", "По пятницам", "По субботам", "По воскресеньям"
)

private fun ReminderEntity.listRepeatLabel(): String? {
    val rule = RepeatRule.fromKey(repeat)
    if (rule == RepeatRule.CUSTOM_WEEKDAYS) {
        val selected = repeatWeekdays ?: 0
        if (selected.countOneBits() == 1) return weekdayRepeats.getOrNull(selected.countTrailingZeroBits())
    }
    return repeatLabel()?.short
}
