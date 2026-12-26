package dev.mishakov.pockethub.sync

import androidx.room.withTransaction
import dev.mishakov.pockethub.data.ReminderDatabase
import dev.mishakov.pockethub.data.ReminderEntity
import dev.mishakov.pockethub.data.ReminderRepository
import dev.mishakov.pockethub.data.hasSameSchedule
import dev.mishakov.pockethub.data.isScheduledSlot
import dev.mishakov.pockethub.model.OccurrenceState
import dev.mishakov.pockethub.model.ReminderDates
import dev.mishakov.pockethub.model.ReminderOccurrenceIdentity
import dev.mishakov.pockethub.sync.transport.historyDigest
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

    private suspend fun historyProtection(dao: SyncDao): HistoryProtection = HistoryProtection(
        occurrenceIds = dao.conflicts().mapTo(hashSetOf()) { it.recordId },
        seriesIds = dao.seriesConflicts().mapTo(hashSetOf()) { it.recordId }
    )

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
                    if (knownHistoryConflicts(dao.records(), dao.pending(Int.MAX_VALUE), inventory, snapshots, historyProtection(dao)).isNotEmpty())
                        throw IncompleteCloudHistory()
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
                    if (id in review.series) {
                        val remote = SeriesFieldMerge.merge(changes).change
                        val local = dao.record(ReminderSyncCollections.REMINDERS, id)
                        if (remote.payload != null && local != null && local.payload == null) {
                            saveSeriesConflict(SeriesConflictSnapshot(
                                id, SeriesConflictCodec.QUEUED_DELETE, null, remote.payload,
                                remote.revision.counter, remote.revision.deviceId, local.counter, local.deviceId,
                                System.currentTimeMillis(), children = childDigest(id), remoteChildren = inventory?.let { remoteChildDigest(id,it) }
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
                    val remoteDeletion = changes.any { it.isDeletion }
                    val conflict = if (competing != null && localSeries != null) {
                        val peer = competing.first
                        SeriesConflictSnapshot(id, SeriesConflictCodec.FIELDS, ReminderSyncCodec.encode(localSeries),
                            peer.payload, peer.revision.counter, peer.revision.deviceId, current.revision.counter,
                            current.revision.deviceId, System.currentTimeMillis(), childDigest(id))
                    } else detectSeriesConflict(change, localSeries, current,
                        id in pendingSeries || pendingChild || (!modernDeletion && concurrentEdit))
                    if (conflict != null) {
                        // The merged payload may carry the revision of an unsent local edit.
                        val cloudWinner = competing?.first?.revision ?: SeriesFieldMerge.winner(changes).revision
                        saveSeriesConflict(conflict.copy(
                            remoteCounter = cloudWinner.counter, remoteDevice = cloudWinner.deviceId,
                            remoteChildren = inventory?.let { remoteChildDigest(id,it) }
                        ))
                        conflicts.add(id)
                        continue
                    }
                    // A verified remote tombstone is final, but a genuine
                    // pending local edit was held above for an explicit choice.
                    // Never discard our own not-yet-published deletion here.
                    if (modernDeletion && remoteDeletion) {
                        supersedePending(dao,ReminderSyncCollections.REMINDERS,id)
                        conflicts.remove(id)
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
                val historical = mutableMapOf<String,SyncConflictSnapshot>()
                for (change in occurrenceChanges) {
                    if (change.recordId in review.actions || review.parents[change.recordId] in review.series) continue
                    // A series kept only on this device ignores every remote
                    // action and retirement for its slots.
                    val seriesId = affectedSeriesId(change, occurrenceCollection = true)
                    if (seriesId != null && reminders.getById(seriesId)?.syncLocalOnly == true) continue
                    if (seriesId != null && seriesId in conflicts) continue
                    val parent = seriesId?.let { reminders.getById(it) }
                    val deletedParent = seriesId?.let { dao.record(ReminderSyncCollections.REMINDERS,it) }
                    if (parent == null && deletedParent != null && deletedParent.payload == null) {
                        // The verified immutable root deletion already decides
                        // the fate of every old child. Do not revive an alarm or
                        // ask the user to resolve an obsolete action again.
                        if (applyOccurrenceRemoteLocked(change,retireInvalidSlot = true) == ChangeRelation.NEWER) applied++
                        dao.deleteRecord(ReminderSyncCollections.LOCAL_CONFLICT,change.recordId)
                        conflicts.remove(change.recordId)
                        continue
                    }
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
                    val reviewResult = excludedTerminalReview(change.recordId,parent,inventory.orEmpty(),allowBaseline = true)
                    if (reviewResult != null) {
                        if (reviewResult.snapshot != null) {
                            historical[change.recordId] = reviewResult.snapshot
                            conflicts.add(change.recordId)
                        }
                        // Accepted obsolete facts do not create new alarms.
                        // Initial verified reception retains only the existing
                        // non-deliverable closed-row representation.
                        if (reviewResult.applied) { applied++; parent?.let { affected.add(it.id) } }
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
                reconcileConflictsLocked(dao, conflicts, pending, remoteByRecord, inventory.orEmpty(), historical)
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
                    if (parent?.payload == null && parent != null && series == null) {
                        occurrences.delete(change.recordId)
                        return@applyRemote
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
                val recoveredOverdue = recoveredRoot(incoming.seriesId) && incoming.stateValue()?.isDeliverable == true &&
                    incoming.effectiveDateTime()?.isAfter(LocalDateTime.now()) == false &&
                    (incoming.effectiveLocal == incoming.originalSlot || series.repeat == "once")
                val keepDelivered = if (undo || recoveredOverdue) incoming.effectiveLocal else if (previous != null &&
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

    private fun SyncChange.asRecord(collection: String, id: String = recordId) =
        SyncRecordEntity(collection,id,revision.counter,revision.deviceId,payload,schemaVersion)

    private fun SyncRecordEntity.envelope() = SyncEnvelope(collection,
        SyncChange(recordId,SyncRevision(counter,deviceId),payload,schemaVersion))

    private suspend fun observeDecision(dao: SyncDao, inventory: Map<SyncRevision,SyncEnvelope>) {
        val clock = dao.clock() ?: SyncClockEntity(deviceId = java.util.UUID.randomUUID().toString(),counter = 0)
        val max = inventory.keys.maxOfOrNull { it.counter } ?: 0
        dao.saveClock(clock.copy(counter = maxOf(clock.counter,max)))
    }

    /** Supersession is an explicit user choice, never an upload receipt. */
    private suspend fun supersedePending(dao: SyncDao, collection: String, id: String) {
        val rows = dao.pending(Int.MAX_VALUE).filter { it.collection == collection && it.recordId == id }
        for (row in rows) {
            if (row.payload == null) dao.deleteRecord(ReminderSyncCollections.LOCAL_DELETE_ORIGIN,row.deletionOrigin().recordId)
            dao.record(ReminderSyncCollections.LOCAL_OCCURRENCE_BASE,row.deliveryKey())?.let {
                if (it.deliveryState != ConflictDeliveryState.SENT) dao.setDeliveryState(it,ConflictDeliveryState.REPLACED)
            }
        }
        dao.deleteOutbox(collection,id)
    }

    private suspend fun childIds(id: String, inventory: Map<SyncRevision,SyncEnvelope>): Set<String> {
        val dao = database.syncDao()
        val ids = occurrences.getForSeries(id).mapTo(mutableSetOf()) { it.id }
        val versions = inventory.values + dao.records().map { it.envelope() } +
            dao.pending(Int.MAX_VALUE).map { it.toEnvelope() }
        for (version in versions) {
            if (version.collection != ReminderSyncCollections.OCCURRENCES || version.change.payload == null) continue
            if (ReminderOccurrenceCodec.decode(version.change.recordId,version.change.payload,version.change.schemaVersion).seriesId == id)
                ids.add(version.change.recordId)
        }
        return ids
    }

    private suspend fun parentSignature(id: String, inventory: Map<SyncRevision,SyncEnvelope>): String {
        val actual = reminders.getById(id)?.let { ReminderSyncCodec.encode(it) }
        val local = database.syncDao().record(ReminderSyncCollections.REMINDERS,id)
        val remote = inventory.values.filter { it.collection == ReminderSyncCollections.REMINDERS && it.change.recordId == id }
            .sortedWith(compareBy({ it.revision.counter },{ it.revision.deviceId }))
        return historyDigest(listOf(actual,local,remote).joinToString("\n"))
    }

    private suspend fun remoteChildDigest(id: String, inventory: Map<SyncRevision,SyncEnvelope>): String {
        val ids = childIds(id,inventory)
        return historyDigest(inventory.values.filter { it.collection == ReminderSyncCollections.OCCURRENCES &&
            it.change.recordId in ids }.sortedWith(compareBy({ it.revision.counter },{ it.revision.deviceId },{ it.change.recordId }))
            .joinToString("\n"))
    }

    private fun validFor(root: ReminderEntity, action: dev.mishakov.pockethub.data.ReminderOccurrenceEntity): Boolean =
        root.kind == "scheduled" && root.scheduleEpoch == action.scheduleEpoch &&
            action.originalDateTime()?.let(root::isScheduledSlot) == true

    private fun sameAction(a: dev.mishakov.pockethub.data.ReminderOccurrenceEntity,
        b: dev.mishakov.pockethub.data.ReminderOccurrenceEntity) =
        a.id == b.id && a.seriesId == b.seriesId && a.originalSlot == b.originalSlot &&
            a.scheduleEpoch == b.scheduleEpoch && a.state == b.state && a.effectiveLocal == b.effectiveLocal

    private fun actionOf(envelope: SyncEnvelope) = envelope.change.payload?.let {
        ReminderOccurrenceCodec.decode(envelope.change.recordId,it,envelope.change.schemaVersion)
    }

    private suspend fun discardSeriesPending(id: String, inventory: Map<SyncRevision,SyncEnvelope>) {
        val dao = database.syncDao()
        for (child in childIds(id,inventory)) {
            val collection = ReminderSyncCollections.OCCURRENCES
            supersedePending(dao,collection,child)
            val cloud = inventory.values.filter { it.collection == collection && it.change.recordId == child }.maxByOrNull { it.revision }
            if (cloud != null) dao.saveRecord(cloud.change.asRecord(collection))
            else dao.deleteRecord(collection,child)
            dao.deleteRecord(SnapshotSession.LOCAL,snapshotBaseId(collection,child))
            dao.deleteRecord(ReminderSyncCollections.LOCAL_OCCURRENCE_BASE,child)
            dao.deleteRecord(ReminderSyncCollections.LOCAL_CONFLICT,child)
        }
    }

    /** Explicit schedule choice cancels ONLY incompatible open slots, including
     * cloud-only children and queued projections. A terminal payload has the
     * exact original identity and causal base, unlike a bare tombstone. */
    private suspend fun applyExplicitSeries(selected: ReminderEntity, previous: ReminderEntity,
        inventory: Map<SyncRevision,SyncEnvelope>) {
        val dao = database.syncDao()
        val collection = ReminderSyncCollections.OCCURRENCES
        val localRows = occurrences.getForSeries(previous.id).associateBy { it.id }
        val known = childIds(previous.id,inventory)
        val all = (inventory.values + dao.records().map { it.envelope() } + dao.pending(Int.MAX_VALUE).map { it.toEnvelope() })
            .filter { it.collection == collection && it.change.recordId in known }.distinct()
            .groupBy { it.change.recordId }
        for (id in known) {
            val versions = all[id].orEmpty()
            val cloud = inventory.values.filter { it.collection == collection && it.change.recordId == id }
            val row = localRows[id]
            val latest = versions.maxByOrNull { it.revision }
            val action = latest?.let(::actionOf) ?: row ?: versions.firstNotNullOfOrNull(::actionOf) ?: continue
            if (validFor(selected,action)) continue
            val localPending = dao.pending(Int.MAX_VALUE).filter { it.collection == collection && it.recordId == id }
            val cloudWinner = cloud.maxByOrNull { it.revision }
            val hasOpen = row?.stateValue()?.isDeliverable == true ||
                latest?.let(::actionOf)?.stateValue()?.isDeliverable == true ||
                cloudWinner?.let(::actionOf)?.stateValue()?.isDeliverable == true ||
                localPending.any { it.payload?.let { payload ->
                    ReminderOccurrenceCodec.decode(id,payload,it.schemaVersion).stateValue()?.isDeliverable == true
                } == true }
            if (!hasOpen) {
                if (row != null && (selected.kind != "scheduled" || row.scheduleEpoch != selected.scheduleEpoch))
                    occurrences.delete(id)
                continue
            }
            // A known newer completed/skipped version already expresses
            // closure; do not convert a completed action into a skip.
            val terminal = latest?.let(::actionOf)?.takeIf { it.stateValue()?.isDeliverable == false }
            val base = cloudWinner?.takeIf { it.change.payload != null }?.revision
            val closed = (terminal ?: action.copy(state = "skipped",effectiveLocal = null)).copy(
                deliveredLocal = null,localAudit = null,baseCounter = base?.counter,baseDevice = base?.deviceId,
                changedLocal = ReminderDates.formatStorage(LocalDateTime.now()))
            supersedePending(dao,collection,id)
            dao.deleteRecord(SnapshotSession.LOCAL,snapshotBaseId(collection,id))
            if (cloudWinner != null) dao.saveRecord(cloudWinner.change.asRecord(collection))
            else dao.deleteRecord(collection,id)
            journal.recordLocal(collection,id) {
                if (selected.kind == "scheduled" && selected.scheduleEpoch == closed.scheduleEpoch)
                    occurrences.save(closed)
                else occurrences.delete(id)
                ReminderOccurrenceCodec.encode(closed)
            }
            cloudWinner?.let { dao.saveRecord(it.change.asRecord(SnapshotSession.LOCAL,snapshotBaseId(collection,id))) }
            dao.deleteRecord(ReminderSyncCollections.LOCAL_CONFLICT,id)
        }
        val handled = previous.takeIf { it.hasSameSchedule(selected) }?.lastHandledLocal
        val hasOpen = occurrences.getForSeries(selected.id).any { validFor(selected,it) && it.stateValue()?.isDeliverable == true }
        reminders.save(selected.copy(active = selected.explicitlyActive &&
            !(selected.repeat == "once" && handled != null && !hasOpen), lastHandledLocal = handled))
    }

    private fun recoveredId(id: String) = "restore-" + historyDigest("reminder-conflict-restore-v1\n$id")
    private fun recoveredSlotId(id: String) = "restore-slot-" + historyDigest("reminder-conflict-restore-slot-v1\n$id")

    private fun recoveredRoot(id: String) = id.matches(Regex("restore-(slot-)?[0-9a-f]{64}"))

    /** Existing deterministic successor must either be exactly equivalent or
     * remain untouched for a fresh review; an immutable tombstone wins. */
    private suspend fun successorMatches(root: ReminderEntity,
        actions: List<dev.mishakov.pockethub.data.ReminderOccurrenceEntity>,
        inventory: Map<SyncRevision,SyncEnvelope>): Boolean {
        val dao = database.syncDao()
        val local = reminders.getById(root.id)
        if (local != null && ReminderSyncCodec.encode(local) != ReminderSyncCodec.encode(root)) return false
        val rootVersions = inventory.values.filter { it.collection == ReminderSyncCollections.REMINDERS &&
            it.change.recordId == root.id }.map { it.change } + listOfNotNull(
                dao.record(ReminderSyncCollections.REMINDERS,root.id)?.envelope()?.change)
        if (rootVersions.isNotEmpty()) {
            val winner = SeriesFieldMerge.merge(rootVersions).change
            if (winner.payload == null || ReminderSyncCodec.encode(ReminderSyncCodec.decode(root.id,winner.payload,winner.schemaVersion)) != ReminderSyncCodec.encode(root))
                return false
        }
        val ids = childIds(root.id,inventory)
        if (ids.any { id -> actions.none { it.id == id } }) return false
        for (expected in actions) {
            val actual = occurrences.getById(expected.id)
            if (actual != null && !sameAction(actual,expected)) return false
            val versions = inventory.values.filter { it.collection == ReminderSyncCollections.OCCURRENCES &&
                it.change.recordId == expected.id } + listOfNotNull(dao.record(ReminderSyncCollections.OCCURRENCES,expected.id)?.envelope())
            if (versions.isNotEmpty() && versions.any { actionOf(it)?.let { row -> sameAction(row,expected) } != true })
                return false
        }
        return true
    }

    private suspend fun installSuccessor(root: ReminderEntity,
        actions: List<dev.mishakov.pockethub.data.ReminderOccurrenceEntity>,
        inventory: Map<SyncRevision,SyncEnvelope>) {
        val dao = database.syncDao()
        val rootVersions = inventory.values.filter { it.collection == ReminderSyncCollections.REMINDERS &&
            it.change.recordId == root.id }.map { it.change }
        if (reminders.getById(root.id) == null) {
            if (rootVersions.isNotEmpty()) applyRemoteLocked(SeriesFieldMerge.merge(rootVersions).change)
            else journal.recordLocal(ReminderSyncCollections.REMINDERS,root.id,stampFields = true) {
                reminders.save(root)
                ReminderSyncCodec.encode(root)
            }
        }
        for (action in actions) {
            if (occurrences.getById(action.id) != null) continue
            val existing = latestOccurrence(inventory,action.id)
            if (existing != null) applyOccurrenceRemoteLocked(existing.change,retireInvalidSlot = true)
            else journal.recordLocal(ReminderSyncCollections.OCCURRENCES,action.id) {
                occurrences.save(action)
                ReminderOccurrenceCodec.encode(action)
            }
            if (root.repeat == "once") {
                if (action.stateValue()?.isDeliverable == true) reminders.reopenOnce(root.id)
                else reminders.closeOnce(root.id,action.originalSlot)
            }
        }
    }

    private suspend fun acceptExplicitDeletion(remote: SyncChange) {
        require(remote.payload == null)
        journal.applyRemote(ReminderSyncCollections.REMINDERS,remote) {
            occurrences.deleteForSeries(remote.recordId)
            reminders.delete(remote.recordId)
        }
    }

    private suspend fun restoreSeriesSuccessor(dao: SyncDao, local: ReminderEntity, remote: SyncChange,
        inventory: Map<SyncRevision,SyncEnvelope>): Boolean {
        val id = recoveredId(local.id)
        val root = local.copy(id = id,syncLocalOnly = false)
        val children = occurrences.getForSeries(local.id).filter { validFor(local,it) }.map {
            it.copy(id = ReminderOccurrenceIdentity.id(id,requireNotNull(it.originalDateTime()),it.scheduleEpoch),
                seriesId = id,baseCounter = null,baseDevice = null,localAudit = null)
        }.toMutableList()
        // A device-local once delivery mark is not synchronized. Preserve its
        // open overdue intent (not a second notification) with an exact action.
        val handled = ReminderDates.parseStorage(local.lastHandledLocal)
        if (local.kind == "scheduled" && handled != null && local.explicitlyActive &&
            local.isScheduledSlot(handled) && (local.repeat == "once" || handled.toLocalDate() == LocalDateTime.now().toLocalDate()) &&
            children.none { it.originalDateTime() == handled }) {
            val due = ReminderDates.formatStorage(handled)
            children += dev.mishakov.pockethub.data.ReminderOccurrenceEntity(
                ReminderOccurrenceIdentity.id(id,handled,local.scheduleEpoch),id,due,"moved",
                due,deliveredLocal = due,scheduleEpoch = local.scheduleEpoch)
        }
        if (!successorMatches(root,children,inventory)) return false
        observeDecision(dao,inventory)
        supersedePending(dao,ReminderSyncCollections.REMINDERS,local.id)
        discardSeriesPending(local.id,inventory)
        dao.deleteRecord(ReminderSyncCollections.REMINDERS,local.id)
        acceptExplicitDeletion(remote)
        installSuccessor(root,children,inventory)
        return true
    }

    private suspend fun childDigest(id: String): String {
        val rows = occurrences.getForSeries(id).map { it.copy(localAudit = null).toString() }
        val ids = childIds(id,emptyMap())
        val pending = database.syncDao().pending(Int.MAX_VALUE).filter {
            (it.collection == ReminderSyncCollections.REMINDERS && it.recordId == id) ||
                (it.collection == ReminderSyncCollections.OCCURRENCES && it.recordId in ids)
        }.map { it.toString() }
        return historyDigest((rows + pending).joinToString("\n"))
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
    ): LocalConflictCommit = commitResolution(inventory, delivery, if (keepLocal && expected.remotePayload == null)
        setOf(recordId,recoveredId(recordId)) else setOf(recordId)) { dao ->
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
        if (snapshots != null && delivery != null && stored.remoteChildren != remoteChildDigest(recordId,inventory))
            return@commitResolution ConflictOutcome.STALE
        if (stored.kind == SeriesConflictCodec.QUEUED_DELETE) {
            if (stored.children != null && stored.children != childDigest(recordId)) return@commitResolution ConflictOutcome.STALE
            return@commitResolution if (keepLocal) confirmQueuedDeletion(dao,stored,inventory,remoteChanges)
            else cancelQueuedDeletion(dao, stored, inventory, remoteChanges)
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
            observeDecision(dao,inventory)
            supersedePending(dao,ReminderSyncCollections.REMINDERS,recordId)
            // Preserve independent field stamps from the exact merged state.
            val mergedBase = selected
            dao.saveRecord(mergedBase.asRecord(ReminderSyncCollections.REMINDERS))
            dao.deleteRecord(SnapshotSession.LOCAL, snapshotBaseId(ReminderSyncCollections.REMINDERS, recordId))
            journal.recordLocal(ReminderSyncCollections.REMINDERS, recordId,
                stampFields = true, forceFields = fields) {
                ReminderSyncCodec.encode(chosen)
            }
            applyExplicitSeries(chosen,local,inventory)
            dao.saveRecord(peer.asRecord(SnapshotSession.LOCAL,snapshotBaseId(ReminderSyncCollections.REMINDERS, recordId)))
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
        // Delivery marks and open old firings protect automatic merges, not a
        // conscious choice. The fresh exact displayed root revisions and child
        // inventory have already been revalidated above.
        if (stored.remotePayload == null) {
            if (keepLocal) {
                if (!restoreSeriesSuccessor(dao,local,remote,inventory))
                    return@commitResolution ConflictOutcome.STALE
            } else {
                observeDecision(dao,inventory)
                supersedePending(dao,ReminderSyncCollections.REMINDERS,recordId)
                discardSeriesPending(recordId,inventory)
                dao.deleteRecord(ReminderSyncCollections.REMINDERS,recordId)
                acceptExplicitDeletion(remote)
            }
        } else {
            val actualCurrent = currentChange ?: return@commitResolution ConflictOutcome.STALE
            val changes = remoteChanges + actualCurrent
            val chosen = if (keepLocal) {
                val remoteItem = ReminderSyncCodec.decode(recordId,requireNotNull(merged.payload),merged.schemaVersion)
                val coupled = if (local.kind != remoteItem.kind) mapOf(1 to changes.lastIndex,2 to changes.lastIndex)
                    else mapOf(1 to changes.lastIndex)
                SeriesFieldMerge.merge(changes,coupled).change
            } else merged
            val selected = ReminderSyncCodec.decode(recordId,requireNotNull(chosen.payload),chosen.schemaVersion)
            observeDecision(dao,inventory)
            supersedePending(dao,ReminderSyncCollections.REMINDERS,recordId)
            // Persist a new authoritative schedule revision after observing
            // both displayed versions. Do not restamp unrelated merged fields.
            dao.saveRecord(merged.asRecord(ReminderSyncCollections.REMINDERS))
            dao.deleteRecord(SnapshotSession.LOCAL,snapshotBaseId(ReminderSyncCollections.REMINDERS,recordId))
            val fields = if (local.kind != selected.kind) setOf(1,2) else setOf(1)
            journal.recordLocal(ReminderSyncCollections.REMINDERS,recordId,
                stampFields = true, forceFields = fields) { ReminderSyncCodec.encode(selected) }
            applyExplicitSeries(selected,local,inventory)
            // Future passes recognize the exact cloud version this choice saw.
            dao.saveRecord(remote.asRecord(SnapshotSession.LOCAL,snapshotBaseId(ReminderSyncCollections.REMINDERS,recordId)))
        }
        dao.deleteRecord(ReminderSyncCollections.LOCAL_SERIES_CONFLICT, recordId)
        ConflictOutcome.RESOLVED
    }

    // A held local deletion is still a choice. A conscious confirmation
    // records a new deletion after observing the exact root and all known
    // cloud children, instead of trying to replay the original unverified one.
    private suspend fun confirmQueuedDeletion(dao: SyncDao, expected: SeriesConflictSnapshot,
        inventory: Map<SyncRevision,SyncEnvelope>, changes: List<SyncChange>): ConflictOutcome {
        val id = expected.recordId
        val remote = SeriesFieldMerge.merge(changes).change
        if (remote.payload == null || remote.revision != expected.remoteRevision ||
            remote.payload != expected.remotePayload || reminders.getById(id) != null)
            return ConflictOutcome.STALE
        val review = dao.reviewDeletions(inventory,dao.pending(Int.MAX_VALUE),snapshots != null)
        if (id !in review.series) return ConflictOutcome.STALE
        val children = childIds(id,inventory)
        observeDecision(dao,inventory)
        supersedePending(dao,ReminderSyncCollections.REMINDERS,id)
        discardSeriesPending(id,inventory)
        dao.saveRecord(remote.asRecord(ReminderSyncCollections.REMINDERS))
        dao.deleteRecord(SnapshotSession.LOCAL,snapshotBaseId(ReminderSyncCollections.REMINDERS,id))
        journal.recordLocal(ReminderSyncCollections.REMINDERS,id) {
            occurrences.deleteForSeries(id)
            reminders.delete(id)
            null
        }
        // Deletion review requires exact per-key observed bases for a foreign
        // live root and any foreign live child. The new choice supplies them.
        dao.saveRecord(SeriesFieldMerge.winner(changes).asRecord(SnapshotSession.LOCAL,
            snapshotBaseId(ReminderSyncCollections.REMINDERS,id)))
        for (child in children) {
            val winner = latestOccurrence(inventory,child)?.change ?: continue
            dao.saveRecord(winner.asRecord(SnapshotSession.LOCAL,snapshotBaseId(ReminderSyncCollections.OCCURRENCES,child)))
        }
        dao.deleteRecord(ReminderSyncCollections.LOCAL_SERIES_CONFLICT,id)
        dao.deleteRecord(ReminderSyncCollections.LOCAL_RESTORE_HOLD,id)
        return ConflictOutcome.RESOLVED
    }

    // Accepting a live cloud version explicitly cancels an unpublished local
    // deletion and related queued actions, never changes another series.
    private suspend fun cancelQueuedDeletion(
        dao: SyncDao,
        expected: SeriesConflictSnapshot,
        inventory: Map<SyncRevision, SyncEnvelope>,
        changes: List<SyncChange>
    ): ConflictOutcome {
        val id = expected.recordId
        val remote = SeriesFieldMerge.merge(changes).change
        if (remote.payload == null || remote.revision != expected.remoteRevision ||
            remote.payload != expected.remotePayload || reminders.getById(id) != null)
            return ConflictOutcome.STALE
        val pending = dao.pending(Int.MAX_VALUE)
        val review = dao.reviewDeletions(inventory, pending, snapshots != null)
        if (id !in review.series) return ConflictOutcome.STALE
        val children = childIds(id,inventory)
        val actions = inventory.values.filter {
            it.collection == ReminderSyncCollections.OCCURRENCES && it.change.recordId in children
        }.groupBy { it.change.recordId }.values.map { it.winningEnvelope().change }
        val series = ReminderSyncCodec.decode(id, remote.payload,remote.schemaVersion)
        observeDecision(dao,inventory)
        supersedePending(dao,ReminderSyncCollections.REMINDERS,id)
        discardSeriesPending(id,inventory)
        for (child in children) {
            dao.deleteRecord(ReminderSyncCollections.OCCURRENCES,child)
            dao.deleteRecord(SnapshotSession.LOCAL,snapshotBaseId(ReminderSyncCollections.OCCURRENCES,child))
        }
        occurrences.deleteForSeries(id)
        dao.saveRecord(remote.asRecord(ReminderSyncCollections.REMINDERS))
        dao.deleteRecord(SnapshotSession.LOCAL,snapshotBaseId(ReminderSyncCollections.REMINDERS,id))
        journal.recordLocal(ReminderSyncCollections.REMINDERS,id,stampFields = true,forceFields = setOf(0,1,2)) {
            reminders.save(series)
            ReminderSyncCodec.encode(series)
        }
        dao.saveRecord(SeriesFieldMerge.winner(changes).asRecord(SnapshotSession.LOCAL,
            snapshotBaseId(ReminderSyncCollections.REMINDERS,id)))
        // Restore only current cloud actions; an invalid, still-open old slot
        // is explicitly cancelled rather than silently resurrected.
        applyExplicitSeries(series,series,inventory)
        for (action in actions) {
            val entity = action.payload?.let { ReminderOccurrenceCodec.decode(action.recordId,it,action.schemaVersion) }
            if (entity != null && !validFor(series,entity) && entity.stateValue()?.isDeliverable == true) continue
            applyOccurrenceRemoteLocked(action, retireInvalidSlot = true)
        }
        dao.deleteRecord(ReminderSyncCollections.LOCAL_SERIES_CONFLICT, id)
        dao.deleteRecord(ReminderSyncCollections.LOCAL_RESTORE_HOLD, id)
        return ConflictOutcome.RESOLVED
    }

    private data class ExcludedReview(val snapshot: SyncConflictSnapshot?, val applied: Boolean = false)

    /** The current schedule excludes this old slot; a closed journal fact
     * has no projection into the current plan. Every visible distinct older
     * action must have a real causal closure or await explicit review. */
    private suspend fun excludedTerminalReview(
        id: String, parent: ReminderEntity?, inventory: Map<SyncRevision,SyncEnvelope>, allowBaseline: Boolean
    ): ExcludedReview? {
        if (parent == null || parent.syncLocalOnly || parent.kind != "scheduled") return null
        val dao = database.syncDao()
        if (dao.record(ReminderSyncCollections.LOCAL_RESTORE_HOLD,parent.id)!=null ||
            dao.record(ReminderSyncCollections.LOCAL_SERIES_CONFLICT,parent.id)!=null) return null
        if (dao.pending(Int.MAX_VALUE).any {
                it.collection == ReminderSyncCollections.REMINDERS && it.recordId == parent.id ||
                    it.collection == ReminderSyncCollections.OCCURRENCES && it.recordId == id
            }) return null
        if (occurrences.getById(id)?.stateValue()?.isDeliverable == true) return null
        val heads = snapshots?.excludedSlotHeads(id) ?: return null
        val raw = heads.flatten().distinctBy { it.revision }
        if (raw.isEmpty()) return null
        val record = dao.record(ReminderSyncCollections.OCCURRENCES,id)
        val accepted = record?.envelope() ?: raw.filter(::terminalOccurrence).maxByOrNull { it.revision } ?: return null
        if (!terminalOccurrence(accepted) || raw.any { !sameWireSlot(it,accepted) }) return null
        val acceptedPresent = accepted in raw
        val action = requireNotNull(occurrenceOf(accepted))
        val original = action.originalDateTime() ?: return null
        val today = LocalDateTime.now().toLocalDate()
        if (action.seriesId != parent.id || action.scheduleEpoch != parent.scheduleEpoch ||
            parent.isScheduledSlot(original) || original.toLocalDate() >= today ||
            action.effectiveDateTime()?.toLocalDate()?.let { it >= today } == true) return null
        val current = currentOccurrenceVariants(raw)
        val unproved = current.filter { !terminalBranchCovered(it,accepted,raw) }
        // Missing slot in a verified sparse head is not a competing variant.
        // The accepted exact envelope must still exist and every retained
        // current author variant must agree; unreadable heads never reach here.
        val consensus = current.all { sameOccurrenceDecision(it,accepted) }
        val hasOrigin = action.baseCounter != null && action.baseDevice != null
        // A recurring legacy slot with no accepted local baseline and no
        // origin is not automatically adjudicated by its cloud consensus.
        // Only a later actual terminal confirmation can settle that case.
        // Preserve the established inert once-only reception and existing
        // real causal/accepted-baseline paths.
        val confirmedOrigin = confirmedLegacyTerminalHistory(accepted,raw) != null || raw.any { origin ->
            action.baseCounter == origin.revision.counter && action.baseDevice == origin.revision.deviceId &&
                origin.revision.counter < accepted.revision.counter && sameWireSlot(origin,accepted) &&
                terminalBranchCovered(origin,accepted,raw)
        }
        val unacceptedHistorical = record == null && parent.repeat != "once" &&
            accepted.change.schemaVersion == 1 && action.scheduleEpoch == null &&
            consensus && !confirmedOrigin
        if (!unacceptedHistorical && acceptedPresent && unproved.isEmpty() && (hasOrigin || consensus || current.any { !sameOccurrenceDecision(it,accepted) })) {
            val received = record == null && allowBaseline &&
                applyOccurrenceRemoteLocked(accepted.change,retireInvalidSlot=true) == ChangeRelation.NEWER
            return ExcludedReview(null,received)
        }
        if (record == null && !unacceptedHistorical) {
            if (!allowBaseline) return null
            // This is an immutable, verified closed cloud fact, not a new
            // user choice. Preserve it as the review baseline, not a projection.
            dao.saveRecord(accepted.change.asRecord(ReminderSyncCollections.OCCURRENCES))
        }
        // Show all current semantic alternatives, not just a Lamport winner.
        // Identical variants are represented once; every exact envelope is
        // covered by the fingerprint and adjudicated in one transaction.
        val variants = mutableListOf<SyncEnvelope>()
        for (row in current.asReversed()) {
            if (!sameOccurrenceDecision(row,accepted) && variants.none { sameOccurrenceDecision(it,row) }) variants += row
        }
        val first = variants.firstOrNull() ?: accepted
        val parentDigest = historyDigest(parentSignature(parent.id,inventory)+"\\n"+raw.sortedBy { it.revision }.joinToString("|")+"\\n"+consensus+"|unaccepted="+unacceptedHistorical)
        val previous = dao.record(ReminderSyncCollections.LOCAL_CONFLICT,id)?.payload?.let {
            runCatching { SyncConflictCodec.decode(id,it) }.getOrNull()
        }
        val entries = variants.map { HistoricalOccurrenceVariant(it.change.payload,it.revision.counter,it.revision.deviceId,it.change.schemaVersion) }
        val snapshot = SyncConflictSnapshot(id,requireNotNull(accepted.change.payload),accepted.revision.counter,accepted.revision.deviceId,
            first.change.payload,first.revision.counter,first.revision.deviceId,
            if (previous != null && previous.parent == parentDigest && previous.historicalVariants == entries) previous.detectedAt else System.currentTimeMillis(),
            action.changedLocal,occurrenceOf(first)?.changedLocal,parentDigest,entries,unacceptedHistorical)
        return ExcludedReview(snapshot)
    }

    private suspend fun reconcileConflictsLocked(
        dao: SyncDao,
        conflicts: Set<String>,
        pending: Map<String, SyncOutboxEntity>,
        remote: Map<String, SyncChange>,
        inventory: Map<SyncRevision,SyncEnvelope>,
        historical: Map<String,SyncConflictSnapshot> = emptyMap()
    ) {
        val existing = dao.conflicts().associateBy { it.recordId }
        val detected = mutableSetOf<String>()
        for (id in conflicts) {
            historical[id]?.let { snapshot ->
                dao.saveRecord(SyncRecordEntity(ReminderSyncCollections.LOCAL_CONFLICT,id,snapshot.remoteCounter,snapshot.remoteDevice,SyncConflictCodec.encode(snapshot),1))
                detected.add(id)
            }
            if (id in historical) continue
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
                remoteChanged = remoteAction?.changedLocal,
                parent = localAction?.let { parentSignature(it.seriesId,inventory) }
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

    private suspend fun resolveExcludedTerminal(
        dao: SyncDao, stored: SyncConflictSnapshot, keepLocal: Boolean,
        expected: SyncConflictExpectation, inventory: Map<SyncRevision,SyncEnvelope>
    ): ConflictOutcome {
        val id=stored.recordId
        if (stored.expectation != expected.copy(historicalChoice=null)) return ConflictOutcome.STALE
        val record=dao.record(ReminderSyncCollections.OCCURRENCES,id)
        if (stored.unacceptedHistorical && record != null || !stored.unacceptedHistorical && record == null)
            return ConflictOutcome.STALE
        val heads=snapshots?.excludedSlotHeads(id) ?: return ConflictOutcome.STALE
        val raw=heads.flatten().distinctBy { it.revision }
        val accepted=record?.envelope() ?: raw.singleOrNull {
            it.revision == SyncRevision(stored.localCounter,stored.localDevice) &&
                it.change.payload == stored.localPayload && terminalOccurrence(it)
        } ?: return ConflictOutcome.STALE
        val local=occurrenceOf(accepted) ?: return ConflictOutcome.STALE
        val root=reminders.getById(local.seriesId) ?: return ConflictOutcome.STALE
        val fresh=excludedTerminalReview(id,root,inventory,allowBaseline=false)?.snapshot ?: return ConflictOutcome.STALE
        if (fresh.expectation != stored.expectation) return ConflictOutcome.STALE
        val variants=stored.historicalVariants ?: return ConflictOutcome.STALE
        if (stored.unacceptedHistorical && (!keepLocal || variants.isNotEmpty())) return ConflictOutcome.STALE
        val selected = if (keepLocal) accepted else {
            val choice=expected.historicalChoice ?: variants.firstOrNull()?.let { SyncRevision(it.counter,it.device) }
            variants.singleOrNull { SyncRevision(it.counter,it.device)==choice }?.envelope(id)
                ?: return ConflictOutcome.STALE
        }
        val chosen=occurrenceOf(selected) ?: return ConflictOutcome.STALE
        val detached = if (chosen.stateValue()?.isDeliverable == true) {
            val due=chosen.effectiveDateTime() ?: return ConflictOutcome.STALE
            val successorId=recoveredSlotId(id)
            val dueLocal=ReminderDates.formatStorage(due)
            val overdue=!due.isAfter(LocalDateTime.now())
            val successor=ReminderEntity(successorId,root.title,dueLocal,"once",true,null,null,
                lastHandledLocal=if(overdue) dueLocal else null,explicitlyActive=true,scheduleEpoch=chosen.scheduleEpoch)
            val action=chosen.copy(id=ReminderOccurrenceIdentity.id(successorId,due,chosen.scheduleEpoch),seriesId=successorId,
                originalSlot=dueLocal,effectiveLocal=dueLocal,deliveredLocal=if(overdue) dueLocal else null,
                baseCounter=null,baseDevice=null,localAudit=null)
            if (!successorMatches(successor,listOf(action),inventory)) return ConflictOutcome.STALE
            successor to action
        } else null
        val closure=if(detached==null) chosen else local.copy(state="skipped",effectiveLocal=null)
        val desired=SyncEnvelope(ReminderSyncCollections.OCCURRENCES,
            SyncChange(id,accepted.revision,ReminderOccurrenceCodec.encode(closure),accepted.change.schemaVersion))
        val targets=(currentOccurrenceVariants(raw)+accepted).distinctBy { it.revision }
            .filter { !sameOccurrenceDecision(it,desired) }.ifEmpty { listOf(accepted) }
        observeDecision(dao,inventory)
        val collection=ReminderSyncCollections.OCCURRENCES
        dao.deleteRecord(SnapshotSession.LOCAL,snapshotBaseId(collection,id))
        for(target in targets.sortedBy { it.revision }) {
            val witness=closure.copy(deliveredLocal=null,localAudit=null,baseCounter=target.revision.counter,
                baseDevice=target.revision.deviceId,changedLocal=ReminderDates.formatStorage(LocalDateTime.now()))
            journal.recordLocal(collection,id) {
                occurrences.delete(id)
                ReminderOccurrenceCodec.encode(witness)
            }
        }
        dao.saveRecord(accepted.change.asRecord(SnapshotSession.LOCAL,snapshotBaseId(collection,id)))
        detached?.let { (successor,action) -> installSuccessor(successor,listOf(action),inventory) }
        dao.deleteRecord(ReminderSyncCollections.LOCAL_CONFLICT,id)
        return ConflictOutcome.RESOLVED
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
            .getOrNull()?.let { setOf(it,recoveredSlotId(recordId)) }.orEmpty()
    ) { dao ->
        val stored = dao.record(ReminderSyncCollections.LOCAL_CONFLICT, recordId)
            ?.payload
            ?.let { raw -> runCatching { SyncConflictCodec.decode(recordId, raw) }.getOrNull() }
            ?: return@commitResolution ConflictOutcome.MISSING
        if (stored.historicalVariants != null) return@commitResolution resolveExcludedTerminal(dao,stored,keepLocal,expected,inventory)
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
        val localAction = runCatching { ReminderOccurrenceCodec.decode(recordId,stored.localPayload) }
            .getOrNull() ?: return@commitResolution ConflictOutcome.STALE
        if ((stored.parent != null || snapshots != null && delivery != null) &&
            stored.parent != parentSignature(localAction.seriesId,inventory)) return@commitResolution ConflictOutcome.STALE
        val selected = if (keepLocal) localAction else stored.remotePayload?.let {
            ReminderOccurrenceCodec.decode(recordId,it,remote.schemaVersion)
        }
        val root = reminders.getById(localAction.seriesId)
        val belongs = root != null && !root.syncLocalOnly && validFor(root,localAction)
        val currentRow = occurrences.getById(recordId)
        // An explicit open action whose old original slot is no longer part
        // of the current series keeps its chosen effective time as a separate
        // deterministic one-off. This never changes the current series.
        val detached = if (!belongs && selected?.stateValue()?.isDeliverable == true) {
            val name = root?.title ?: inventory.values.filter { it.collection == ReminderSyncCollections.REMINDERS &&
                it.change.recordId == localAction.seriesId && it.change.payload != null }
                .maxByOrNull { it.revision }?.change?.let {
                    ReminderSyncCodec.decode(it.recordId,requireNotNull(it.payload),it.schemaVersion).title
                } ?: return@commitResolution ConflictOutcome.STALE
            val due = selected.effectiveDateTime() ?: return@commitResolution ConflictOutcome.STALE
            val id = recoveredSlotId(recordId)
            val dueLocal = ReminderDates.formatStorage(due)
            val overdue = !due.isAfter(LocalDateTime.now())
            val successor = ReminderEntity(id,name,dueLocal,"once",true,null,null,
                lastHandledLocal = if (overdue) dueLocal else null,explicitlyActive = true,
                scheduleEpoch = selected.scheduleEpoch)
            val action = selected.copy(id = ReminderOccurrenceIdentity.id(id,due,selected.scheduleEpoch),
                seriesId = id, originalSlot = dueLocal, effectiveLocal = dueLocal,
                deliveredLocal = if (overdue) dueLocal else null, baseCounter = null,baseDevice = null,localAudit = null)
            if (!successorMatches(successor,listOf(action),inventory)) return@commitResolution ConflictOutcome.STALE
            successor to action
        } else null
        observeDecision(dao,inventory)
        val collection = ReminderSyncCollections.OCCURRENCES
        supersedePending(dao,collection,recordId)
        dao.saveRecord(remote.asRecord(collection))
        dao.deleteRecord(SnapshotSession.LOCAL,snapshotBaseId(collection,recordId))
        // On a valid current slot, the selected version is recorded as a NEW
        // revision. For a removed slot only its terminal closure survives.
        if (selected == null && belongs) {
            journal.recordLocal(collection,recordId) {
                occurrences.delete(recordId)
                if (root?.repeat == "once" && currentRow?.deliveredLocal != null &&
                    ReminderDates.parseStorage(currentRow.deliveredLocal)?.isAfter(LocalDateTime.now()) == false)
                    reminders.closeOnce(root.id,localAction.originalSlot)
                null
            }
        } else {
            val chosen = if (belongs || selected?.stateValue()?.isDeliverable == false) selected
                else localAction.copy(state = "skipped",effectiveLocal = null)
            val entity = (chosen ?: localAction.copy(state = "skipped",effectiveLocal = null)).copy(
                deliveredLocal = if (chosen?.stateValue()?.isDeliverable == true && currentRow?.effectiveLocal == chosen.effectiveLocal)
                    currentRow?.deliveredLocal else null,
                localAudit = null,baseCounter = remote.revision.counter,baseDevice = remote.revision.deviceId,
                changedLocal = ReminderDates.formatStorage(LocalDateTime.now()))
            journal.recordLocal(collection,recordId) {
                if (belongs || root?.kind == "scheduled" && root.scheduleEpoch == entity.scheduleEpoch &&
                    entity.stateValue()?.isDeliverable == false) occurrences.save(entity)
                else occurrences.delete(recordId)
                if (belongs && root?.repeat == "once") {
                    if (entity.stateValue()?.isDeliverable == true) reminders.reopenOnce(root.id)
                    else reminders.closeOnce(root.id,entity.originalSlot)
                }
                ReminderOccurrenceCodec.encode(entity)
            }
        }
        dao.saveRecord(remote.asRecord(SnapshotSession.LOCAL,snapshotBaseId(collection,recordId)))
        detached?.let { (successor,action) -> installSuccessor(successor,listOf(action),inventory) }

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
                if (knownHistoryConflicts(dao.records(), dao.pending(Int.MAX_VALUE), inventory, snapshots, historyProtection(dao)).isNotEmpty())
                    throw IncompleteCloudHistory()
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
        return sameAction(local,remote)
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
        return occurrences.getById(change.recordId)?.seriesId ?: database.syncDao()
            .record(ReminderSyncCollections.OCCURRENCES,change.recordId)?.payload?.let {
                ReminderOccurrenceCodec.decode(change.recordId,it).seriesId
            }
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
