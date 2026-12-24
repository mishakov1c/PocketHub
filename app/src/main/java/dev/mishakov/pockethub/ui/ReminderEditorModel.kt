package dev.mishakov.pockethub.ui

import dev.mishakov.pockethub.data.NEW_DEADLINE_REQUIRED
import dev.mishakov.pockethub.data.ReminderEntity
import dev.mishakov.pockethub.data.ScheduleIssue
import dev.mishakov.pockethub.data.hasSameSchedule
import dev.mishakov.pockethub.data.ReminderOccurrenceEntity
import dev.mishakov.pockethub.data.nextScheduledUnseen
import dev.mishakov.pockethub.data.scheduleIssue
import dev.mishakov.pockethub.model.ReminderDates
import dev.mishakov.pockethub.model.RepeatRule
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

internal enum class QuickTimeType(val label: String) {
    AFTER("Через"), CLOCK("Время"), TOMORROW("Завтра")
}

// Clock values are minutes since midnight. Intervals are relative to the press.
internal data class QuickTime(val type: QuickTimeType, val minutes: Long) {
    init {
        require(if (type == QuickTimeType.AFTER) minutes > 0 else minutes in 0L..1439L)
    }

    val label: String
        get() = when (type) {
            QuickTimeType.AFTER -> when {
                minutes == 60L -> "+1 час"
                minutes % 60 == 0L -> "+${minutes / 60} ч"
                else -> "+$minutes мин"
            }
            QuickTimeType.CLOCK -> clock.toString()
            QuickTimeType.TOMORROW -> "Завтра $clock"
        }

    private val clock get() = LocalTime.ofSecondOfDay(minutes * 60)

    fun resolve(selected: LocalDateTime, now: LocalDateTime): LocalDateTime? = when (type) {
        QuickTimeType.CLOCK -> selected.toLocalDate().atTime(clock)
        QuickTimeType.TOMORROW -> now.toLocalDate().plusDays(1).atTime(clock)
        QuickTimeType.AFTER -> {
            val limit = java.time.temporal.ChronoUnit.MINUTES.between(
                now.withSecond(0).withNano(0), LocalDateTime.of(9999, 12, 31, 23, 59)
            )
            if (minutes > limit) null else now.plusMinutes(minutes).withSecond(0).withNano(0)
        }
    }

    companion object {
        val defaults = listOf(
            QuickTime(QuickTimeType.AFTER, 15), QuickTime(QuickTimeType.AFTER, 30),
            QuickTime(QuickTimeType.AFTER, 60), QuickTime(QuickTimeType.CLOCK, 540),
            QuickTime(QuickTimeType.CLOCK, 720), QuickTime(QuickTimeType.CLOCK, 1080),
            QuickTime(QuickTimeType.TOMORROW, 540)
        )

        fun encode(items: List<QuickTime>) = items.joinToString(",") { "${it.type.name}:${it.minutes}" }

        fun decode(raw: String?): List<QuickTime> = when (raw) {
            null -> defaults
            "" -> emptyList()
            else -> try {
                raw.split(',').map {
                    QuickTime(QuickTimeType.valueOf(it.substringBefore(':')), it.substringAfter(':').toLong())
                }.distinct()
            } catch (_: IllegalArgumentException) {
                defaults
            }
        }
    }
}

internal fun creationTime(now: LocalDateTime, day: LocalDate? = null): LocalDateTime? {
    val proposed = now.plusMinutes(30).withSecond(0).withNano(0)
    return when {
        day == null -> proposed
        day.isAfter(now.toLocalDate()) -> day.atTime(9, 0)
        day == proposed.toLocalDate() -> proposed
        else -> day.atTime(23, 59).takeIf { it.isAfter(now) }
    }
}

internal fun RepeatRule.editorLabel() = when (this) {
    RepeatRule.ONCE -> "Один раз"
    RepeatRule.HOURLY -> "Каждый час"
    RepeatRule.CUSTOM_WEEKDAYS -> "По выбранным дням недели"
    else -> title
}

internal fun ReminderEntity.needsNewDeadline(now: LocalDateTime) =
    !explicitlyActive && repeat == RepeatRule.ONCE.key && ReminderDates.parseStorage(dueLocal)?.isAfter(now) != true

internal enum class EditorField { TITLE, DEADLINE, DAYS, INTERVAL, QUIET, ACTIVE }

internal data class EditorProblem(val field: EditorField, val message: String)

