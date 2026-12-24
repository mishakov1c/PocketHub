package dev.mishakov.pockethub.data

import android.app.Application
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import dev.mishakov.pockethub.model.OccurrenceState
import dev.mishakov.pockethub.model.ReminderOccurrenceIdentity
import dev.mishakov.pockethub.sync.SyncClockEntity
import java.time.LocalDateTime
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class ReminderOccurrenceMigrationTest {
    @Test fun versionSixAddsOccurrenceTableWithoutTouchingExistingData() = runBlocking {
        val context: Application = RuntimeEnvironment.getApplication()
        val name = "occurrence-migration-test.db"
        context.deleteDatabase(name)
        val due = "2026-12-11T09:00:00"
        context.openOrCreateDatabase(name, Context.MODE_PRIVATE, null).use { legacy ->
            legacy.createVersionSixTables()
            legacy.execSQL(
                "INSERT INTO reminders VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)",
                arrayOf<Any?>("r1", "Test", due, "daily", 1, null, null, null, null, 1, null, null, null)
            )
            legacy.execSQL("INSERT INTO pomodoro_settings VALUES (1,25,5,15,4)")
            legacy.execSQL("INSERT INTO sync_clock VALUES (1,'device-a',7)")
            legacy.execSQL(
                "INSERT INTO sync_records VALUES ('reminders','r1',7,'device-a','{}',1)"
            )
        }
        val slot = LocalDateTime.parse(due)
        val row = ReminderOccurrenceEntity(
            id = ReminderOccurrenceIdentity.id("r1", slot),
            seriesId = "r1",
            originalSlot = due,
            state = OccurrenceState.SNOOZED.key,
            effectiveLocal = "2026-12-11T09:30:00"
        )
        try {
            val migrated = Room.databaseBuilder(context, ReminderDatabase::class.java, name)
                .addMigrations(ReminderDatabase.MIGRATION_6_7, ReminderDatabase.MIGRATION_7_8, ReminderDatabase.MIGRATION_8_9, ReminderDatabase.MIGRATION_9_10, ReminderDatabase.MIGRATION_10_11, ReminderDatabase.MIGRATION_11_12)
                .build()
            try {
                assertEquals(12, migrated.openHelper.writableDatabase.version)
                assertEquals(1, migrated.reminderDao().getAllForBackup().size)
                assertEquals(SyncClockEntity(deviceId = "device-a", counter = 7), migrated.syncDao().clock())
                assertNull(migrated.occurrenceDao().getById(row.id))
                migrated.occurrenceDao().save(row)
            } finally {
                migrated.close()
            }
            val reopened = Room.databaseBuilder(context, ReminderDatabase::class.java, name).build()
            try {
                assertEquals(row, reopened.occurrenceDao().getById(row.id))
                assertEquals(1, reopened.occurrenceDao().getAll().size)
                assertTrue(reopened.reminderDao().getById("r1") != null)
            } finally {
                reopened.close()
            }
        } finally {
            context.deleteDatabase(name)
        }
    }

    private fun SQLiteDatabase.createVersionSixTables() {
        execSQL("""CREATE TABLE reminders (
            id TEXT NOT NULL PRIMARY KEY, title TEXT NOT NULL, dueLocal TEXT NOT NULL,
            repeat TEXT NOT NULL, active INTEGER NOT NULL, repeatDay INTEGER, repeatMonth INTEGER,
            hourInterval INTEGER, lastHandledLocal TEXT,
            explicitlyActive INTEGER NOT NULL DEFAULT 1, repeatWeekdays INTEGER,
            quietStartHour INTEGER, quietEndHour INTEGER
        )""")
        execSQL("""CREATE TABLE timer_sessions (
            id TEXT NOT NULL PRIMARY KEY, kind TEXT NOT NULL, status TEXT NOT NULL, phase TEXT NOT NULL,
            phaseStartedElapsedMs INTEGER NOT NULL, phaseDurationMs INTEGER NOT NULL, remainingAtPauseMs INTEGER NOT NULL,
            round INTEGER NOT NULL, cycle INTEGER NOT NULL, completedWorkPhases INTEGER NOT NULL,
            config TEXT NOT NULL, startedWallMs INTEGER NOT NULL, startedElapsedMs INTEGER NOT NULL
        )""")
        execSQL("""CREATE TABLE pomodoro_settings (
            id INTEGER NOT NULL PRIMARY KEY, workMinutes INTEGER NOT NULL, shortMinutes INTEGER NOT NULL,
            longMinutes INTEGER NOT NULL, intervalsBeforeLong INTEGER NOT NULL
        )""")
        execSQL("""CREATE TABLE tabata_presets (
            id TEXT NOT NULL PRIMARY KEY, name TEXT NOT NULL, config TEXT NOT NULL, createdAtMs INTEGER NOT NULL
        )""")
        execSQL("CREATE TABLE sync_clock (id INTEGER NOT NULL PRIMARY KEY, deviceId TEXT NOT NULL, counter INTEGER NOT NULL)")
        execSQL("""CREATE TABLE sync_records (
            collection TEXT NOT NULL, recordId TEXT NOT NULL, counter INTEGER NOT NULL, deviceId TEXT NOT NULL,
            payload TEXT, schemaVersion INTEGER NOT NULL, PRIMARY KEY(collection, recordId)
        )""")
        execSQL("""CREATE TABLE sync_outbox (
            deviceId TEXT NOT NULL, counter INTEGER NOT NULL, collection TEXT NOT NULL, recordId TEXT NOT NULL,
            payload TEXT, schemaVersion INTEGER NOT NULL, PRIMARY KEY(deviceId, counter)
        )""")
        execSQL("CREATE TABLE room_master_table (id INTEGER PRIMARY KEY, identity_hash TEXT)")
        execSQL("INSERT INTO room_master_table VALUES (42, 'legacy-v6')")
        this.version = 6
    }
}
