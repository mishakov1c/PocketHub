package dev.mishakov.pockethub.data

import dev.mishakov.pockethub.sync.ReminderOccurrenceCodec
import dev.mishakov.pockethub.sync.SyncConflictCodec
import dev.mishakov.pockethub.sync.SyncDao

internal class ReminderChangeBlocked(val reason: String) : IllegalStateException(reason)

internal const val NEW_DEADLINE_REQUIRED = "Выберите новый срок в будущем, чтобы снова включить напоминание."
internal const val CONFLICT_PROTECTION =
    "Сначала разрешите конфликт синхронизации этого напоминания."

internal suspend fun SyncDao.hasReminderConflict(id: String): Boolean =
    seriesConflicts().any { it.recordId == id } || conflicts().any { row ->
        val snapshot = SyncConflictCodec.decode(row.recordId, row.payload.orEmpty())
        ReminderOccurrenceCodec.decode(row.recordId, snapshot.localPayload).seriesId == id
    }

internal fun ReminderEntity.hasClosedSlot(rows: List<ReminderOccurrenceEntity>): Boolean =
    repeat == "once" && rows.any {
        it.seriesId == id && it.originalSlot == dueLocal && it.stateValue()?.isDeliverable == false
    }