internal data class EditorDraft(
    val title: String,
    val due: LocalDateTime,
    val rule: RepeatRule,
    val active: Boolean,
    val hours: Int?,
    val weekdays: Int,
    val quietStart: Int?,
    val quietEnd: Int?
) {
    fun item(id: String, initial: ReminderEntity?): ReminderEntity {
        val original = initial?.dueLocal?.let(ReminderDates::parseStorage)
        val sameDate = initial != null && initial.repeat == rule.key && original?.toLocalDate() == due.toLocalDate()
        // A metadata-only edit must never normalize a legacy cursor or reset delivery.
        val stored = if (initial != null && sameDate && original == due) initial.dueLocal else ReminderDates.formatStorage(due)
        return ReminderEntity(
            id = id,
            title = if (title == initial?.title) title else title.trim(),
            dueLocal = stored,
            repeat = rule.key,
            active = active,
            repeatDay = if (sameDate) initial?.repeatDay else ReminderDates.repeatDay(rule, due),
            repeatMonth = if (sameDate) initial?.repeatMonth else ReminderDates.repeatMonth(rule, due),
            hourInterval = when {
                rule == RepeatRule.HOURLY -> hours
                sameDate && initial != null && initial.dueLocal == stored -> initial.hourInterval
                else -> null
            },
            repeatWeekdays = weekdays.takeIf { rule == RepeatRule.CUSTOM_WEEKDAYS },
            quietStartHour = quietStart.takeIf { rule == RepeatRule.HOURLY },
            quietEndHour = quietEnd.takeIf { rule == RepeatRule.HOURLY },
            scheduleEpoch = initial?.scheduleEpoch
        )
    }

    fun deadlineProblem(
        item: ReminderEntity, initial: ReminderEntity?, completed: Boolean, restart: Boolean, now: LocalDateTime,
        needsFreshDeadline: Boolean = initial?.needsNewDeadline(now) == true
    ): String? {
        val changed = initial == null || !initial.hasSameSchedule(item)
        val rearming = active && (completed || restart || needsFreshDeadline)
        return when {
            rearming && (!due.isAfter(now) || item.dueLocal == initial?.dueLocal) -> NEW_DEADLINE_REQUIRED
            changed && !due.isAfter(now) -> "Выберите будущую дату и время"
            else -> null
        }
    }

    fun problem(item: ReminderEntity, initial: ReminderEntity?, completed: Boolean, restart: Boolean,
        now: LocalDateTime, needsFreshDeadline: Boolean = initial?.needsNewDeadline(now) == true): EditorProblem? {
        if (title.isBlank()) return EditorProblem(EditorField.TITLE, "Введите название")
        if (item.title.length > 200 && title != initial?.title) {
            return EditorProblem(EditorField.TITLE, "Название должно содержать не более 200 символов")
        }
        deadlineProblem(item, initial, completed, restart, now, needsFreshDeadline)?.let { return EditorProblem(EditorField.DEADLINE, it) }
        if (completed && !active && (restart || initial?.hasSameSchedule(item) != true)) {
            return EditorProblem(EditorField.ACTIVE, "Для нового срока включите напоминание")
        }
        return when (item.scheduleIssue()) {
            null -> null
            ScheduleIssue.INVALID_INTERVAL -> EditorProblem(EditorField.INTERVAL, "Укажите интервал от 1 до 24 часов")
            ScheduleIssue.INVALID_WEEKDAYS -> EditorProblem(EditorField.DAYS, "Выберите хотя бы один день недели")
            ScheduleIssue.INVALID_QUIET_HOURS -> EditorProblem(EditorField.QUIET, "Начало и конец тихих часов должны различаться")
            ScheduleIssue.NO_ALLOWED_HOURLY_SLOT -> EditorProblem(EditorField.QUIET,
                "Тихие часы исключают все срабатывания. Измените интервал или тихие часы.")
            else -> EditorProblem(EditorField.DEADLINE, "Проверьте параметры расписания")
        }
    }
}

internal fun ReminderEntity.nextPlan(
    now: LocalDateTime, zone: ZoneId = ZoneId.systemDefault(), exceptions: List<ReminderOccurrenceEntity> = emptyList()
): LocalDateTime? {
    if (repeat == RepeatRule.ONCE.key || scheduleIssue() != null) return null
    // Show the next planned slot of the series, excluding slots already
    // skipped, moved or completed. Individual actions keep their own deadlines.
    return nextScheduledUnseen(now.atZone(zone), exceptions)?.atZone(zone)?.toLocalDateTime()
}

internal fun ReminderEntity.calendarDescription(due: LocalDateTime, next: LocalDateTime?): String? {
    val day = repeatDay ?: due.dayOfMonth
    val actual = next ?: due
    val month = DateTimeFormatter.ofPattern("d MMMM", Locale.forLanguageTag("ru"))
    val base = when (repeat) {
        "monthly" -> "Ежемесячно $day-го числа"
        "yearly" -> "Ежегодно $day " + due.format(month).substringAfter(' ')
        else -> return null
    }
    return if (day == actual.dayOfMonth) base else "$base · ${actual.format(month)}"
}
