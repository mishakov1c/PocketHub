package dev.mishakov.pockethub.sync

import androidx.room.withTransaction
import dev.mishakov.pockethub.data.ReminderDatabase
import dev.mishakov.pockethub.data.ReminderEntity
import dev.mishakov.pockethub.data.ReminderRepository
import dev.mishakov.pockethub.data.hasSameSchedule
import dev.mishakov.pockethub.data.isScheduledSlot
import dev.mishakov.pockethub.model.OccurrenceState
import dev.mishakov.pockethub.model.ReminderDates
import java.time.LocalDateTime
import kotlinx.coroutines.sync.withLock

internal data class SyncAppliedBatch(
    val count: Int,
    val affectedSeries: Set<String>,
    val unknownSeries: Boolean,
    val conflicts: Set<String> = emptySet(),
    val heldChildren: Set<String> = emptySet()
)

// Only changes visible before the merge transaction commits are eligible for this pass.
internal data class ReviewedBatch(val applied: SyncAppliedBatch, val throughCounter: Long)

internal class ReminderSyncStore(
    private val database: ReminderDatabase,
    private val snapshots: SnapshotSession? = null
) {
    private val journal = SyncJournal(database)
    private val reminders = database.reminderDao()
    private val occurrences = database.occurrenceDao()

    suspend fun bootstrap() = ReminderRepository.mutationLock.withLock {
        database.withTransaction { bootstrapLocked() }
    }

    private suspend fun bootstrapLocked() {
        val allReminders = reminders.getAllForBackup()
        val localOnly = allReminders.filter { it.syncLocalOnly }.mapTo(mutableSetOf()) { it.id }
        for (item in allReminders) {
            if (item.id in localOnly) continue
            if (database.syncDao().record(ReminderSyncCollections.REMINDERS, item.id) == null) {
                journal.recordLocal(ReminderSyncCollections.REMINDERS, item.id, stampFields = true) {
                    ReminderSyncCodec.encode(item)
                }
            }
        }
        for (item in occurrences.getAll()) {
            if (item.seriesId in localOnly) continue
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

    private suspend fun firstSyncStateLocked(): FirstSyncState {
        val all = reminders.getAllForBackup()
        val queue = database.syncDao().pending(Int.MAX_VALUE)
        return FirstSyncState(
            all.associate { it.id to ReminderSyncCodec.encode(it) },
            occurrences.getAll().associate { it.id to ReminderOccurrenceCodec.encode(it) },
            database.syncDao().records(),
            queue,
            all.filter { it.syncLocalOnly }.mapTo(mutableSetOf()) { it.id },
            database.syncDao().reviewDeletions(emptyMap(), queue)
        )
    }

    /** A complete incoming batch, including legacy bootstrap, commits as one unit. */
    suspend fun applyBatch(
        reminderChanges: List<SyncChange>,
        occurrenceChanges: List<SyncChange>,
        expectedFirstSyncState: FirstSyncState? = null,
        inventory: Map<SyncRevision, SyncEnvelope>? = null,
        spaceId: String? = null
    ): ReviewedBatch =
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
                    require(knownHistoryConflicts(dao.records(), dao.pending(Int.MAX_VALUE), inventory, snapshots).isEmpty()) {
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
                val queue = dao.pending(Int.MAX_VALUE)
                val review = dao.reviewDeletions(inventory.orEmpty(), queue, snapshots != null)
                val pendingSeries = queue
                    .filter { it.collection == ReminderSyncCollections.REMINDERS }
                    .mapTo(mutableSetOf()) { it.recordId }
                val conflicts = (review.series + review.actions).toMutableSet()
                for ((id, changes) in reminderChanges.groupBy { it.recordId }) {
                    if (id in review.series && changes.none { it.schemaVersion == 2 } && dao.record(ReminderSyncCollections.REMINDERS, id)?.schemaVersion != 2) {
                        val remote = SeriesFieldMerge.merge(changes).change
                        val local = dao.record(ReminderSyncCollections.REMINDERS, id)
                        if (remote.payload != null && local != null && local.payload == null) {
                            saveSeriesConflict(SeriesConflictSnapshot(
                                id, SeriesConflictCodec.QUEUED_DELETE, null, remote.payload,
                                remote.revision.counter, remote.revision.deviceId, local.counter, local.deviceId,
                                System.currentTimeMillis()
                            ))
                        } else dao.deleteRecord(ReminderSyncCollections.LOCAL_SERIES_CONFLICT, id)
                        continue
                    }
                    val localSeries = reminders.getById(id)
                    // A series kept here after rejecting a remote deletion never
                    // syncs again; apply nothing and report nothing.
                    if (localSeries?.syncLocalOnly == true) continue
                    val current = dao.record(ReminderSyncCollections.REMINDERS, id)?.let {
                        SyncChange(it.recordId, SyncRevision(it.counter, it.deviceId), it.payload, it.schemaVersion)
                    }
                    val competing = current?.let { snapshots?.competing(it, changes, id in pendingSeries) }
                    val selection = if (competing != null) SeriesFieldMerge.Selection(competing.first, false)
                        else SeriesFieldMerge.merge(changes + listOfNotNull(current))
                    val change = selection.change
                    // An empty outbox and a higher remote clock do not prove
                    // that the deleting peer saw our last edit. A lone initial
                    // creation followed by a later deletion remains unambiguous.
                    val concurrentEdit = change.isDeletion && current?.payload != null &&
                        current.revision.deviceId == clock.deviceId &&
                        (current.revision.counter >= change.revision.counter ||
                            changes.any { !it.isDeletion && it.revision != current.revision })
                    val pendingChild = change.isDeletion && queue.any { row ->
                        row.collection == ReminderSyncCollections.OCCURRENCES && row.payload != null &&
                            ReminderOccurrenceCodec.decode(row.recordId, row.payload).seriesId == id
                    }
                    val modernDeletion = change.isDeletion && (change.schemaVersion == 2 || current?.schemaVersion == 2 || changes.any { it.schemaVersion == 2 })
                    if (modernDeletion) {
                        dao.deleteOutbox(ReminderSyncCollections.REMINDERS, id)
                        conflicts.remove(id)
                    }
                    val conflict = if (modernDeletion) null else if (competing != null && localSeries != null) {
                        val peer = competing.first
                        SeriesConflictSnapshot(id, SeriesConflictCodec.FIELDS, ReminderSyncCodec.encode(localSeries),
                            peer.payload, peer.revision.counter, peer.revision.deviceId, current.revision.counter,
                            current.revision.deviceId, System.currentTimeMillis(), childDigest(id))
                    } else detectSeriesConflict(change, localSeries, current, id in pendingSeries || concurrentEdit || pendingChild)
                    if (conflict != null) {
                        // The merged payload may carry the revision of an unsent local edit.
                        val cloudWinner = competing?.first?.revision ?: SeriesFieldMerge.winner(changes).revision
                        saveSeriesConflict(conflict.copy(
                            remoteCounter = cloudWinner.counter, remoteDevice = cloudWinner.deviceId
                        ))
                        conflicts.add(id)
                        continue
                    }
                    dao.deleteRecord(ReminderSyncCollections.LOCAL_SERIES_CONFLICT, id)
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
                snapshots?.retireVerifiedLegacyQueue(conflicts)
                val pending = dao.pending(Int.MAX_VALUE)
                    .filter { it.collection == ReminderSyncCollections.OCCURRENCES }
                    .associateBy { it.recordId }
                val remoteByRecord = occurrenceChanges.associateBy { it.recordId }
                for (change in occurrenceChanges) {
                    if (change.recordId in review.actions || review.parents[change.recordId] in review.series) continue
                    // A series kept only on this device ignores every remote
                    // action and retirement for its slots.
                    val seriesId = affectedSeriesId(change, occurrenceCollection = true)
                    if (seriesId != null && reminders.getById(seriesId)?.syncLocalOnly == true) continue
                    if (seriesId != null && seriesId in conflicts) continue
                    val parent = seriesId?.let { reminders.getById(it) }
                    val generation = change.payload?.let { ReminderOccurrenceCodec.decode(change.recordId, it) }
                    if (snapshots != null && parent != null && generation != null &&
                        (parent.kind != "scheduled" || parent.scheduleEpoch != generation.scheduleEpoch)) {
                        // A verified newer generation invalidates old actions,
                        // including a stale action arriving after conversion.
                        if (applyOccurrenceRemoteLocked(change, retireInvalidSlot = true) == ChangeRelation.NEWER) {
                            applied++
                            affected.add(parent.id)
                        }
                        dao.deleteRecord(ReminderSyncCollections.LOCAL_CONFLICT, change.recordId)
                        conflicts.remove(change.recordId)
                        continue
                    }
                    val record = dao.record(ReminderSyncCollections.OCCURRENCES, change.recordId)
                    val ours = record?.let { JournalRevision(it.counter, it.deviceId, it.payload) }
                    if (snapshots != null && record == null && change.payload != null) {
                        val action = ReminderOccurrenceCodec.decode(change.recordId, change.payload)
                        if (action.stateValue()?.isDeliverable == true &&
                            occurrences.getForSeries(action.seriesId).any { it.scheduleEpoch == action.scheduleEpoch && it.stateValue()?.isDeliverable == false && it.originalSlot >= action.originalSlot && it.originalSlot < LocalDateTime.now().toLocalDate().toString() }
                        ) throw SnapshotRemoteConflict()
                    }
                    val chain = occurrenceChain(inventory, change.recordId, ours)
                    val relation = occurrenceRelation(change, ours, chain)
                    if (relation == OccurrenceRelation.CONFLICT) {
                        conflicts.add(change.recordId)
                        continue
                    }
                    if (relation == OccurrenceRelation.KEEP_LOCAL) continue
                    if (relation == OccurrenceRelation.SAME) {
                        val oursRevision = record?.let { SyncRevision(it.counter, it.deviceId) }
                        if (pending[change.recordId] != null ||
                            (oursRevision != null && change.revision <= oursRevision)) continue
                    }
                    if (ours?.payload != null) dao.deleteOutbox(ReminderSyncCollections.OCCURRENCES, change.recordId)
                    val series = affectedSeriesId(change, occurrenceCollection = true)
                    if (applyOccurrenceRemoteLocked(change, retireInvalidSlot = true) == ChangeRelation.NEWER) {
                        applied++
                        if (series == null) unknown = true else affected.add(series)
                    }
                }
                if (spaceId != null && expectedFirstSyncState != null) {
                    dao.bindConnection(SyncConnectionEntity(spaceId = spaceId))
                }
                snapshots?.markPrepared()
                reconcileConflictsLocked(dao, conflicts, pending, remoteByRecord)
                // The scheduler runs after this transaction. A preview, an
                // incomplete inventory or an unresolved choice cannot release a restore.
                if (spaceId != null && inventory != null) {
                    val deleted = reminderChanges.filter { it.isDeletion }.mapTo(mutableSetOf()) { it.recordId }
                    for (id in dao.unverifiedRestores()) {
                        if (id in conflicts || occurrences.getForSeries(id).any { it.id in conflicts }) continue
                        if (id !in deleted || reminders.getById(id) == null) {
                            dao.deleteRecord(ReminderSyncCollections.LOCAL_RESTORE_HOLD, id)
                        }
                    }
                }
                val heldChildren = review.parents.filterValues { it in conflicts }.keys
                ReviewedBatch(SyncAppliedBatch(applied, affected.toSet(), unknown, conflicts, heldChildren),
                    requireNotNull(dao.clock()).counter)
            }
        }

    suspend fun applyRemote(change: SyncChange): ChangeRelation =
        ReminderRepository.mutationLock.withLock {
            // A series kept only on this device ignores remote live revisions.
            if (reminders.getById(change.recordId)?.syncLocalOnly == true) {
                return@withLock ChangeRelation.IDENTICAL
            }
            applyRemoteLocked(change)
        }

    private suspend fun applyRemoteLocked(change: SyncChange): ChangeRelation =
        journal.applyRemote(ReminderSyncCollections.REMINDERS, change) { payload ->
            applySeriesPayload(change, payload)
        }

    private suspend fun applySeriesPayload(change: SyncChange, payload: String?) {
            if (payload == null) {
                // A tombstone also invalidates every single occurrence action.
                if (snapshots == null) tombstoneOccurrences(change.recordId, keepValidFor = null)
                else {
                    // The parent marker alone prevents every old slot from
                    // becoming live again. No echo of a foreign deletion.
                    val dao = database.syncDao()
                    for (child in occurrences.getForSeries(change.recordId)) {
                        dao.deleteOutbox(ReminderSyncCollections.OCCURRENCES, child.id)
                        dao.deleteRecord(ReminderSyncCollections.OCCURRENCES, child.id)
                        dao.deleteRecord(ReminderSyncCollections.LOCAL_CONFLICT, child.id)
                        dao.deleteRecord(ReminderSyncCollections.LOCAL_OCCURRENCE_BASE, child.id)
                    }
                    occurrences.deleteForSeries(change.recordId)
                }
                reminders.delete(change.recordId)
            } else {
                val incoming = ReminderSyncCodec.decode(change.recordId, payload, change.schemaVersion)
                val current = reminders.getById(change.recordId)
                // Exceptions refer to concrete slots of one schedule. A remote
                // schedule change drops only slots that no longer exist.
                if (current != null && !current.hasSameSchedule(incoming)) {
                    if (current.scheduleEpoch != incoming.scheduleEpoch) {
                        // The explicit new generation is authoritative for
                        // projections. Keep the immutable old journal/outbox;
                        // never invent per-slot deletions on a type transition.
                        occurrences.deleteForSeries(change.recordId)
                    } else tombstoneOccurrences(change.recordId, keepValidFor = incoming)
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
        // Occurrence changes for a series kept only on this device stay local.
        val seriesId = affectedSeriesId(change, occurrenceCollection = true)
        if (seriesId != null && reminders.getById(seriesId)?.syncLocalOnly == true) {
            return@withLock ChangeRelation.IDENTICAL
        }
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
                val incoming = ReminderOccurrenceCodec.decode(change.recordId, payload, change.schemaVersion)
                val series = reminders.getById(incoming.seriesId)
                val slot = requireNotNull(incoming.originalDateTime())
                if (series == null || series.kind != "scheduled" || series.scheduleEpoch != incoming.scheduleEpoch || !series.isScheduledSlot(slot)) {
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
                    // An explicit newer generation already makes every old
                    // action non-deliverable. Preserve the immutable remote
                    // fact; a synthetic child tombstone would be a new
                    // deletion choice and could create a spurious conflict.
                    if (series != null && series.scheduleEpoch != null &&
                        (series.kind != "scheduled" || series.scheduleEpoch != incoming.scheduleEpoch)) {
                        occurrences.delete(change.recordId)
                        return@applyRemote
                    }
                    // A closed action may arrive after its series was deleted
                    // elsewhere. Keep the original revision in the journal.
                    // Do not issue a second deletion or recreate a live alarm.
                    if (incoming.stateValue()?.isDeliverable == false) {
                        // Closed history from an older schedule is still a fact
                        // about the same series. It must not close the new slot.
                        if (series != null && series.kind == "scheduled" && series.scheduleEpoch == incoming.scheduleEpoch) occurrences.save(incoming)
                        return@applyRemote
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

    private suspend fun childDigest(id: String): String {
        val rows = occurrences.getForSeries(id).map { it.copy(localAudit = null).toString() }
        return dev.mishakov.pockethub.sync.transport.historyDigest(rows.joinToString("\n"))
    }

    private suspend fun detectSeriesConflict(
        change: SyncChange,
        local: ReminderEntity?,
        current: SyncChange?,
        pending: Boolean
    ): SeriesConflictSnapshot? {
        if (local == null) return null
        val kind: String
        if (change.payload == null) {
            if (!pending && (snapshots != null ||
                    local.lastHandledLocal == null && occurrences.getForSeries(change.recordId).isEmpty())) return null
            kind = SeriesConflictCodec.DELETE
        } else {
            val incoming = ReminderSyncCodec.decode(change.recordId, change.payload)
            if (local.hasSameSchedule(incoming)) return null
            val open = occurrences.getForSeries(change.recordId)
                .any { it.stateValue()?.isDeliverable == true }
            if (!open && !local.syncLocalOnly && local.lastHandledLocal == null) return null
            // A verified causal schedule change can replace a consumed past
            // one-off without resurrecting its old delivery. Explicit epoch
            // transitions additionally require exact observation of each
            // still-open current action. Genuine pending edits remain held.
            if (!pending && current != null &&
                snapshots?.canAcceptObservedScheduleAdvance(local, current, change) == true) {
                // A persisted beta.1 conflict is safe to clear only when it
                // still describes the exact local/remote choice now verified.
                val saved = database.syncDao().record(ReminderSyncCollections.LOCAL_SERIES_CONFLICT,local.id)
                val old = saved?.payload?.let { SeriesConflictCodec.decode(local.id,it) }
                if (old == null || old.kind == SeriesConflictCodec.SCHEDULE &&
                    old.localCounter == current.revision.counter && old.localDevice == current.revision.deviceId &&
                    old.localPayload == ReminderSyncCodec.encode(local) && old.remotePayload == change.payload &&
                    old.children == childDigest(local.id)) return null
            }
            kind = SeriesConflictCodec.SCHEDULE
        }
        return SeriesConflictSnapshot(
            recordId = change.recordId,
            kind = kind,
            localPayload = ReminderSyncCodec.encode(local),
            remotePayload = change.payload,
            remoteCounter = change.revision.counter,
            remoteDevice = change.revision.deviceId,
            localCounter = current?.revision?.counter,
            localDevice = current?.revision?.deviceId,
            detectedAt = System.currentTimeMillis(),
            children = childDigest(change.recordId)
        )
    }

    private suspend fun saveSeriesConflict(snapshot: SeriesConflictSnapshot) {
        val previous = database.syncDao().record(ReminderSyncCollections.LOCAL_SERIES_CONFLICT, snapshot.recordId)
            ?.payload
            ?.let { raw -> runCatching { SeriesConflictCodec.decode(snapshot.recordId, raw) }.getOrNull() }
        val detected = if (previous != null && previous.kind == snapshot.kind &&
            previous.localPayload == snapshot.localPayload && previous.remotePayload == snapshot.remotePayload &&
            previous.remoteCounter == snapshot.remoteCounter && previous.remoteDevice == snapshot.remoteDevice
        ) previous.detectedAt else snapshot.detectedAt
        database.syncDao().saveRecord(
            SyncRecordEntity(
                collection = ReminderSyncCollections.LOCAL_SERIES_CONFLICT,
                recordId = snapshot.recordId,
                counter = snapshot.remoteCounter,
                deviceId = snapshot.remoteDevice,
                payload = SeriesConflictCodec.encode(snapshot.copy(detectedAt = detected)),
                schemaVersion = 1
            )
        )
    }

    /**
     * Applies one explicit decision for a series conflict. Both the local
     * journal and the merged snapshot shown to the user must still match.
     */
    suspend fun resolveSeriesConflict(
        inventory: Map<SyncRevision, SyncEnvelope>,
        recordId: String,
        keepLocal: Boolean,
        expected: SeriesConflictSnapshot,
        delivery: ConflictDeliveryScope? = null
    ): LocalConflictCommit = commitResolution(inventory, delivery, setOf(recordId)) { dao ->
        val stored = dao.record(ReminderSyncCollections.LOCAL_SERIES_CONFLICT, recordId)
            ?.payload
            ?.let { raw -> runCatching { SeriesConflictCodec.decode(recordId, raw) }.getOrNull() }
            ?: return@commitResolution ConflictOutcome.MISSING
        if (stored != expected) return@commitResolution ConflictOutcome.STALE
        val current = dao.record(ReminderSyncCollections.REMINDERS, recordId)
        if (current?.counter != stored.localCounter || current?.deviceId != stored.localDevice) {
            return@commitResolution ConflictOutcome.STALE
        }
        val remoteChanges = inventory.values
            .filter { it.collection == ReminderSyncCollections.REMINDERS && it.change.recordId == recordId }
            .map { it.change }
        val currentChange = current?.let {
            SyncChange(it.recordId, SyncRevision(it.counter, it.deviceId), it.payload, it.schemaVersion)
        }
        if (remoteChanges.isEmpty()) return@commitResolution ConflictOutcome.STALE
        if (stored.kind == SeriesConflictCodec.QUEUED_DELETE) {
            if (keepLocal) return@commitResolution ConflictOutcome.UNSUPPORTED
            return@commitResolution cancelQueuedDeletion(dao, stored, inventory, remoteChanges)
        }
        if (stored.children != childDigest(recordId)) return@commitResolution ConflictOutcome.STALE
        if (stored.kind == SeriesConflictCodec.FIELDS) {
            val mine = currentChange ?: return@commitResolution ConflictOutcome.STALE
            val local = reminders.getById(recordId) ?: return@commitResolution ConflictOutcome.STALE
            val pending = dao.pending(Int.MAX_VALUE).any { it.collection == ReminderSyncCollections.REMINDERS &&
                it.recordId == recordId }
            val (peer, fields) = snapshots?.competing(mine, remoteChanges, pending)
                ?: return@commitResolution ConflictOutcome.STALE
            if (peer.revision != stored.remoteRevision || peer.payload != stored.remotePayload ||
                ReminderSyncCodec.encode(local) != stored.localPayload) return@commitResolution ConflictOutcome.STALE
            val selected = SeriesFieldMerge.merge(listOf(mine,peer),
                fields.associateWith { if (keepLocal) 0 else 1 }).change
            val chosen = ReminderSyncCodec.decode(recordId, requireNotNull(selected.payload))
            dao.deleteOutbox(ReminderSyncCollections.REMINDERS, recordId)
            dao.deleteRecord(SnapshotSession.LOCAL, snapshotBaseId(ReminderSyncCollections.REMINDERS, recordId))
            SyncJournal(database).recordLocal(ReminderSyncCollections.REMINDERS, recordId,
                stampFields = true, forceFields = fields) {
                applySeriesPayload(selected, selected.payload)
                ReminderSyncCodec.encode(chosen)
            }
            // This explicit choice was made after observing the exact competing
            // version. Record that per-key origin for a later delivery worker.
            dao.saveRecord(SyncRecordEntity(SnapshotSession.LOCAL, snapshotBaseId(ReminderSyncCollections.REMINDERS, recordId),
                peer.revision.counter, peer.revision.deviceId, peer.payload, peer.schemaVersion))
            dao.deleteRecord(ReminderSyncCollections.LOCAL_SERIES_CONFLICT, recordId)
            return@commitResolution ConflictOutcome.RESOLVED
        }
        // Recreate exactly the selection shown by applyBatch. A deletion outranks
        // later edits, and a pending local field can own the merged revision.
        val remote = SeriesFieldMerge.winner(remoteChanges)
        val merged = SeriesFieldMerge.merge(remoteChanges + listOfNotNull(currentChange)).change
        if (remote.revision != stored.remoteRevision || merged.payload != stored.remotePayload) {
            return@commitResolution ConflictOutcome.STALE
        }
        val local = reminders.getById(recordId) ?: return@commitResolution ConflictOutcome.STALE
        if (stored.localPayload != ReminderSyncCodec.encode(local)) {
            return@commitResolution ConflictOutcome.STALE
        }
        val remoteEpoch = stored.remotePayload?.let { ReminderSyncCodec.decode(recordId, it).scheduleEpoch }
        if (!keepLocal && stored.kind == SeriesConflictCodec.SCHEDULE && local.scheduleEpoch == remoteEpoch &&
            (local.lastHandledLocal != null || occurrences.getForSeries(recordId).any { it.scheduleEpoch == local.scheduleEpoch && it.deliveredLocal != null })
        ) {
            val oldDeliveryCanBeReplanned = snapshots != null && canExplicitlyAcceptPastDeliveryReplan(database,local,
                merged.payload?.let { ReminderSyncCodec.decode(recordId,it,merged.schemaVersion) })
            if (!oldDeliveryCanBeReplanned &&
                (currentChange == null || snapshots?.canAcceptObservedScheduleAdvance(local,currentChange,merged) != true))
                return@commitResolution ConflictOutcome.UNSUPPORTED
        }
        val journal = SyncJournal(database)
        dao.deleteOutbox(ReminderSyncCollections.REMINDERS, recordId)
        dao.deleteRecord(ReminderSyncCollections.REMINDERS, recordId)
        if (keepLocal) {
            if (stored.remotePayload == null) {
                // The deletion is final in the protocol; keep this series
                // local-only and record the tombstone so it stops syncing.
                reminders.save(local.copy(syncLocalOnly = true))
                // An explicit local-only choice retains the actual action rows,
                // but no unsent revisions of those actions may leak to the cloud.
                for (child in occurrences.getForSeries(recordId)) {
                    if (dao.deleteOutbox(ReminderSyncCollections.OCCURRENCES, child.id) > 0) {
                        dao.deleteRecord(ReminderSyncCollections.OCCURRENCES, child.id)
                    }
                }
                journal.applyRemote(ReminderSyncCollections.REMINDERS, remote) { }
            } else {
                // Our schedule becomes a new field revision based on the
                // remote one; title, activation and favorite still merge.
                journal.recordLocal(
                    ReminderSyncCollections.REMINDERS, recordId,
                    stampFields = true, forceFields = setOf(1)
                ) { ReminderSyncCodec.encode(local) }
            }
        } else {
            if (stored.remotePayload == null) {
                applyRemoteLocked(remote)
            } else {
                val payload = stored.remotePayload
                journal.recordLocal(ReminderSyncCollections.REMINDERS, recordId) {
                    applySeriesPayload(remote.copy(payload = payload, schemaVersion = ReminderSyncCodec.schema(payload)), payload)
                    payload
                }
            }
        }
        dao.deleteRecord(ReminderSyncCollections.LOCAL_SERIES_CONFLICT, recordId)
        ConflictOutcome.RESOLVED
    }

    // The old app has already removed the local series. There is no local
    // schedule to publish. Only an explicit choice of a fresh live cloud
    // snapshot can cancel its pending deletion.
    private suspend fun cancelQueuedDeletion(
        dao: SyncDao,
        expected: SeriesConflictSnapshot,
        inventory: Map<SyncRevision, SyncEnvelope>,
        changes: List<SyncChange>
    ): ConflictOutcome {
        val id = expected.recordId
        val remote = SeriesFieldMerge.merge(changes).change
        if (remote.payload == null || remote.revision != expected.remoteRevision ||
            remote.payload != expected.remotePayload || reminders.getById(id) != null
        ) return ConflictOutcome.STALE
        val pending = dao.pending(Int.MAX_VALUE)
        val review = dao.reviewDeletions(inventory, pending, snapshots != null)
        if (id !in review.series) return ConflictOutcome.STALE
        val children = review.childrenOf(id)
        val affected = pending.filter {
            if (it.collection == ReminderSyncCollections.REMINDERS) it.recordId == id
            else it.recordId in children
        }
        // Never discard a distinct local edit or an offline action as a
        // side effect of cancelling the deletion.
        if (affected.any { it.payload != null } || occurrences.getForSeries(id).isNotEmpty()) {
            return ConflictOutcome.UNSUPPORTED
        }
        val actions = inventory.values.filter {
            it.collection == ReminderSyncCollections.OCCURRENCES && it.change.recordId in children
        }.groupBy { it.change.recordId }.values.map { it.winningEnvelope().change }
        val series = ReminderSyncCodec.decode(id, remote.payload)
        for (action in actions) {
            val payload = action.payload ?: continue
            val slot = ReminderOccurrenceCodec.decode(action.recordId, payload).originalDateTime()
            if (slot == null) return ConflictOutcome.UNSUPPORTED
            if (!series.isScheduledSlot(slot) &&
                ReminderOccurrenceCodec.decode(action.recordId, payload).stateValue()?.isDeliverable != false
            ) return ConflictOutcome.UNSUPPORTED
        }
        for (row in affected) {
            dao.acknowledge(row.deviceId, row.counter)
            dao.deleteRecord(ReminderSyncCollections.LOCAL_DELETE_ORIGIN, row.deletionOrigin().recordId)
            dao.deleteRecord(row.collection, row.recordId)
            dao.deleteRecord(SnapshotSession.LOCAL, snapshotBaseId(row.collection, row.recordId))
        }
        // Restore the known parent and all of its cloud actions in the same
        // transaction, before any notification reconciliation can run.
        if (SeriesFieldMerge.merge(changes).derived) {
            journal.recordLocal(ReminderSyncCollections.REMINDERS, id) {
                applySeriesPayload(remote, remote.payload)
                remote.payload
            }
        } else applyRemoteLocked(remote)
        for (action in actions) {
            dao.deleteRecord(ReminderSyncCollections.OCCURRENCES, action.recordId)
            applyOccurrenceRemoteLocked(action, retireInvalidSlot = true)
        }
        dao.deleteRecord(ReminderSyncCollections.LOCAL_SERIES_CONFLICT, id)
        dao.deleteRecord(ReminderSyncCollections.LOCAL_RESTORE_HOLD, id)
        return ConflictOutcome.RESOLVED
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
            val localAction = runCatching {
                ReminderOccurrenceCodec.decode(id, localPayload)
            }.getOrNull()
            val remoteAction = change.payload?.let { payload ->
                runCatching { ReminderOccurrenceCodec.decode(id, payload) }.getOrNull()
            }
            val snapshot = SyncConflictSnapshot(
                recordId = id,
                localPayload = localPayload,
                localCounter = localCounter,
                localDevice = localDevice,
                remotePayload = change.payload,
                remoteCounter = change.revision.counter,
                remoteDevice = change.revision.deviceId,
                detectedAt = if (unchanged) previous!!.detectedAt else System.currentTimeMillis(),
                localChanged = localAction?.changedLocal,
                remoteChanged = remoteAction?.changedLocal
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
        expected: SyncConflictExpectation,
        delivery: ConflictDeliveryScope? = null
    ): LocalConflictCommit = commitResolution(
        inventory, delivery, runCatching { ReminderOccurrenceCodec.decode(recordId, expected.localPayload).seriesId }
            .getOrNull()?.let { setOf(it) }.orEmpty()
    ) { dao ->
        val stored = dao.record(ReminderSyncCollections.LOCAL_CONFLICT, recordId)
            ?.payload
            ?.let { raw -> runCatching { SyncConflictCodec.decode(recordId, raw) }.getOrNull() }
            ?: return@commitResolution ConflictOutcome.MISSING
        val remote = latestOccurrence(inventory, recordId)?.change
            ?: return@commitResolution ConflictOutcome.STALE
        val pendingRow = dao.pending(Int.MAX_VALUE)
            .filter { it.collection == ReminderSyncCollections.OCCURRENCES && it.recordId == recordId }
            .maxWithOrNull(compareBy({ it.counter }, { it.deviceId }))
        val localRecord = if (pendingRow == null) dao.record(ReminderSyncCollections.OCCURRENCES, recordId) else null
        val localPayload = pendingRow?.payload ?: localRecord?.payload
            ?: return@commitResolution ConflictOutcome.STALE
        val localCounter = pendingRow?.counter ?: localRecord?.counter
            ?: return@commitResolution ConflictOutcome.STALE
        val localDevice = pendingRow?.deviceId ?: localRecord?.deviceId
            ?: return@commitResolution ConflictOutcome.STALE
        if (stored.expectation != expected ||
            localPayload != stored.localPayload ||
            localCounter != stored.localCounter ||
            localDevice != stored.localDevice ||
            remote.payload != stored.remotePayload ||
            remote.revision.counter != stored.remoteCounter ||
            remote.revision.deviceId != stored.remoteDevice
        ) return@commitResolution ConflictOutcome.STALE
        val localAction = runCatching {
            ReminderOccurrenceCodec.decode(recordId, stored.localPayload)
        }.getOrNull()
        if (localAction != null && reminders.getById(localAction.seriesId)?.syncLocalOnly == true) {
            return@commitResolution ConflictOutcome.UNSUPPORTED
        }
        if (keepLocal) {
            val decoded = localAction ?: return@commitResolution ConflictOutcome.STALE
            val series = reminders.getById(decoded.seriesId)
            // A series that still shows the old schedule keeps this slot
            // valid locally; the series conflict carries the schedule
            // decision. Only a deleted series makes the action unusable.
            if (series == null || series.kind != "scheduled" || series.scheduleEpoch != decoded.scheduleEpoch)
                return@commitResolution ConflictOutcome.UNSUPPORTED
            val current = occurrences.getById(recordId)
            val entity = decoded.copy(
                deliveredLocal = current?.deliveredLocal,
                localAudit = null,
                baseCounter = stored.remoteCounter,
                baseDevice = stored.remoteDevice,
                changedLocal = ReminderDates.formatStorage(LocalDateTime.now())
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
                    schemaVersion = remote.schemaVersion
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

    private suspend fun commitResolution(
        inventory: Map<SyncRevision, SyncEnvelope>,
        delivery: ConflictDeliveryScope?,
        affectedSeries: Set<String>,
        mutate: suspend (SyncDao) -> ConflictOutcome
    ): LocalConflictCommit = ReminderRepository.mutationLock.withLock {
        database.withTransaction {
            val dao = database.syncDao()
            if (delivery != null) {
                require(dao.connection()?.spaceId == delivery.space) { "Database not bound to this cloud space" }
                // Check the complete current history before the UI can report
                // a durable choice, not later during the queued full exchange.
                require(knownHistoryConflicts(dao.records(), dao.pending(Int.MAX_VALUE), inventory, snapshots).isEmpty()) {
                    "Cloud history is incomplete or does not match the local journal"
                }
            }
            val before = if (delivery != null) dao.clock() else null
            val outcome = mutate(dao)
            if (outcome != ConflictOutcome.RESOLVED) return@withTransaction LocalConflictCommit(outcome)
            val keys = if (delivery == null) emptyList() else dao.armConflictDelivery(delivery, before)
            LocalConflictCommit(outcome, SyncAppliedBatch(1, affectedSeries, affectedSeries.isEmpty()), keys)
        }
    }

    private fun sameDeliverableAction(localPayload: String, remotePayload: String, recordId: String): Boolean {
        val local = ReminderOccurrenceCodec.decode(recordId, localPayload)
        val remote = ReminderOccurrenceCodec.decode(recordId, remotePayload)
        // Equal delivery time cannot erase an explicit move/snooze choice.
        // Delivery-marker preservation is handled separately when applying a row.
        return local == remote || (local.stateValue()?.isDeliverable == true &&
            local.state == remote.state && local.effectiveLocal == remote.effectiveLocal)
    }

    private data class JournalRevision(val counter: Long, val deviceId: String, val payload: String?)

    private enum class OccurrenceRelation { APPLY_REMOTE, KEEP_LOCAL, SAME, CONFLICT }

    /** All immutable revisions of one occurrence plus the local journal row. */
    private fun occurrenceChain(
        inventory: Map<SyncRevision, SyncEnvelope>?,
        recordId: String,
        ours: JournalRevision?
    ): Map<String, JournalRevision> {
        val chain = mutableMapOf<String, JournalRevision>()
        inventory?.values?.forEach { envelope ->
            if (envelope.collection == ReminderSyncCollections.OCCURRENCES &&
                envelope.change.recordId == recordId
            ) {
                chain[revisionKey(envelope.revision)] = JournalRevision(
                    envelope.revision.counter, envelope.revision.deviceId, envelope.change.payload
                )
            }
        }
        ours?.let { chain[revisionKey(SyncRevision(it.counter, it.deviceId))] = it }
        return chain
    }

    private fun revisionKey(revision: SyncRevision) = "${revision.counter}:${revision.deviceId}"

    private fun isCausallyBefore(
        counter: Long,
        device: String,
        descendant: JournalRevision,
        recordId: String,
        chain: Map<String, JournalRevision>
    ): Boolean {
        var current = descendant
        repeat(512) {
            if (current.counter == counter && current.deviceId == device) return true
            val payload = current.payload ?: return false
            val action = runCatching { ReminderOccurrenceCodec.decode(recordId, payload) }.getOrNull()
                ?: return false
            val baseCounter = action.baseCounter ?: return false
            val baseDevice = action.baseDevice ?: return false
            current = chain["$baseCounter:$baseDevice"] ?: return false
        }
        return false
    }

    private fun occurrenceRelation(
        change: SyncChange,
        ours: JournalRevision?,
        chain: Map<String, JournalRevision>
    ): OccurrenceRelation {
        if (ours?.payload == null) return OccurrenceRelation.APPLY_REMOTE
        if (change.payload == null) return OccurrenceRelation.CONFLICT
        if (sameDeliverableAction(ours.payload, change.payload, change.recordId)) {
            return OccurrenceRelation.SAME
        }
        val remote = JournalRevision(change.revision.counter, change.revision.deviceId, change.payload)
        if (isCausallyBefore(ours.counter, ours.deviceId, remote, change.recordId, chain)) {
            return OccurrenceRelation.APPLY_REMOTE
        }
        if (isCausallyBefore(change.revision.counter, change.revision.deviceId, ours, change.recordId, chain)) {
            return OccurrenceRelation.KEEP_LOCAL
        }
        val incoming = runCatching { ReminderOccurrenceCodec.decode(change.recordId, change.payload) }.getOrNull()
        val oursRevision = SyncRevision(ours.counter, ours.deviceId)
        if ((snapshots != null || incoming?.baseCounter == null) && change.revision.deviceId == ours.deviceId) {
            return if (change.revision > oursRevision) OccurrenceRelation.APPLY_REMOTE
            else OccurrenceRelation.KEEP_LOCAL
        }
        return OccurrenceRelation.CONFLICT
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
                ReminderOccurrenceCodec.decode(change.recordId, payload, change.schemaVersion).seriesId
            }.getOrNull()
        }
        return occurrences.getById(change.recordId)?.seriesId
    }

    private suspend fun tombstoneOccurrences(seriesId: String, keepValidFor: ReminderEntity?) {
        for (row in occurrences.getForSeries(seriesId)) {
            val slot = row.originalDateTime()
            if (keepValidFor != null) {
                if (slot != null && keepValidFor.kind == "scheduled" && keepValidFor.scheduleEpoch == row.scheduleEpoch && keepValidFor.isScheduledSlot(slot)) continue
                // Closed history keeps its slot even after a schedule change.
                if (row.stateValue()?.isDeliverable == false && keepValidFor.kind == "scheduled" && keepValidFor.scheduleEpoch == row.scheduleEpoch) continue
            }
            journal.recordLocal(ReminderSyncCollections.OCCURRENCES, row.id) {
                occurrences.delete(row.id)
                null
            }
        }
    }
}
