package dev.mishakov.pockethub.data

import dev.mishakov.pockethub.model.OccurrenceState
import dev.mishakov.pockethub.sync.ReminderOccurrenceCodec
import dev.mishakov.pockethub.sync.SyncConflictCodec
import dev.mishakov.pockethub.sync.SyncDao
import java.time.LocalDateTime

internal class ReminderChangeBlocked(val reason: String) : IllegalStateException(reason)

internal const val COMPLETED_PROTECTION =
    "Чтобы сохранить историю выполнения, нельзя включить это напоминание или изменить его расписание. Создайте новое."
internal const val HISTORY_PROTECTION =
    "Удаление недоступно. У этого напоминания есть история срабатываний, которую нельзя сохранить при удалении."
internal const val CONFLICT_PROTECTION =
    "Сначала разрешите конфликт синхронизации этого напоминания."

internal suspend fun SyncDao.hasReminderConflict(id: String): Boolean =
    seriesConflicts().any { it.recordId == id } || conflicts().any { row ->
        val snapshot = SyncConflictCodec.decode(row.recordId, row.payload.orEmpty())
        ReminderOccurrenceCodec.decode(row.recordId, snapshot.localPayload).seriesId == id
    }

internal fun ReminderEntity.hasCompletedSlot(rows: List<ReminderOccurrenceEntity>): Boolean =
    repeat == "once" && rows.any {
        it.seriesId == id && it.originalSlot == dueLocal && it.stateValue() == OccurrenceState.COMPLETED
    }

// Future changes are cancelled with the schedule. Never erase a delivered,
// closed or past slot, even if the user moved it into the future.
internal fun hasReminderHistory(
    item: ReminderEntity?, rows: List<ReminderOccurrenceEntity>, now: LocalDateTime = LocalDateTime.now()
): Boolean = item?.lastHandledLocal != null || rows.any { row ->
    row.deliveredLocal != null || row.stateValue()?.isDeliverable != true ||
        row.originalDateTime()?.isAfter(now) != true || row.effectiveDateTime()?.isAfter(now) != true
}
