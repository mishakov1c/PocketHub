package dev.mishakov.pockethub.data.timer

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface TimerDao {
    @Query("SELECT * FROM timer_sessions ORDER BY startedElapsedMs ASC")
    fun observeSessions(): Flow<List<TimerSessionEntity>>

    @Query("SELECT * FROM timer_sessions ORDER BY startedElapsedMs ASC")
    suspend fun getSessions(): List<TimerSessionEntity>

    @Query("SELECT * FROM timer_sessions WHERE kind = :kind LIMIT 1")
    suspend fun getSessionByKind(kind: String): TimerSessionEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun saveSession(entity: TimerSessionEntity)

    @Query("DELETE FROM timer_sessions WHERE id = :id")
    suspend fun deleteSession(id: String)

    @Query("DELETE FROM timer_sessions WHERE kind = :kind")
    suspend fun deleteSessionsByKind(kind: String)

    @Query("DELETE FROM timer_sessions")
    suspend fun clearSessions()

    @Query("SELECT * FROM pomodoro_settings WHERE id = 1")
    fun observePomodoroSettings(): Flow<PomodoroSettingsEntity?>

    @Query("SELECT * FROM pomodoro_settings WHERE id = 1")
    suspend fun getPomodoroSettings(): PomodoroSettingsEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun savePomodoroSettings(entity: PomodoroSettingsEntity)

    @Query("SELECT * FROM tabata_presets ORDER BY createdAtMs ASC")
    fun observeTabataPresets(): Flow<List<TabataPresetEntity>>

    @Query("SELECT * FROM tabata_presets ORDER BY id")
    suspend fun getTabataPresetsForBackup(): List<TabataPresetEntity>

    @Query("SELECT * FROM tabata_presets WHERE id = :id")
    suspend fun getTabataPreset(id: String): TabataPresetEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun saveTabataPreset(entity: TabataPresetEntity)

    @Query("DELETE FROM tabata_presets WHERE id = :id")
    suspend fun deleteTabataPreset(id: String)
}
