package dev.mishakov.pockethub.sync

import androidx.room.withTransaction
import dev.mishakov.pockethub.data.ReminderDatabase
import java.util.UUID

internal fun snapshotBaseId(collection: String, id: String) = "base:$collection:$id"

internal class SyncJournal(private val database: ReminderDatabase) {
    /** Apply a remote revision without echoing it into the local outbox. */
    suspend fun applyRemote(
        collection: String,
        change: SyncChange,
        mutation: suspend (String?) -> Unit
    ): ChangeRelation = database.withTransaction {
        require(collection.isNotBlank())
        val dao = database.syncDao()
        val clock = dao.clock() ?: SyncClockEntity(deviceId = UUID.randomUUID().toString(), counter = 0)
        val previous = dao.record(collection, change.recordId)
        val relation = previous?.let {
            val current = SyncChange(it.recordId, SyncRevision(it.counter, it.deviceId), it.payload, it.schemaVersion)
            if (collection == ReminderSyncCollections.REMINDERS) change.seriesRelationTo(current)
            else change.relationTo(current)
        } ?: ChangeRelation.NEWER
        require(relation != ChangeRelation.INCONSISTENT) { "Conflicting payload for identical revision" }
        if (relation == ChangeRelation.NEWER) {
            // Reserve the incoming revision before the mutation so derived local
            // changes (for example occurrence tombstones) sort after it.
            dao.saveClock(clock.copy(counter = maxOf(clock.counter, change.revision.counter)))
            mutation(change.payload)
            dao.saveRecord(SyncRecordEntity(collection, change.recordId, change.revision.counter,
                change.revision.deviceId, change.payload, change.schemaVersion))
        }
        val latestClock = dao.clock() ?: clock
        dao.saveClock(latestClock.copy(counter = maxOf(latestClock.counter, change.revision.counter)))
        relation
    }

    /** The last known revision of a record, used as the causal origin. */
    suspend fun localBase(collection: String, recordId: String): SyncRevision? =
        database.syncDao().record(collection, recordId)?.let { SyncRevision(it.counter, it.deviceId) }

    /** The domain mutation and its outbox entry commit or roll back together. */
    suspend fun recordLocal(
        collection: String,
        recordId: String,
        stampFields: Boolean = false,
        forceFields: Set<Int> = emptySet(),
        mutation: suspend () -> String?
    ): SyncChange = database.withTransaction {
        require(collection.isNotBlank())
        require(recordId.isNotBlank())
        val dao = database.syncDao()
        val clock = dao.clock() ?: SyncClockEntity(deviceId = UUID.randomUUID().toString(), counter = 0)
        val previous = dao.record(collection, recordId)
        // Preserve the last foreign revision while offline edits replace the
        // current row. Local metadata never enters the outbox or cloud history.
        if (collection == ReminderSyncCollections.OCCURRENCES &&
            previous != null && previous.deviceId != clock.deviceId
        ) {
            dao.saveRecord(previous.copy(collection = ReminderSyncCollections.LOCAL_OCCURRENCE_BASE, payload = null))
        }
        // Freeze the base of the first unacknowledged edit. It survives a
        // restart and never becomes a cloud revision.
        if (previous != null && dao.connection() != null) {
            val base = snapshotBaseId(collection, recordId)
            if (dao.record(SnapshotSession.LOCAL, base) == null) {
                dao.saveRecord(previous.copy(collection = SnapshotSession.LOCAL, recordId = base))
            }
        }
        val revision = SyncRevision.next(clock.counter, previous?.counter ?: 0, clock.deviceId)
        // Reserve this revision before the mutation so derived local changes
        // sort after it and never reuse its outbox counter.
        dao.saveClock(clock.copy(counter = revision.counter))
        val payload = mutation()
        // The journal also accepts opaque legacy payloads; schema inference is
        // specific to structured domain documents. SyncChange still rejects blank
        // payloads and the real reminder wire parser validates every JSON record.
        val jsonDocument = payload?.trimStart()?.startsWith("{") == true
        val schema = when {
            payload != null && jsonDocument && collection == ReminderSyncCollections.REMINDERS -> ReminderSyncCodec.schema(payload)
            payload != null && jsonDocument && collection == ReminderSyncCollections.OCCURRENCES -> ReminderOccurrenceCodec.schema(payload)
            previous != null -> previous.schemaVersion
            else -> 1
        }
        val raw = SyncChange(recordId, revision, payload, schema)
        val change = if (stampFields) SeriesFieldMerge.stamp(raw, previous?.let {
            SyncChange(it.recordId, SyncRevision(it.counter, it.deviceId), it.payload, it.schemaVersion)
        }, forceFields) else raw
        dao.saveRecord(SyncRecordEntity(collection, recordId, revision.counter, revision.deviceId, change.payload, change.schemaVersion))
        // The mutation may journal derived changes (for example occurrence
        // tombstones). Never lower the clock they already advanced.
        val latestClock = dao.clock() ?: clock
        dao.saveClock(latestClock.copy(counter = maxOf(latestClock.counter, revision.counter)))
        val row = SyncOutboxEntity(revision.deviceId, revision.counter, collection, recordId, change.payload, change.schemaVersion)
        // A due/accepted event may race readiness even though interactive
        // edits are frozen. Persist it and withdraw the old readiness proof.
        val binding = dao.connection()
        if (binding == null && schema == 2) {
            dao.saveRecord(SyncRecordEntity(SnapshotSession.LOCAL, heldInboxKey(collection, recordId),
                revision.counter, revision.deviceId, null, 3))
            if (collection == ReminderSyncCollections.REMINDERS) {
                // Include legacy child queue entries for this unbound root; no
                // dated ghost or action can reach a v2 peer before activation.
                for (child in dao.pending(Int.MAX_VALUE)) {
                    if (child.collection == ReminderSyncCollections.OCCURRENCES &&
                        child.payload?.let { ReminderOccurrenceCodec.decode(child.recordId, it).seriesId } == recordId) {
                        dao.saveRecord(SyncRecordEntity(SnapshotSession.LOCAL,
                            heldInboxKey(child.collection, child.recordId), revision.counter, revision.deviceId, null, 3))
                    }
                }
            }
        } else if (binding != null) {
            val state = dao.inboxLocalState(binding.spaceId)
            if (state.prepared != null && state.active == null && state.readyIntent) {
                dao.saveInboxLocalState(binding.spaceId, state.copy(withdrawing = true))
            }
        }
        dao.enqueue(row)
        if (row.payload == null) dao.saveRecord(row.deletionOrigin())
        change
    }
}
