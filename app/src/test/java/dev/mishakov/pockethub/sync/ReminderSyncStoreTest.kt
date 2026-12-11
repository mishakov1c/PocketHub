package dev.mishakov.pockethub.sync

import androidx.room.Room
import dev.mishakov.pockethub.data.ReminderDatabase
import dev.mishakov.pockethub.data.ReminderEntity
import dev.mishakov.pockethub.data.ReminderRepository
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class ReminderSyncStoreTest {
    private val item = ReminderEntity("r1", "Test", "2026-12-10T09:00:00", "daily", true, null, null)
    private suspend fun withDb(block: suspend (ReminderDatabase) -> Unit) {
        val db = Room.inMemoryDatabaseBuilder(
            RuntimeEnvironment.getApplication(), ReminderDatabase::class.java
        ).build()
        try { block(db) } finally { db.close() }
    }

    @Test fun repositoryMutationsAreJournaled() = runBlocking {
        withDb { db ->
            val repository = ReminderRepository(db)
            repository.save(item)
            repository.save(item.copy(title = "Edited"))
            repository.setActive(item.id, false)
            repository.delete(item.id)
            repository.delete("missing")
            repository.setActive("missing", true)
            val changes = db.syncDao().pending(10)
            assertEquals(4, changes.size)
            assertEquals(item, ReminderSyncCodec.decode(item.id, changes[0].payload!!))
            assertEquals("Edited", ReminderSyncCodec.decode(item.id, changes[1].payload!!).title)
            assertFalse(ReminderSyncCodec.decode(item.id, changes[2].payload!!).active)
            assertNull(changes[3].payload)
            assertNull(db.reminderDao().getById(item.id))
            assertNull(db.syncDao().record("reminders", item.id)!!.payload)
            assertNull(db.syncDao().record("reminders", "missing"))
            assertEquals(changes[0].counter + 3, changes[3].counter)
        }
    }

    @Test fun bootstrapIsIdempotentAndDoesNotOverwriteJournal() = runBlocking {
        withDb { db ->
            db.reminderDao().save(item)
            ReminderRepository(db).save(item.copy(id = "r2"))
            val store = ReminderSyncStore(db)
            store.bootstrap()
            val changes = db.syncDao().pending(10)
            assertEquals(2, changes.size)
            assertEquals(setOf("r1", "r2"), changes.map { it.recordId }.toSet())
            store.bootstrap()
            assertEquals(changes, db.syncDao().pending(10))
        }
    }

    @Test fun remoteEditsPreserveDeliveryOnlyForUnchangedSchedule() = runBlocking {
        withDb { db ->
            val handled = "2026-12-10T09:00:00"
            db.reminderDao().save(item.copy(lastHandledLocal = handled))
            val store = ReminderSyncStore(db)
            val edit = SyncChange(item.id, SyncRevision(10, "remote"),
                ReminderSyncCodec.encode(item.copy(title = "Remote")))
            assertEquals(ChangeRelation.NEWER, store.applyRemote(edit))
            assertEquals(handled, db.reminderDao().getById(item.id)!!.lastHandledLocal)
            assertEquals(ChangeRelation.IDENTICAL, store.applyRemote(edit))
            val moved = edit.copy(revision = SyncRevision(11, "remote"),
                payload = ReminderSyncCodec.encode(item.copy(dueLocal = "2026-12-11T09:00:00")))
            assertEquals(ChangeRelation.NEWER, store.applyRemote(moved))
            assertNull(db.reminderDao().getById(item.id)!!.lastHandledLocal)
            val deletion = moved.copy(revision = SyncRevision(12, "remote"), payload = null)
            assertEquals(ChangeRelation.NEWER, store.applyRemote(deletion))
            assertEquals(ChangeRelation.OLDER, store.applyRemote(moved))
            assertNull(db.reminderDao().getById(item.id))
            assertTrue(db.syncDao().pending(10).isEmpty())
            store.bootstrap()
            assertTrue(db.syncDao().pending(10).isEmpty())
        }
    }

    @Test fun invalidRemotePayloadDoesNotAdvanceClockOrMutateData() = runBlocking {
        withDb { db ->
            val repository = ReminderRepository(db)
            repository.save(item)
            val clock = db.syncDao().clock()
            val record = db.syncDao().record("reminders", item.id)
            val pending = db.syncDao().pending(10)
            try {
                ReminderSyncStore(db).applyRemote(SyncChange(item.id, SyncRevision(100, "remote"),
                    ReminderSyncCodec.encode(item.copy(id = "wrong"))))
                fail("Expected mismatched record id rejection")
            } catch (_: IllegalArgumentException) {
                // Expected.
            }
            assertEquals(item, db.reminderDao().getById(item.id))
            assertEquals(clock, db.syncDao().clock())
            assertEquals(record, db.syncDao().record("reminders", item.id))
            assertEquals(pending, db.syncDao().pending(10))
        }
    }

    @Test fun importIsJournaledAndCannotResurrectDeletedReminder() = runBlocking {
        withDb { db ->
            val backup = dev.mishakov.pockethub.data.PocketHubBackup(RuntimeEnvironment.getApplication(), db)
            val contents = dev.mishakov.pockethub.data.BackupContents(listOf(item), emptyList(), null, emptyMap())
            backup.restore(contents)
            val changes = db.syncDao().pending(10)
            assertEquals(1, changes.size)
            assertEquals(item, ReminderSyncCodec.decode(item.id, changes.single().payload!!))
            backup.restore(contents)
            assertEquals(changes, db.syncDao().pending(10))
            ReminderRepository(db).delete(item.id)
            val deleted = db.syncDao().pending(10)
            try {
                backup.restore(contents.copy(reminders = listOf(item.copy(id = "new"), item)))
                fail("Expected backup conflict")
            } catch (_: dev.mishakov.pockethub.data.BackupConflict) {
                // Both the earlier import and its journal entry must roll back.
            }
            assertNull(db.reminderDao().getById(item.id))
            assertNull(db.reminderDao().getById("new"))
            assertNull(db.syncDao().record("reminders", "new"))
            assertEquals(deleted, db.syncDao().pending(10))
        }
    }

    @Test fun onceDeliveryIsLocalAndRemoteEditsDoNotReplayIt() = runBlocking {
        withDb { db ->
            val once = item.copy(repeat = "once")
            val repository = ReminderRepository(db)
            val dao = db.reminderDao()
            repository.save(once)
            assertEquals(1, dao.markHandled(once.id, once.dueLocal, once.dueLocal))
            assertFalse(dao.getById(once.id)!!.active)
            assertTrue(dao.getById(once.id)!!.explicitlyActive)
            assertEquals(1, db.syncDao().pending(10).size)
            repository.save(dao.getById(once.id)!!.copy(title = "Local edit"))
            assertTrue(ReminderSyncCodec.decode(once.id, db.syncDao().pending(10).last().payload!!).active)
            val store = ReminderSyncStore(db)
            store.applyRemote(SyncChange(once.id, SyncRevision(100, "remote"),
                ReminderSyncCodec.encode(once.copy(title = "Remote edit"))))
            assertFalse(dao.getById(once.id)!!.active)
            assertEquals(once.dueLocal, dao.getById(once.id)!!.lastHandledLocal)
            repository.setActive(once.id, false)
            assertFalse(dao.getById(once.id)!!.explicitlyActive)
            repository.setActive(once.id, true)
            assertTrue(dao.getById(once.id)!!.active)
            assertNull(dao.getById(once.id)!!.lastHandledLocal)
            dao.markHandled(once.id, once.dueLocal, once.dueLocal)
            store.applyRemote(SyncChange(once.id, SyncRevision(200, "remote"),
                ReminderSyncCodec.encode(once.copy(dueLocal = "2026-12-11T09:00:00"))))
            assertTrue(dao.getById(once.id)!!.active)
            assertNull(dao.getById(once.id)!!.lastHandledLocal)
        }
    }
}
