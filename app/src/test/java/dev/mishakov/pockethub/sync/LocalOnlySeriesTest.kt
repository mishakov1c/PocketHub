package dev.mishakov.pockethub.sync

import androidx.room.Room
import dev.mishakov.pockethub.data.ReminderDatabase
import dev.mishakov.pockethub.data.ReminderEntity
import dev.mishakov.pockethub.data.ReminderOccurrenceEntity
import dev.mishakov.pockethub.data.ReminderOccurrenceRepository
import dev.mishakov.pockethub.data.ReminderRepository
import dev.mishakov.pockethub.model.OccurrenceState
import dev.mishakov.pockethub.model.ReminderOccurrenceIdentity
import java.time.Clock
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class LocalOnlySeriesTest {
    private val due = "2027-12-13T08:00:00"
    private val book = ReminderEntity(
        "book", "Книга", due, "daily", true, null, null, syncLocalOnly = true
    )
    private val clock: Clock = Clock.fixed(Instant.parse("2027-12-13T06:00:00Z"), ZoneOffset.UTC)

    private fun database() = Room.inMemoryDatabaseBuilder(
        RuntimeEnvironment.getApplication(), ReminderDatabase::class.java
    ).build()

    private suspend fun ReminderDatabase.use(block: suspend (ReminderDatabase) -> Unit) {
        try { block(this) } finally { close() }
    }

    private fun occurrence(): ReminderOccurrenceEntity {
        val slot = requireNotNull(LocalDateTime.parse(due))
        return ReminderOccurrenceEntity(
            id = ReminderOccurrenceIdentity.id(book.id, slot), seriesId = book.id,
            originalSlot = due, state = OccurrenceState.COMPLETED.key,
            effectiveLocal = "2027-12-13T08:05:00"
        )
    }

    @Test fun actionsOnLocalOnlySeriesAreNotQueued() = runBlocking {
        database().use { db ->
            db.reminderDao().save(book)
            val repository = ReminderOccurrenceRepository(db, clock)
            assertTrue(repository.complete(book.id, listOf(due), due).applied)
            assertEquals(1, db.occurrenceDao().getForSeries(book.id).size)
            assertTrue(
                "A local-only occurrence action entered the outbox",
                db.syncDao().pending(10).none { it.collection == ReminderSyncCollections.OCCURRENCES }
            )
        }
    }

    @Test fun bootstrapDoesNotQueueOccurrencesOfLocalOnlySeries() = runBlocking {
        database().use { db ->
            db.reminderDao().save(book)
            db.occurrenceDao().save(occurrence())
            ReminderSyncStore(db).bootstrap()
            assertTrue(
                "Bootstrap queued a local-only occurrence",
                db.syncDao().pending(10).none { it.collection == ReminderSyncCollections.OCCURRENCES }
            )
            assertEquals(1, db.occurrenceDao().getForSeries(book.id).size)
        }
    }

    @Test fun deletingALocalOnlySeriesDoesNotQueueOccurrenceTombstones() = runBlocking {
        database().use { db ->
            db.reminderDao().save(book)
            val row = occurrence()
            db.occurrenceDao().save(row)
            ReminderRepository(db).delete(book.id)
            assertNull(db.reminderDao().getById(book.id))
            assertTrue(db.occurrenceDao().getForSeries(book.id).isEmpty())
            assertTrue(
                "Deleting a local-only series queued synchronization changes",
                db.syncDao().pending(10).isEmpty()
            )
        }
    }

    @Test fun editingALocalOnlySeriesKeepsTheFlagAndQueue() = runBlocking {
        database().use { db ->
            db.reminderDao().save(book)
            val repository = ReminderRepository(db)
            // The editor builds a fresh entity without the flag.
            repository.save(book.copy(title = "Новое", syncLocalOnly = false))
            assertTrue(
                "Editing cleared the local-only flag",
                db.reminderDao().getById(book.id)!!.syncLocalOnly
            )
            repository.save(book.copy(title = "Ещё", syncLocalOnly = false))
            assertTrue(
                "Editing a local-only series queued synchronization changes",
                db.syncDao().pending(10).isEmpty()
            )
            assertEquals("Ещё", db.reminderDao().getById(book.id)?.title)
        }
    }

    @Test fun backupRestoreKeepsLocalOnlySeriesOffTheQueue() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val source = database()
        val target = database()
        try {
            source.reminderDao().save(book)
            source.occurrenceDao().save(occurrence())
            val backup = dev.mishakov.pockethub.data.PocketHubBackup(context, source)
                .export().inputStream().use { dev.mishakov.pockethub.data.PocketHubBackup.read(it) }
            dev.mishakov.pockethub.data.PocketHubBackup(context, target).restore(backup)
            assertNotNull(target.reminderDao().getById(book.id))
            assertEquals(1, target.occurrenceDao().getForSeries(book.id).size)
            assertTrue(
                "Restoring a local-only series queued synchronization changes",
                target.syncDao().pending(10).isEmpty()
            )
        } finally {
            source.close()
            target.close()
        }
    }

    @Test fun directRemoteApplyIgnoresLocalOnlySeries() = runBlocking {
        database().use { db ->
            db.reminderDao().save(book)
            val store = ReminderSyncStore(db)
            val changed = book.copy(title = "Облако")
            assertEquals(
                ChangeRelation.IDENTICAL,
                store.applyRemote(
                    SyncChange(book.id, SyncRevision(5, "remote"), ReminderSyncCodec.encode(changed))
                )
            )
            assertEquals(book, db.reminderDao().getById(book.id))
            val slot = requireNotNull(LocalDateTime.parse(due))
            val id = ReminderOccurrenceIdentity.id(book.id, slot)
            val action = ReminderOccurrenceEntity(
                id = id, seriesId = book.id, originalSlot = due,
                state = OccurrenceState.COMPLETED.key, effectiveLocal = "2027-12-13T08:05:00"
            )
            assertEquals(
                ChangeRelation.IDENTICAL,
                store.applyOccurrenceRemote(
                    SyncChange(id, SyncRevision(6, "remote"), ReminderOccurrenceCodec.encode(action))
                )
            )
            assertNull(db.occurrenceDao().getById(id))
            assertTrue(db.syncDao().pending(10).isEmpty())
        }
    }

    @Test fun localOnlySeriesIsStillVisibleLocally() = runBlocking {
        database().use { db ->
            db.reminderDao().save(book)
            val repository = ReminderOccurrenceRepository(db, clock)
            assertTrue(repository.complete(book.id, listOf(due), due).applied)
            val stored = db.reminderDao().getById(book.id)
            assertNotNull("Local-only series disappeared", stored)
            assertTrue(stored!!.syncLocalOnly)
            assertEquals(book.title, stored.title)
        }
    }
}
