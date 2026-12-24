package dev.mishakov.pockethub.data

import dev.mishakov.pockethub.sync.ReminderOccurrenceCodec
import dev.mishakov.pockethub.sync.SyncConflictCodec
import dev.mishakov.pockethub.sync.SyncDao

internal class ReminderChangeBlocked(val reason: String) : IllegalStateException(reason)

internal const val NEW_DEADLINE_REQUIRED = "Для включения укажите новый срок"
internal const val CONFLICT_PROTECTION =
    "Сначала разрешите конфликт синхронизации этого напоминания."

internal suspend fun SyncDao.hasReminderConflict(id: String): Boolean =
    seriesConflicts().any { it.recordId == id } || conflicts().any { row ->
        val snapshot = SyncConflictCodec.decode(row.recordId, row.payload.orEmpty())
        ReminderOccurrenceCodec.decode(row.recordId, snapshot.localPayload).seriesId == id
    }

internal fun ReminderEntity.hasClosedSlot(rows: List<ReminderOccurrenceEntity>): Boolean =
    isScheduled && repeat == "once" && rows.any {
        it.seriesId == id && it.scheduleEpoch == scheduleEpoch && it.originalSlot == dueLocal && it.stateValue()?.isDeliverable == false
    }

internal fun ReminderEntity.hasFutureException(rows: List<ReminderOccurrenceEntity>, now: java.time.LocalDateTime) =
    rows.any { it.seriesId == id && it.scheduleEpoch == scheduleEpoch && it.originalSlot == dueLocal && it.stateValue()?.isDeliverable == true &&
        it.effectiveDateTime()?.isAfter(now) == true && it.deliveredLocal == null }

/** An exception replaces the original deadline, including a move to an earlier day. */
internal fun ReminderEntity.requiresFreshDeadline(
    rows: List<ReminderOccurrenceEntity>, now: java.time.LocalDateTime
): Boolean {
    if (!isScheduled || repeat != "once" || explicitlyActive) return false
    if (rows.any { it.seriesId == id && it.scheduleEpoch == scheduleEpoch && it.originalSlot == dueLocal }) return !hasFutureException(rows, now)
    return lastHandledLocal != null || dev.mishakov.pockethub.model.ReminderDates.parseStorage(dueLocal)?.isAfter(now) != true
}
