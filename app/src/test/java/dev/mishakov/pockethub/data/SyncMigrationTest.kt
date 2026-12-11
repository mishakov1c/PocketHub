package dev.mishakov.pockethub.data

import android.content.Context
import androidx.room.Room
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
            .addMigrations(ReminderDatabase.MIGRATION_3_4, ReminderDatabase.MIGRATION_4_5).build()
        val reminder = ReminderEntity("r1", "Test", "2026-12-10T09:00:00", "daily", true, null, null)
        // Construct the v3 fixture from the unchanged domain tables, removing v4 and v5 additions.
        open().useDatabase { db -> db.reminderDao().save(reminder) }
        context.openOrCreateDatabase(name, Context.MODE_PRIVATE, null).use { legacy ->
            legacy.execSQL("ALTER TABLE reminders RENAME TO reminders_v5")
            legacy.execSQL("CREATE TABLE reminders (id TEXT NOT NULL PRIMARY KEY, title TEXT NOT NULL, dueLocal TEXT NOT NULL, repeat TEXT NOT NULL, active INTEGER NOT NULL, repeatDay INTEGER, repeatMonth INTEGER, hourInterval INTEGER, lastHandledLocal TEXT)")
            legacy.execSQL("INSERT INTO reminders SELECT id, title, dueLocal, repeat, active, repeatDay, repeatMonth, hourInterval, lastHandledLocal FROM reminders_v5")
            legacy.execSQL("DROP TABLE reminders_v5")
            legacy.execSQL("DROP TABLE sync_clock")
            legacy.execSQL("DROP TABLE sync_records")
            legacy.execSQL("DROP TABLE sync_outbox")
            legacy.execSQL("UPDATE room_master_table SET identity_hash = 'legacy-v3' WHERE id = 42")
            legacy.version = 3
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
}

private suspend fun <T> ReminderDatabase.useDatabase(block: suspend (ReminderDatabase) -> T): T =
    try { block(this) } finally { close() }
