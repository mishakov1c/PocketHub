package dev.mishakov.pockethub.sync

import androidx.room.withTransaction
import dev.mishakov.pockethub.data.ReminderDatabase
import dev.mishakov.pockethub.data.ReminderEntity
import dev.mishakov.pockethub.data.ReminderRepository
import dev.mishakov.pockethub.data.hasSameSchedule
import dev.mishakov.pockethub.data.isScheduledSlot
import dev.mishakov.pockethub.model.OccurrenceState
import kotlinx.coroutines.sync.withLock

internal data class SyncAppliedBatch(
    val count: Int,
    val affectedSeries: Set<String>,
    val unknownSeries: Boolean,
    val conflicts: Set<String> = emptySet()
)

internal class ReminderSyncStore(private val database: ReminderDatabase) {
    private val journal = SyncJournal(database)
    private val reminders = database.reminderDao()
    private val occurrences = database.occurrenceDao()

    suspend fun bootstrap() = ReminderRepository.mutationLock.withLock {
        database.withTransaction { bootstrapLocked() }
    }

    private suspend fun bootstrapLocked() {
        for (item in reminders.getAllForBackup()) {
            if (database.syncDao().record(ReminderSyncCollections.REMINDERS, item.id) == null) {
                journal.recordLocal(ReminderSyncCollections.REMINDERS, item.id, stampFields = true) {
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

    suspend fun firstSyncState(): FirstSyncState = ReminderRepository.mutationLock.withLock {
        database.withTransaction { firstSyncStateLocked() }
    }

    private suspend fun firstSyncStateLocked() = FirstSyncState(
        reminders.getAllForBackup().associate { it.id to ReminderSyncCodec.encode(it) },
        occurrences.getAll().associate { it.id to ReminderOccurrenceCodec.encode(it) },
        database.syncDao().records(),
        database.syncDao().pending(Int.MAX_VALUE)
    )

    /** A complete incoming batch, including legacy bootstrap, commits as one unit. */
    suspend fun applyBatch(
        reminderChanges: List<SyncChange>,
        occurrenceChanges: List<SyncChange>,
        expectedFirstSyncState: FirstSyncState? = null,
        inventory: Map<SyncRevision, SyncEnvelope>? = null,
        spaceId: String? = null
    ): SyncAppliedBatch =
        ReminderRepository.mutationLock.withLock {
            database.withTransaction {
                val dao = database.syncDao()
                val bound = dao.connection()
                if (spaceId == null || expectedFirstSyncState != null) {
                    require(bound == null) { "Database already bound to a cloud space" }
                } else {
                    require(bound?.spaceId == spaceId) { "Database not bound to this cloud space" }
                }
                if (expectedFirstSyncState != null) {
                    require(firstSyncStateLocked() == expectedFirstSyncState) { "Local data changed; preview again" }
                }
                if (inventory != null) {
                    require(knownHistoryConflicts(dao.records(), dao.pending(Int.MAX_VALUE), inventory).isEmpty()) {
                        "Cloud history is incomplete or does not match the local journal"
                    }
                }
                bootstrapLocked()
                var applied = 0
                val affected = mutableSetOf<String>()
                var unknown = false
                val observed = (reminderChanges + occurrenceChanges).maxOfOrNull { it.revision.counter } ?: 0
                val clock = dao.clock() ?: SyncClockEntity(deviceId = java.util.UUID.randomUUID().toString(), counter = 0)
                dao.saveClock(clock.copy(counter = maxOf(clock.counter, observed)))
                for ((id, changes) in reminderChanges.groupBy { it.recordId }) {
                    val current = dao.record(ReminderSyncCollections.REMINDERS, id)?.let {
                        SyncChange(it.recordId, SyncRevision(it.counter, it.deviceId), it.payload, it.schemaVersion)
                    }
                    val selection = SeriesFieldMerge.merge(changes + listOfNotNull(current))
                    val change = selection.change
                    if (selection.derived) {
                        journal.recordLocal(ReminderSyncCollections.REMINDERS, id) {
                            applySeriesPayload(change, change.payload)
                            change.payload
                        }
                        applied++
                        affected.add(id)
                    } else if (applyRemoteLocked(change) == ChangeRelation.NEWER) {
                        applied++
                        affected.add(id)
                    }
                }
                val conflicts = mutableSetOf<String>()
                val pending = dao.pending(Int.MAX_VALUE)
                    .filter { it.collection == ReminderSyncCollections.OCCURRENCES }
                    .associateBy { it.recordId }
                for (change in occurrenceChanges) {
                    val edit = pending[change.recordId]
                    if (edit?.payload != null && change.payload != null &&
                        edit.deviceId != change.revision.deviceId
                    ) {
                        val base = dao.record("local_occurrence_base", change.recordId)
                        val known = base?.deviceId == change.revision.deviceId && base.counter == change.revision.counter
                        val local = ReminderOccurrenceCodec.decode(change.recordId, edit.payload)
                        val remote = ReminderOccurrenceCodec.decode(change.recordId, change.payload)
                        val same = local == remote || (local.stateValue()?.isDeliverable == true &&
                            remote.stateValue()?.isDeliverable == true && local.effectiveLocal == remote.effectiveLocal)
                        if (!known && !same) {
                            conflicts.add(change.recordId)
                            continue
                        }
                    }
                    val series = affectedSeriesId(change, occurrenceCollection = true)
                    if (applyOccurrenceRemoteLocked(change, retireInvalidSlot = true) == ChangeRelation.NEWER) {
                        applied++
                        if (series == null) unknown = true else affected.add(series)
                    }
                }
                if (spaceId != null && expectedFirstSyncState != null) {
                    dao.bindConnection(SyncConnectionEntity(spaceId = spaceId))
                }
                SyncAppliedBatch(applied, affected.toSet(), unknown, conflicts)
            }
        }

    suspend fun applyRemote(change: SyncChange): ChangeRelation =
        ReminderRepository.mutationLock.withLock { applyRemoteLocked(change) }

    private suspend fun applyRemoteLocked(change: SyncChange): ChangeRelation =
        journal.applyRemote(ReminderSyncCollections.REMINDERS, change) { payload ->
            applySeriesPayload(change, payload)
        }

    private suspend fun applySeriesPayload(change: SyncChange, payload: String?) {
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

    /**
     * Applies one occurrence action without enqueueing an echo. A stale change
     * for a deleted series or a slot outside the current schedule is rejected
     * before the journal revision or clock advances, unless a transport
     * snapshot explicitly requests retirement against a known parent.
     */
    suspend fun applyOccurrenceRemote(
        change: SyncChange,
        retireInvalidSlot: Boolean = false
    ): ChangeRelation = ReminderRepository.mutationLock.withLock {
        applyOccurrenceRemoteLocked(change, retireInvalidSlot)
    }

    private suspend fun applyOccurrenceRemoteLocked(
        change: SyncChange,
        retireInvalidSlot: Boolean
    ): ChangeRelation = database.withTransaction {
        var retire = false
        val relation = journal.applyRemote(ReminderSyncCollections.OCCURRENCES, change) { payload ->
            if (payload == null) {
                occurrences.delete(change.recordId)
            } else {
                val incoming = ReminderOccurrenceCodec.decode(change.recordId, payload)
                val series = reminders.getById(incoming.seriesId)
                val slot = requireNotNull(incoming.originalDateTime())
                if (series == null || !series.isScheduledSlot(slot)) {
                    // In a full transport snapshot the current series schedule
                    // is authoritative. A concurrent action on a removed slot
                    // must be retired permanently, not replayed if it returns.
                    val parent = database.syncDao().record(
                        ReminderSyncCollections.REMINDERS, incoming.seriesId
                    )
                    require(retireInvalidSlot && parent != null) {
                        if (series == null) "Unknown reminder series"
                        else "Occurrence does not belong to the current schedule"
                    }
                    occurrences.delete(change.recordId)
                    retire = true
                    return@applyRemote
                }
                val previous = occurrences.getById(change.recordId)
                // Reopening an elapsed task puts it back on the agenda without
                // firing a second notification for a time that has passed.
                val undo = previous?.stateValue()?.isDeliverable == false &&
                    incoming.stateValue() == OccurrenceState.MOVED &&
                    incoming.effectiveDateTime()?.isAfter(java.time.LocalDateTime.now()) == false
                val keepDelivered = if (undo) incoming.effectiveLocal else if (previous != null &&
                    previous.effectiveLocal == incoming.effectiveLocal &&
                    incoming.stateValue()?.isDeliverable == true
                ) previous.deliveredLocal else null
                occurrences.save(incoming.copy(deliveredLocal = keepDelivered))
                if (incoming.stateValue()?.isDeliverable == false &&
                    series.repeat == "once"
                ) {
                    reminders.closeOnce(series.id, incoming.originalSlot)
                } else if (incoming.stateValue()?.isDeliverable == true && series.repeat == "once") {
                    reminders.reopenOnce(series.id)
                }
            }
        }
        if (retire) {
            // Observe the remote revision before allocating a durable
            // tombstone. Both operations commit in the same transaction.
            journal.recordLocal(ReminderSyncCollections.OCCURRENCES, change.recordId) { null }
        }
        relation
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
