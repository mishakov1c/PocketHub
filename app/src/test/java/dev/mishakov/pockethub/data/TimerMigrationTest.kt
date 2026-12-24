package dev.mishakov.pockethub.data

import android.app.Application
import android.content.Context
import androidx.room.Room
import dev.mishakov.pockethub.data.timer.PomodoroSettingsEntity
import dev.mishakov.pockethub.data.timer.TabataPresetEntity
import dev.mishakov.pockethub.model.timers.TabataConfig
import dev.mishakov.pockethub.model.timers.TimerConfig
import dev.mishakov.pockethub.model.timers.TimerConfigCodec
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class TimerMigrationTest {
    @Test
    fun versionTwoDatabaseAddsTimerTablesAndKeepsReminders() = runBlocking {
        val context: Application = RuntimeEnvironment.getApplication()
        val name = "timer-migration-test.db"
        context.deleteDatabase(name)
        context.openOrCreateDatabase(name, Context.MODE_PRIVATE, null).use { legacy ->
            // Actual version-2 schema of the reminders database.
            legacy.execSQL(
                "CREATE TABLE reminders (" +
                    "id TEXT NOT NULL PRIMARY KEY, title TEXT NOT NULL, dueLocal TEXT NOT NULL, " +
                    "repeat TEXT NOT NULL, active INTEGER NOT NULL, repeatDay INTEGER, " +
                    "repeatMonth INTEGER, hourInterval INTEGER, lastHandledLocal TEXT)"
            )
            legacy.execSQL("CREATE TABLE room_master_table (id INTEGER PRIMARY KEY, identity_hash TEXT)")
            legacy.execSQL("INSERT INTO room_master_table VALUES (42, 'legacy-v2')")
            legacy.execSQL(
                "INSERT INTO reminders VALUES ('r1','Morning walk','2026-12-10T09:00:00','daily',1,NULL,NULL,NULL,NULL)"
            )
            legacy.version = 2
        }

        val database = Room.databaseBuilder(context, ReminderDatabase::class.java, name)
            .addMigrations(
                ReminderDatabase.MIGRATION_2_3, ReminderDatabase.MIGRATION_3_4,
                ReminderDatabase.MIGRATION_4_5, ReminderDatabase.MIGRATION_5_6,
                ReminderDatabase.MIGRATION_6_7, ReminderDatabase.MIGRATION_7_8, ReminderDatabase.MIGRATION_8_9, ReminderDatabase.MIGRATION_9_10, ReminderDatabase.MIGRATION_10_11, ReminderDatabase.MIGRATION_11_12
            )
            .build()
        try {
            val reminders = database.reminderDao().observeAll().first()
            assertEquals(1, reminders.size)
            assertEquals("Morning walk", reminders.first().title)

            val timerDao = database.timerDao()
            timerDao.saveTabataPreset(
                TabataPresetEntity(
                    id = "preset-1",
                    name = "My tabata",
                    config = TimerConfigCodec.encode(TimerConfig.Tabata(TabataConfig(rounds = 6))),
                    createdAtMs = 1L
                )
            )
            timerDao.savePomodoroSettings(PomodoroSettingsEntity(workMinutes = 30))

            assertEquals(1, timerDao.observeTabataPresets().first().size)
            assertEquals(30, timerDao.getPomodoroSettings()?.workMinutes)
            assertEquals(12, database.openHelper.writableDatabase.version)
        } finally {
            database.close()
        }

        val reopened = Room.databaseBuilder(context, ReminderDatabase::class.java, name).build()
        try {
            assertEquals(1, reopened.reminderDao().observeAll().first().size)
            assertEquals(1, reopened.timerDao().observeTabataPresets().first().size)
        } finally {
            reopened.close()
        }
    }
}
