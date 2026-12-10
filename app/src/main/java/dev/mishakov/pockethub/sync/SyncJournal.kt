package dev.mishakov.pockethub.sync

import androidx.room.withTransaction
import dev.mishakov.pockethub.data.ReminderDatabase
import java.util.UUID

internal class SyncJournal(private val database: ReminderDatabase) {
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
