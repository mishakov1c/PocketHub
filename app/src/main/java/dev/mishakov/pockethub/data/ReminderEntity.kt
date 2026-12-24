package dev.mishakov.pockethub.data

import androidx.room.Entity
import androidx.room.PrimaryKey
import dev.mishakov.pockethub.model.ReminderDates
import dev.mishakov.pockethub.model.ReminderRecurrence
import dev.mishakov.pockethub.model.ReminderScheduleFilter
import dev.mishakov.pockethub.model.RepeatRule
import dev.mishakov.pockethub.model.SurroundingOccurrences
import java.time.ZonedDateTime

// dueLocal is the original local wall-clock anchor; never shift it after delivery.
// hourInterval: 1..24 for "hourly"; lastHandledLocal: last scheduled occurrence delivered.
@Entity(tableName = "reminders")
data class ReminderEntity(
    @PrimaryKey val id: String,
    val title: String,
    val dueLocal: String?,
    val repeat: String,
    val active: Boolean,
    val repeatDay: Int?,
    val repeatMonth: Int?,
    val hourInterval: Int? = null,
    val lastHandledLocal: String? = null,
    @androidx.room.ColumnInfo(defaultValue = "1") val explicitlyActive: Boolean = active,
    val repeatWeekdays: Int? = null,
    val quietStartHour: Int? = null,
    val quietEndHour: Int? = null,
    @androidx.room.ColumnInfo(defaultValue = "0") val favorite: Boolean = false,
    /** Kept only on this device after rejecting a remote deletion. */
    @androidx.room.ColumnInfo(defaultValue = "0") val syncLocalOnly: Boolean = false,
    @androidx.room.ColumnInfo(defaultValue = "'scheduled'") val kind: String = "scheduled",
    val inboxRank: Long? = null,
    val scheduleEpoch: String? = null
)

internal val ReminderEntity.isInbox: Boolean get() = kind == "inbox"
internal val ReminderEntity.isScheduled: Boolean get() = kind == "scheduled" && dueLocal != null

internal enum class ScheduleIssue {
    INVALID_ANCHOR, INVALID_RULE, INVALID_CALENDAR_FIELDS, INVALID_INTERVAL,
    INVALID_WEEKDAYS, INVALID_QUIET_HOURS, NO_ALLOWED_HOURLY_SLOT
}

internal fun ReminderEntity.scheduleIssue(): ScheduleIssue? {
    if (kind !in setOf("scheduled", "inbox")) return ScheduleIssue.INVALID_RULE
    if (scheduleEpoch != null && runCatching { java.util.UUID.fromString(scheduleEpoch).toString() }.getOrNull() != scheduleEpoch) return ScheduleIssue.INVALID_RULE
    if (isInbox) return if (dueLocal == null && inboxRank != null && scheduleEpoch != null &&
        repeat == "once" && active && explicitlyActive && repeatDay == null && repeatMonth == null &&
        hourInterval == null && lastHandledLocal == null && repeatWeekdays == null &&
        quietStartHour == null && quietEndHour == null) null else ScheduleIssue.INVALID_ANCHOR
    if (inboxRank != null) return ScheduleIssue.INVALID_RULE
    val anchor = ReminderDates.parseStorage(dueLocal) ?: return ScheduleIssue.INVALID_ANCHOR
    val rule = RepeatRule.entries.firstOrNull { it.key == repeat } ?: return ScheduleIssue.INVALID_RULE
    if ((repeatDay != null && repeatDay !in 1..31) || (repeatMonth != null && repeatMonth !in 1..12)) {
        return ScheduleIssue.INVALID_CALENDAR_FIELDS
    }
    if (!ReminderRecurrence.validCalendarAnchor(anchor, rule, repeatDay, repeatMonth))
        return ScheduleIssue.INVALID_CALENDAR_FIELDS
    val validWeekdays = if (rule == RepeatRule.CUSTOM_WEEKDAYS) {
        repeatWeekdays != null && ReminderScheduleFilter.validWeekdays(repeatWeekdays)
    } else repeatWeekdays == null
    if (!validWeekdays) return ScheduleIssue.INVALID_WEEKDAYS
    if (rule == RepeatRule.HOURLY && hourInterval !in 1..24) return ScheduleIssue.INVALID_INTERVAL
    if (quietStartHour == null && quietEndHour == null) return null
    if (rule != RepeatRule.HOURLY || quietStartHour == null || quietEndHour == null ||
        !ReminderScheduleFilter.validQuietHours(quietStartHour, quietEndHour)
    ) return ScheduleIssue.INVALID_QUIET_HOURS
    return if (ReminderScheduleFilter.hasAllowedHourlySlot(anchor, requireNotNull(hourInterval), quietStartHour, quietEndHour)) {
        null
    } else ScheduleIssue.NO_ALLOWED_HOURLY_SLOT
}

internal fun ReminderEntity.hasSameSchedule(other: ReminderEntity): Boolean =
    kind == other.kind && scheduleEpoch == other.scheduleEpoch && dueLocal == other.dueLocal && repeat == other.repeat && hourInterval == other.hourInterval &&
        repeatDay == other.repeatDay && repeatMonth == other.repeatMonth &&
        repeatWeekdays == other.repeatWeekdays && quietStartHour == other.quietStartHour &&
        quietEndHour == other.quietEndHour

internal fun ReminderEntity.pendingOccurrences(now: ZonedDateTime): SurroundingOccurrences {
    if (!isScheduled) return SurroundingOccurrences(null, null)
    val anchor = ReminderDates.parseStorage(dueLocal) ?: return SurroundingOccurrences(null, null)
    val range = ReminderRecurrence.around(
        anchor, RepeatRule.fromKey(repeat), hourInterval, now,
        repeatWeekdays, quietStartHour, quietEndHour,
        lastHandledLocal?.let(ReminderDates::parseStorage),
        repeatDay, repeatMonth
    )
    return range.copy(latestDue = range.latestDue?.takeIf { ReminderRecurrence.isUnseen(lastHandledLocal, it) })
}
