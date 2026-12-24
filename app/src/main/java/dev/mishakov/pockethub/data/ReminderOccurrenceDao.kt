package dev.mishakov.pockethub.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

// The Android UI and scheduler never need the full sequence of closed
// repeat slots. Keep today's and future closures and the latest past one
// for stale action protection. Moves with an old original date stay live.
private const val CURRENT_SLOTS = """
    SELECT slot.* FROM reminder_occurrences slot
    LEFT JOIN (
        SELECT seriesId, scheduleEpoch, MAX(originalSlot) AS lastClosed
        FROM reminder_occurrences
        WHERE state IN ('completed', 'skipped') AND originalSlot < :today
            AND (effectiveLocal IS NULL OR effectiveLocal < :today)
        GROUP BY seriesId, scheduleEpoch
    ) past ON past.seriesId = slot.seriesId AND past.scheduleEpoch IS slot.scheduleEpoch
    WHERE slot.state NOT IN ('completed', 'skipped')
        OR slot.originalSlot >= :today OR slot.effectiveLocal >= :today
        OR slot.originalSlot = past.lastClosed
        OR slot.seriesId IN (SELECT id FROM reminders WHERE repeat = 'once')
    ORDER BY slot.seriesId, slot.originalSlot
"""

@Dao
interface ReminderOccurrenceDao {
    @Query(CURRENT_SLOTS)
    fun observeCurrent(today: String): Flow<List<ReminderOccurrenceEntity>>

    @Query(CURRENT_SLOTS)
    suspend fun currentSlots(today: String): List<ReminderOccurrenceEntity>

    @Query("""
        SELECT EXISTS(SELECT 1 FROM reminder_occurrences
            WHERE seriesId = :seriesId AND scheduleEpoch IS :epoch AND state IN ('completed', 'skipped')
                AND originalSlot >= :slot AND originalSlot < :today)
    """)
    suspend fun closedThrough(seriesId: String, slot: String, today: String, epoch: String? = null): Boolean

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
