package dev.mishakov.pockethub.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface ReminderOccurrenceDao {
    @Query("SELECT * FROM reminder_occurrences ORDER BY seriesId ASC, originalSlot ASC")
    fun observeAll(): Flow<List<ReminderOccurrenceEntity>>

    @Query("SELECT * FROM reminder_occurrences ORDER BY seriesId ASC, originalSlot ASC")
    suspend fun getAll(): List<ReminderOccurrenceEntity>

    @Query("SELECT * FROM reminder_occurrences WHERE seriesId = :seriesId ORDER BY originalSlot ASC")
    suspend fun getForSeries(seriesId: String): List<ReminderOccurrenceEntity>

    @Query("SELECT * FROM reminder_occurrences WHERE id = :id")
    suspend fun getById(id: String): ReminderOccurrenceEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun save(item: ReminderOccurrenceEntity)

    @Query("DELETE FROM reminder_occurrences WHERE seriesId = :seriesId")
    suspend fun deleteForSeries(seriesId: String): Int

    @Query("DELETE FROM reminder_occurrences WHERE id = :id")
    suspend fun delete(id: String): Int

    // Atomic local delivery guard; a skipped occurrence is never marked delivered.
    @Query("""
        UPDATE reminder_occurrences SET deliveredLocal = :deliveredLocal
        WHERE id = :id AND deliveredLocal IS NULL AND state IN ('snoozed', 'moved')
    """)
    suspend fun markDelivered(id: String, deliveredLocal: String): Int
}
