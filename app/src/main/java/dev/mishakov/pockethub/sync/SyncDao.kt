package dev.mishakov.pockethub.sync

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query

@Dao
internal interface SyncDao {
    @Query("SELECT * FROM sync_connection WHERE id = 1")
    suspend fun connection(): SyncConnectionEntity?

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun bindConnection(connection: SyncConnectionEntity)

    @Query("DELETE FROM sync_connection WHERE id = 1 AND spaceId = :spaceId")
    suspend fun unbind(spaceId: String): Int

    @Query("DELETE FROM sync_records")
    suspend fun forgetRecords()

    @Query("DELETE FROM sync_clock")
    suspend fun forgetClock()

    @Query("SELECT * FROM sync_clock WHERE id = 1")
    suspend fun clock(): SyncClockEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun saveClock(clock: SyncClockEntity)

    @Query("SELECT * FROM sync_records WHERE collection = :collection AND recordId = :recordId")
    suspend fun record(collection: String, recordId: String): SyncRecordEntity?

    @Query("SELECT accepted.* FROM sync_records AS accepted " +
        "INNER JOIN reminder_occurrences AS occurrence ON occurrence.id = accepted.recordId " +
        "WHERE accepted.collection = 'reminder_occurrences' AND accepted.recordId > :afterId " +
        "AND accepted.schemaVersion = 1 AND accepted.payload IS NOT NULL " +
        "AND occurrence.state IN ('moved', 'snoozed') " +
        "AND NOT EXISTS (SELECT 1 FROM sync_outbox AS pending WHERE pending.deviceId = accepted.deviceId AND pending.counter = accepted.counter) " +
        "AND NOT EXISTS (SELECT 1 FROM sync_records AS unresolved WHERE " +
        "(unresolved.collection = 'local_conflict' AND unresolved.recordId = occurrence.id) OR " +
        "(unresolved.collection = 'local_series_conflict' AND unresolved.recordId = occurrence.seriesId)) " +
        "ORDER BY accepted.recordId LIMIT :limit")
    suspend fun acceptedAuditPage(afterId: String, limit: Int): List<SyncRecordEntity>

    @Query("SELECT * FROM sync_records WHERE collection NOT IN ('local_occurrence_base', 'local_conflict', 'local_series_conflict') ORDER BY collection, recordId")
    suspend fun records(): List<SyncRecordEntity>

    @Query("SELECT * FROM sync_records WHERE collection IN ('local_conflict', 'local_series_conflict') ORDER BY collection, recordId")
    fun observeConflicts(): kotlinx.coroutines.flow.Flow<List<SyncRecordEntity>>

    @Query("SELECT * FROM sync_records WHERE collection = 'local_conflict' ORDER BY recordId")
    suspend fun conflicts(): List<SyncRecordEntity>

    @Query("SELECT * FROM sync_records WHERE collection = 'local_series_conflict' ORDER BY recordId")
    suspend fun seriesConflicts(): List<SyncRecordEntity>

    @Query("DELETE FROM sync_records WHERE collection = :collection AND recordId = :recordId")
    suspend fun deleteRecord(collection: String, recordId: String): Int

    @Query("DELETE FROM sync_outbox WHERE collection = :collection AND recordId = :recordId")
    suspend fun deleteOutbox(collection: String, recordId: String): Int

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun saveRecord(record: SyncRecordEntity)

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun enqueue(change: SyncOutboxEntity)

    @Query("SELECT EXISTS(SELECT 1 FROM sync_outbox WHERE deviceId = :device AND counter = :counter)")
    suspend fun hasPendingRevision(device: String, counter: Long): Boolean

    @Query("SELECT * FROM sync_outbox ORDER BY counter, deviceId LIMIT :limit")
    suspend fun pending(limit: Int): List<SyncOutboxEntity>

    @Query("SELECT * FROM sync_outbox WHERE deviceId = :device AND counter > :after ORDER BY counter")
    suspend fun pendingAfter(device: String, after: Long): List<SyncOutboxEntity>

    @Query("SELECT * FROM sync_records WHERE collection = 'local_occurrence_base' AND recordId LIKE 'resolution:%'")
    suspend fun conflictDeliveries(): List<SyncRecordEntity>

    // An accepted series deletion can retire many more than 999 occurrences.
    // No bound parameter per retired row: older Android SQLite limits those.
    @Query("SELECT * FROM sync_records WHERE collection = 'local_occurrence_base' AND recordId LIKE 'resolution:%'")
    fun observeConflictDelivery(): kotlinx.coroutines.flow.Flow<List<SyncRecordEntity>>

    @Query("DELETE FROM sync_records WHERE collection = 'local_occurrence_base' AND recordId LIKE 'resolution:%' AND recordId IN " +
        "(SELECT recordId FROM sync_records WHERE collection = 'local_occurrence_base' AND recordId LIKE 'resolution:%' " +
        "AND payload NOT LIKE '%:QUEUED' AND payload NOT LIKE '%:RETRY' ORDER BY counter DESC LIMIT -1 OFFSET 64)")
    suspend fun pruneConflictDeliveryReceipts()

    @Query("SELECT COALESCE(MAX(counter), 0) FROM sync_outbox")
    fun pendingCounter(): kotlinx.coroutines.flow.Flow<Long>

    @Query("DELETE FROM sync_outbox WHERE deviceId = :deviceId AND counter = :counter")
    suspend fun acknowledge(deviceId: String, counter: Long): Int
}
