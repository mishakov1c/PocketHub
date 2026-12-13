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
                val remoteByRecord = occurrenceChanges.associateBy { it.recordId }
                for (change in occurrenceChanges) {
                    val edit = pending[change.recordId]
                    if (edit?.payload != null && change.payload != null) {
                        if (edit.deviceId != change.revision.deviceId) {
                            val base = dao.record(ReminderSyncCollections.LOCAL_OCCURRENCE_BASE, change.recordId)
                            val known = base?.deviceId == change.revision.deviceId && base.counter == change.revision.counter
                            val same = sameDeliverableAction(edit.payload, change.payload, change.recordId)
                            if (!known && !same) {
                                conflicts.add(change.recordId)
                                continue
                            }
                        }
                    } else if (edit == null && change.payload != null) {
                        // Both devices acted from the same observed state: equal
                        // logical counters with different device ids. The local
                        // action was already uploaded, so only this tie check
                        // prevents a silent last-writer-wins overwrite.
                        val record = dao.record(ReminderSyncCollections.OCCURRENCES, change.recordId)
                        if (record?.payload != null && record.deviceId == clock.deviceId &&
                            change.revision.deviceId != clock.deviceId &&
                            record.counter == change.revision.counter &&
                            !sameDeliverableAction(record.payload, change.payload, change.recordId)
                        ) {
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
                reconcileConflictsLocked(dao, conflicts, pending, remoteByRecord)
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

    /**
     * Keeps the persistent conflict list in sync with one full inventory pass.
     * A row is refreshed when either side changed and removed as soon as the
     * records converge or the local action is gone.
     */
    private suspend fun reconcileConflictsLocked(
        dao: SyncDao,
        conflicts: Set<String>,
        pending: Map<String, SyncOutboxEntity>,
        remote: Map<String, SyncChange>
    ) {
        val existing = dao.conflicts().associateBy { it.recordId }
        val detected = mutableSetOf<String>()
        for (id in conflicts) {
            val edit = pending[id]
            val record = if (edit == null) dao.record(ReminderSyncCollections.OCCURRENCES, id) else null
            val localPayload = edit?.payload ?: record?.payload ?: continue
            val localCounter = edit?.counter ?: record?.counter ?: continue
            val localDevice = edit?.deviceId ?: record?.deviceId ?: continue
            val change = remote[id] ?: continue
            val previous = existing[id]?.payload?.let { raw ->
                runCatching { SyncConflictCodec.decode(id, raw) }.getOrNull()
            }
            val unchanged = previous != null &&
                previous.localPayload == localPayload &&
                previous.localCounter == localCounter &&
                previous.localDevice == localDevice &&
                previous.remotePayload == change.payload &&
                previous.remoteCounter == change.revision.counter &&
                previous.remoteDevice == change.revision.deviceId
            val snapshot = SyncConflictSnapshot(
                recordId = id,
                localPayload = localPayload,
                localCounter = localCounter,
                localDevice = localDevice,
                remotePayload = change.payload,
                remoteCounter = change.revision.counter,
                remoteDevice = change.revision.deviceId,
                detectedAt = if (unchanged) previous!!.detectedAt else System.currentTimeMillis()
            )
            dao.saveRecord(
                SyncRecordEntity(
                    collection = ReminderSyncCollections.LOCAL_CONFLICT,
                    recordId = id,
                    counter = snapshot.remoteCounter,
                    deviceId = snapshot.remoteDevice,
                    payload = SyncConflictCodec.encode(snapshot),
                    schemaVersion = 1
                )
            )
            detected.add(id)
        }
        for (id in existing.keys) {
            if (id !in detected) dao.deleteRecord(ReminderSyncCollections.LOCAL_CONFLICT, id)
        }
    }

    /**
     * Applies a user decision only if both sides still match what the user saw.
     * "Keep mine" re-records the local action as a newer revision based on the
     * remote one; "accept cloud" drops the local action and applies the cloud one.
     * Nothing is deleted except the superseded local action.
     */
    suspend fun resolveOccurrenceConflict(
        inventory: Map<SyncRevision, SyncEnvelope>,
        recordId: String,
        keepLocal: Boolean,
        expected: SyncConflictExpectation
    ): ConflictOutcome = ReminderRepository.mutationLock.withLock {
        database.withTransaction {
            val dao = database.syncDao()
            val stored = dao.record(ReminderSyncCollections.LOCAL_CONFLICT, recordId)
                ?.payload
                ?.let { raw -> runCatching { SyncConflictCodec.decode(recordId, raw) }.getOrNull() }
                ?: return@withTransaction ConflictOutcome.MISSING
            val remote = latestOccurrence(inventory, recordId)?.change
                ?: return@withTransaction ConflictOutcome.STALE
            val pendingRow = dao.pending(Int.MAX_VALUE)
                .filter { it.collection == ReminderSyncCollections.OCCURRENCES && it.recordId == recordId }
                .maxWithOrNull(compareBy({ it.counter }, { it.deviceId }))
            val localRecord = if (pendingRow == null) dao.record(ReminderSyncCollections.OCCURRENCES, recordId) else null
            val localPayload = pendingRow?.payload ?: localRecord?.payload
                ?: return@withTransaction ConflictOutcome.STALE
            val localCounter = pendingRow?.counter ?: localRecord?.counter
                ?: return@withTransaction ConflictOutcome.STALE
            val localDevice = pendingRow?.deviceId ?: localRecord?.deviceId
                ?: return@withTransaction ConflictOutcome.STALE
            if (stored.expectation != expected ||
                localPayload != stored.localPayload ||
                localCounter != stored.localCounter ||
                localDevice != stored.localDevice ||
                remote.payload != stored.remotePayload ||
                remote.revision.counter != stored.remoteCounter ||
                remote.revision.deviceId != stored.remoteDevice
            ) return@withTransaction ConflictOutcome.STALE
            if (keepLocal) {
                val decoded = ReminderOccurrenceCodec.decode(recordId, stored.localPayload)
                val series = reminders.getById(decoded.seriesId)
                val slot = decoded.originalDateTime()
                // Keeping an action for a slot that no longer exists would be
                // retired again by every other device; the cloud side is the
                // only consistent choice there.
                if (series == null || slot == null || !series.isScheduledSlot(slot)) {
                    return@withTransaction ConflictOutcome.UNSUPPORTED
                }
                val entity = decoded.copy(
                    deliveredLocal = occurrences.getById(recordId)?.deliveredLocal
                )
                dao.deleteOutbox(ReminderSyncCollections.OCCURRENCES, recordId)
                journal.recordLocal(ReminderSyncCollections.OCCURRENCES, recordId) {
                    occurrences.save(entity)
                    ReminderOccurrenceCodec.encode(entity)
                }
                dao.saveRecord(
                    SyncRecordEntity(
                        collection = ReminderSyncCollections.LOCAL_OCCURRENCE_BASE,
                        recordId = recordId,
                        counter = stored.remoteCounter,
                        deviceId = stored.remoteDevice,
                        payload = null,
                        schemaVersion = 1
                    )
                )
            } else {
                dao.deleteOutbox(ReminderSyncCollections.OCCURRENCES, recordId)
                dao.deleteRecord(ReminderSyncCollections.OCCURRENCES, recordId)
                applyOccurrenceRemoteLocked(remote, retireInvalidSlot = true)
            }
            dao.deleteRecord(ReminderSyncCollections.LOCAL_CONFLICT, recordId)
            ConflictOutcome.RESOLVED
        }
    }

    private fun sameDeliverableAction(localPayload: String, remotePayload: String, recordId: String): Boolean {
        val local = ReminderOccurrenceCodec.decode(recordId, localPayload)
        val remote = ReminderOccurrenceCodec.decode(recordId, remotePayload)
        return local == remote || (local.stateValue()?.isDeliverable == true &&
            remote.stateValue()?.isDeliverable == true && local.effectiveLocal == remote.effectiveLocal)
    }

    private fun latestOccurrence(
        inventory: Map<SyncRevision, SyncEnvelope>,
        recordId: String
    ): SyncEnvelope? = inventory.values
        .filter { it.collection == ReminderSyncCollections.OCCURRENCES && it.change.recordId == recordId }
        .maxWithOrNull(compareBy({ it.revision.counter }, { it.revision.deviceId }))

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
