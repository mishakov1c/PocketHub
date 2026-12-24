package dev.mishakov.pockethub.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface ReminderDao {
    @Query("SELECT * FROM reminders ORDER BY active DESC, dueLocal ASC, title COLLATE NOCASE ASC")
    fun observeAll(): Flow<List<ReminderEntity>>

    @Query("SELECT * FROM reminders ORDER BY id")
    suspend fun getAllForBackup(): List<ReminderEntity>

    @Query("""
        SELECT * FROM reminders WHERE active = 1 AND kind = 'scheduled' AND dueLocal IS NOT NULL AND NOT EXISTS (
            SELECT 1 FROM sync_records WHERE collection = 'local_restore_hold' AND recordId = reminders.id
        )
    """)
    suspend fun getActive(): List<ReminderEntity>

    @Query("SELECT * FROM reminders WHERE id = :id")
    suspend fun getById(id: String): ReminderEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun save(item: ReminderEntity)

    @Query("""
        UPDATE reminders SET
            explicitlyActive = :active,
            active = CASE WHEN repeat = 'once' AND lastHandledLocal IS NOT NULL THEN 0 ELSE :active END
        WHERE id = :id AND kind = 'scheduled'
    """)
    suspend fun setActive(id: String, active: Boolean)

    @Query("DELETE FROM reminders WHERE id = :id")
    suspend fun delete(id: String)

    // A skipped once-only occurrence is terminal without pretending it was
    // delivered. explicitlyActive stays as the user's explicit intent.
    @Query("""
        UPDATE reminders SET lastHandledLocal = :slot, active = 0
        WHERE id = :id AND kind = 'scheduled' AND repeat = 'once'
            AND (lastHandledLocal IS NULL OR lastHandledLocal <= :slot)
    """)
    suspend fun closeOnce(id: String, slot: String): Int

    // A synchronized snooze/move of a delivered once-only occurrence must become
    // deliverable again on every device where the user still keeps it enabled.
    @Query("""
        UPDATE reminders SET active = 1
        WHERE id = :id AND kind = 'scheduled' AND repeat = 'once' AND explicitlyActive = 1
    """)
    suspend fun reopenOnce(id: String): Int

    // Atomic guard against duplicate broadcast delivery and concurrent edits.
    // For once-only reminders we turn activity off after recording the occurrence.
    @Query("""
        UPDATE reminders SET
            lastHandledLocal = :slot,
            active = CASE WHEN repeat = 'once' THEN 0 ELSE active END
        WHERE id = :id AND kind = 'scheduled' AND active = 1 AND dueLocal = :dueLocal
            AND (lastHandledLocal IS NULL OR lastHandledLocal < :slot)
    """)
    suspend fun markHandled(id: String, dueLocal: String, slot: String): Int
}
