package dev.mishakov.pockethub.data

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import dev.mishakov.pockethub.data.timer.PomodoroSettingsEntity
import dev.mishakov.pockethub.data.timer.TabataPresetEntity
import dev.mishakov.pockethub.sync.SyncClockEntity
import dev.mishakov.pockethub.sync.SyncOutboxEntity
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class SyncMigrationTest {
    @Test fun migrateAndReopen() = runBlocking {
        val context: android.app.Application = RuntimeEnvironment.getApplication()
        val name = "sync-migration-test.db"
        context.deleteDatabase(name)
        fun open() = Room.databaseBuilder(context, ReminderDatabase::class.java, name)
            .addMigrations(
                ReminderDatabase.MIGRATION_3_4, ReminderDatabase.MIGRATION_4_5,
                ReminderDatabase.MIGRATION_5_6, ReminderDatabase.MIGRATION_6_7, ReminderDatabase.MIGRATION_7_8, ReminderDatabase.MIGRATION_8_9, ReminderDatabase.MIGRATION_9_10, ReminderDatabase.MIGRATION_10_11, ReminderDatabase.MIGRATION_11_12
            ).build()
        val reminder = ReminderEntity("r1", "Test", "2026-12-10T09:00:00", "daily", true, null, null)
        context.openOrCreateDatabase(name, Context.MODE_PRIVATE, null).use { legacy ->
            legacy.createHistoricalTables(version = 3)
            legacy.execSQL("INSERT INTO reminders VALUES ('r1','Test','2026-12-10T09:00:00','daily',1,NULL,NULL,NULL,NULL)")
        }
        val change = SyncOutboxEntity("device-a", 1, "reminders", "r1", null, 1)
        try {
            open().useDatabase { db ->
                assertEquals(reminder, db.reminderDao().getById("r1"))
                assertNull(db.syncDao().clock())
                assertTrue(db.syncDao().pending(10).isEmpty())
                db.syncDao().saveClock(SyncClockEntity(deviceId = "device-a", counter = 1))
                db.syncDao().enqueue(change)
            }
            open().useDatabase { db ->
                assertEquals(reminder, db.reminderDao().getById("r1"))
                assertEquals(1L, db.syncDao().clock()?.counter)
                assertEquals(listOf(change), db.syncDao().pending(10))
                assertEquals(1, db.syncDao().acknowledge("device-a", 1))
                assertTrue(db.syncDao().pending(10).isEmpty())
            }
        } finally {
            context.deleteDatabase(name)
        }
    }

    @Test fun versionFivePreservesDeliveryTimersAndExistingSyncJournal() = runBlocking {
        val context: android.app.Application = RuntimeEnvironment.getApplication()
        val name = "sync-migration-v5.db"
        context.deleteDatabase(name)
        val due = "2026-12-10T09:00:00"
        val oldPayload = """{"id":"r1","title":"Test","dueLocal":"$due","repeat":"once","active":true,"repeatDay":null,"repeatMonth":null,"hourInterval":null}"""
        context.openOrCreateDatabase(name, Context.MODE_PRIVATE, null).use { legacy ->
            legacy.createHistoricalTables(version = 5)
            legacy.execSQL("INSERT INTO reminders VALUES ('r1','Test',?,'once',0,NULL,NULL,NULL,?,1)", arrayOf(due, due))
            legacy.execSQL("INSERT INTO pomodoro_settings VALUES (1,41,6,17,3)")
            legacy.execSQL("INSERT INTO tabata_presets VALUES ('preset','Workout','TS;9;23;12;3;2;44',100)")
            legacy.execSQL("INSERT INTO sync_clock VALUES (1,'device-a',2)")
            legacy.execSQL("INSERT INTO sync_records VALUES ('reminders','r1',1,'device-a',?,1)", arrayOf(oldPayload))
            legacy.execSQL("INSERT INTO sync_records VALUES ('reminders','deleted',2,'device-a',NULL,1)")
            legacy.execSQL("INSERT INTO sync_outbox VALUES ('device-a',1,'reminders','r1',?,1)", arrayOf(oldPayload))
            legacy.execSQL("INSERT INTO sync_outbox VALUES ('device-a',2,'reminders','deleted',NULL,1)")
        }
        try {
            Room.databaseBuilder(context, ReminderDatabase::class.java, name)
                .addMigrations(ReminderDatabase.MIGRATION_5_6, ReminderDatabase.MIGRATION_6_7, ReminderDatabase.MIGRATION_7_8, ReminderDatabase.MIGRATION_8_9, ReminderDatabase.MIGRATION_9_10, ReminderDatabase.MIGRATION_10_11, ReminderDatabase.MIGRATION_11_12)
                .build().useDatabase { db ->
                    assertEquals(11, db.openHelper.writableDatabase.version)
                    assertEquals(ReminderEntity("r1", "Test", due, "once", false, null, null,
                        lastHandledLocal = due, explicitlyActive = true), db.reminderDao().getById("r1"))
                    assertEquals(PomodoroSettingsEntity(1, 41, 6, 17, 3), db.timerDao().getPomodoroSettings())
                    assertEquals(TabataPresetEntity("preset", "Workout", "TS;9;23;12;3;2;44", 100), db.timerDao().getTabataPreset("preset"))
                    assertEquals(SyncClockEntity(deviceId = "device-a", counter = 2), db.syncDao().clock())
                    assertEquals(oldPayload, db.syncDao().record("reminders", "r1")?.payload)
                    val tombstone = requireNotNull(db.syncDao().record("reminders", "deleted"))
                    assertEquals(2L, tombstone.counter)
                    assertNull(tombstone.payload)
                    assertEquals(listOf(
                        SyncOutboxEntity("device-a", 1, "reminders", "r1", oldPayload, 1),
                        SyncOutboxEntity("device-a", 2, "reminders", "deleted", null, 1)
                    ), db.syncDao().pending(10))
                }
        } finally {
            context.deleteDatabase(name)
        }
    }

    private fun SQLiteDatabase.createHistoricalTables(version: Int) {
        val activityColumn = if (version == 5) ", explicitlyActive INTEGER NOT NULL DEFAULT 1" else ""
        execSQL("""CREATE TABLE reminders (
            id TEXT NOT NULL PRIMARY KEY, title TEXT NOT NULL, dueLocal TEXT NOT NULL,
            repeat TEXT NOT NULL, active INTEGER NOT NULL, repeatDay INTEGER, repeatMonth INTEGER,
            hourInterval INTEGER, lastHandledLocal TEXT$activityColumn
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
        if (version == 5) {
            execSQL("CREATE TABLE sync_clock (id INTEGER NOT NULL PRIMARY KEY, deviceId TEXT NOT NULL, counter INTEGER NOT NULL)")
            execSQL("""CREATE TABLE sync_records (
                collection TEXT NOT NULL, recordId TEXT NOT NULL, counter INTEGER NOT NULL, deviceId TEXT NOT NULL,
                payload TEXT, schemaVersion INTEGER NOT NULL, PRIMARY KEY(collection, recordId)
            )""")
            execSQL("""CREATE TABLE sync_outbox (
                deviceId TEXT NOT NULL, counter INTEGER NOT NULL, collection TEXT NOT NULL, recordId TEXT NOT NULL,
                payload TEXT, schemaVersion INTEGER NOT NULL, PRIMARY KEY(deviceId, counter)
            )""")
        }
        execSQL("CREATE TABLE room_master_table (id INTEGER PRIMARY KEY, identity_hash TEXT)")
        execSQL("INSERT INTO room_master_table VALUES (42, 'legacy-v$version')")
        this.version = version
    }
}

private suspend fun <T> ReminderDatabase.useDatabase(block: suspend (ReminderDatabase) -> T): T =
    try { block(this) } finally { close() }
