package dev.mishakov.pockethub.sync

import androidx.room.Room
import dev.mishakov.pockethub.data.ReminderDatabase
import dev.mishakov.pockethub.data.ReminderEntity
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class SyncJournalTest {
    private fun database() = Room.inMemoryDatabaseBuilder(
        RuntimeEnvironment.getApplication<android.app.Application>(), ReminderDatabase::class.java
    ).build()

    private val reminder = ReminderEntity("r1", "Test", "2026-12-10T09:00:00", "daily", true, null, null)

    @Test fun writesAndDeletesAreJournaled() = runBlocking {
        database().useDatabase { db ->
            val journal = SyncJournal(db)
            val first = journal.recordLocal("reminders", "r1") {
                db.reminderDao().save(reminder)
                "payload"
            }
            assertEquals(reminder, db.reminderDao().getById("r1"))
            val second = journal.recordLocal("reminders", "r1") {
                db.reminderDao().delete("r1")
                null
            }
            assertNull(db.reminderDao().getById("r1"))
            assertTrue(second.isDeletion)
            assertEquals(first.revision.deviceId, second.revision.deviceId)
            assertEquals(first.revision.counter + 1, second.revision.counter)
            assertEquals(2, db.syncDao().pending(10).size)
            assertNull(db.syncDao().record("reminders", "r1")!!.payload)
        }
    }

    @Test fun invalidPayloadRollsBackDomainMutation() = runBlocking {
        database().useDatabase { db ->
            try {
                SyncJournal(db).recordLocal("reminders", "r1") {
                    db.reminderDao().save(reminder)
                    ""
                }
                fail("Expected invalid payload rejection")
            } catch (_: IllegalArgumentException) {
                // Expected.
            }
            assertNull(db.reminderDao().getById("r1"))
            assertNull(db.syncDao().clock())
            assertNull(db.syncDao().record("reminders", "r1"))
            assertTrue(db.syncDao().pending(10).isEmpty())
        }
    }
}

private suspend fun <T> ReminderDatabase.useDatabase(block: suspend (ReminderDatabase) -> T): T =
    try { block(this) } finally { close() }
