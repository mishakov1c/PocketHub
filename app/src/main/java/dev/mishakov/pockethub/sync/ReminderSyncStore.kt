package dev.mishakov.pockethub.sync

import androidx.room.withTransaction
import dev.mishakov.pockethub.data.ReminderDatabase
import dev.mishakov.pockethub.data.ReminderEntity
import dev.mishakov.pockethub.data.ReminderRepository
import dev.mishakov.pockethub.data.hasSameSchedule
import dev.mishakov.pockethub.data.isScheduledSlot
import dev.mishakov.pockethub.model.OccurrenceState
import kotlinx.coroutines.sync.withLock

internal class ReminderSyncStore(private val database: ReminderDatabase) {
    private val journal = SyncJournal(database)
    private val reminders = database.reminderDao()
    private val occurrences = database.occurrenceDao()

    suspend fun bootstrap() = ReminderRepository.mutationLock.withLock {
        database.withTransaction {
            for (item in reminders.getAllForBackup()) {
                if (database.syncDao().record(ReminderSyncCollections.REMINDERS, item.id) == null) {
                    journal.recordLocal(ReminderSyncCollections.REMINDERS, item.id) {
                        ReminderSyncCodec.encode(item)
                    }
                }
            }
            for (item in occurrences.getAll()) {
                if (database.syncDao().record(ReminderSyncCollections.OCCURRENCES, item.id) == null) {
                    journal.recordLocal(ReminderSyncCollections.OCCURRENCES, item.id) {
                        ReminderOccurrenceCodec.encode(item)
                    }
                }
            }
        }
    }

    suspend fun applyRemote(change: SyncChange): ChangeRelation =
        ReminderRepository.mutationLock.withLock {
            journal.applyRemote(ReminderSyncCollections.REMINDERS, change) { payload ->
                if (payload == null) {
                    // A tombstone also invalidates every single occurrence action.
                    tombstoneOccurrences(change.recordId, keepValidFor = null)
                    reminders.delete(change.recordId)
                } else {
                    val incoming = ReminderSyncCodec.decode(change.recordId, payload)
                    val current = reminders.getById(change.recordId)
                    // Exceptions refer to concrete slots of one schedule. A remote
                    // schedule change drops only slots that no longer exist.
                    if (current != null && !current.hasSameSchedule(incoming)) {
                        tombstoneOccurrences(change.recordId, keepValidFor = incoming)
                    }
                    val handled = current?.takeIf { it.hasSameSchedule(incoming) }?.lastHandledLocal
                    // A reopened once-only occurrence stays deliverable after a
                    // remote title/enable edit; only its schedule can clear it.
                    val hasPendingOccurrence = occurrences.getForSeries(change.recordId)
                        .any { it.stateValue()?.isDeliverable == true }
                    reminders.save(incoming.copy(
                        active = incoming.explicitlyActive &&
                            !(incoming.repeat == "once" && handled != null && !hasPendingOccurrence),
                        lastHandledLocal = handled
                    ))
                }
            }
        }

    /**
     * Applies one occurrence action without enqueueing an echo. A stale change
     * for a deleted series or a slot outside the current schedule is rejected
     * before the journal revision or clock advances.
     */
    suspend fun applyOccurrenceRemote(change: SyncChange): ChangeRelation =
        ReminderRepository.mutationLock.withLock {
            journal.applyRemote(ReminderSyncCollections.OCCURRENCES, change) { payload ->
                if (payload == null) {
                    occurrences.delete(change.recordId)
                } else {
                    val incoming = ReminderOccurrenceCodec.decode(change.recordId, payload)
                    val series = reminders.getById(incoming.seriesId)
                        ?: throw IllegalArgumentException("Unknown reminder series")
                    val slot = requireNotNull(incoming.originalDateTime())
                    require(series.isScheduledSlot(slot)) {
                        "Occurrence does not belong to the current schedule"
                    }
                    val previous = occurrences.getById(change.recordId)
                    val keepDelivered = if (previous != null &&
                        previous.effectiveLocal == incoming.effectiveLocal &&
                        incoming.stateValue()?.isDeliverable == true
                    ) previous.deliveredLocal else null
                    occurrences.save(incoming.copy(deliveredLocal = keepDelivered))
                    if (incoming.stateValue() == OccurrenceState.SKIPPED &&
                        series.repeat == "once"
                    ) {
                        reminders.closeOnce(series.id, incoming.originalSlot)
                    } else if (incoming.stateValue()?.isDeliverable == true && series.repeat == "once") {
                        reminders.reopenOnce(series.id)
                    }
                }
            }
        }

    /** The series id affected by a change, used to cancel obsolete notifications. */
    suspend fun affectedSeriesId(change: SyncChange, occurrenceCollection: Boolean): String? {
        if (!occurrenceCollection) return change.recordId
        val payload = change.payload
        if (payload != null) {
            return runCatching {
                ReminderOccurrenceCodec.decode(change.recordId, payload).seriesId
            }.getOrNull()
        }
        return occurrences.getById(change.recordId)?.seriesId
    }

    private suspend fun tombstoneOccurrences(seriesId: String, keepValidFor: ReminderEntity?) {
        for (row in occurrences.getForSeries(seriesId)) {
            val slot = row.originalDateTime()
            if (keepValidFor != null && slot != null && keepValidFor.isScheduledSlot(slot)) continue
            journal.recordLocal(ReminderSyncCollections.OCCURRENCES, row.id) {
                occurrences.delete(row.id)
                null
            }
        }
    }
}
