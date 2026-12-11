package dev.mishakov.pockethub.sync

import androidx.room.withTransaction
import dev.mishakov.pockethub.data.ReminderDatabase
import java.util.UUID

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
            change.relationTo(SyncChange(it.recordId, SyncRevision(it.counter, it.deviceId),
                it.payload, it.schemaVersion))
        } ?: ChangeRelation.NEWER
        require(relation != ChangeRelation.INCONSISTENT) { "Conflicting payload for identical revision" }
        if (relation == ChangeRelation.NEWER) {
            mutation(change.payload)
            dao.saveRecord(SyncRecordEntity(collection, change.recordId, change.revision.counter,
                change.revision.deviceId, change.payload, change.schemaVersion))
        }
        dao.saveClock(clock.copy(counter = maxOf(clock.counter, change.revision.counter)))
        relation
    }

    /** The domain mutation and its outbox entry commit or roll back together. */
    suspend fun recordLocal(
        collection: String,
        recordId: String,
        mutation: suspend () -> String?
    ): SyncChange = database.withTransaction {
        require(collection.isNotBlank())
        require(recordId.isNotBlank())
        val dao = database.syncDao()
        val clock = dao.clock() ?: SyncClockEntity(deviceId = UUID.randomUUID().toString(), counter = 0)
        val previous = dao.record(collection, recordId)
        val revision = SyncRevision.next(clock.counter, previous?.counter ?: 0, clock.deviceId)
        val change = SyncChange(recordId, revision, mutation())
        dao.saveClock(clock.copy(counter = revision.counter))
        dao.saveRecord(SyncRecordEntity(collection, recordId, revision.counter, revision.deviceId, change.payload, change.schemaVersion))
        dao.enqueue(SyncOutboxEntity(revision.deviceId, revision.counter, collection, recordId, change.payload, change.schemaVersion))
        change
    }
}
