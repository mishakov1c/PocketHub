package dev.mishakov.pockethub.sync

import androidx.room.Room
import dev.mishakov.pockethub.data.ReminderDatabase
import dev.mishakov.pockethub.data.ReminderEntity
import dev.mishakov.pockethub.data.ReminderRepository
import dev.mishakov.pockethub.sync.transport.ImmutableObjectStore
import dev.mishakov.pockethub.sync.transport.SyncSpaceIdentity
import dev.mishakov.pockethub.sync.transport.SyncSpaceIdentityStore
import java.io.IOException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class BoundReminderSyncSessionTest {
    private val local = ReminderEntity("pc-local", "Local reminder", "2027-02-28T09:00:00", "daily",
        true, null, null)
    private fun database() = Room.inMemoryDatabaseBuilder(
        RuntimeEnvironment.getApplication(), ReminderDatabase::class.java
    ).build()

    private class Folder : ImmutableObjectStore {
        val objects = mutableMapOf<String, String>()
        var loseReceipt = false
        override suspend fun listNames() = objects.keys.toList()
        override suspend fun read(name: String) = objects.getValue(name)
        override suspend fun createIfAbsent(name: String, content: String) {
            objects.putIfAbsent(name, content)
            if (loseReceipt && name.startsWith("ph1-")) throw IOException("Lost receipt")
        }
    }

    @Test fun explicitConfirmationPersistsBindingBeforeUploadAndRejectsWrongFolder() = runBlocking {
        val db = database()
        try {
            ReminderRepository(db).save(local)
            val folder = Folder()
            val session = BoundReminderSyncSession(db, folder)
            try {
                session.synchronize()
                fail("Expected missing first confirmation")
            } catch (_: IllegalArgumentException) {}
            val preview = session.prepareFirstSync()
            assertTrue(folder.objects.isEmpty())
            assertNull(db.syncDao().connection())
            folder.loseReceipt = true
            try {
                session.confirmFirstSync(preview)
                fail("Expected upload receipt failure")
            } catch (_: IOException) {}
            val bound = requireNotNull(db.syncDao().connection())
            assertEquals(bound.spaceId, SyncSpaceIdentityStore(folder).inspect()?.id)
            assertEquals(1, db.syncDao().pending(10).size)
            val other = Folder()
            SyncSpaceIdentityStore(other).confirm(null)
            try {
                BoundReminderSyncSession(db, other).synchronize()
                fail("Expected wrong folder rejection")
            } catch (_: IllegalArgumentException) {}
            assertEquals(listOf(local), db.reminderDao().getAllForBackup())
            assertEquals(1, db.syncDao().pending(10).size)
            assertEquals(setOf(SyncSpaceIdentity.OBJECT_NAME), other.objects.keys)
            folder.loseReceipt = false
            // A fresh session simulates re-opening the app with the same durable binding.
            assertEquals(1, BoundReminderSyncSession(db, folder).synchronize().uploaded)
            assertTrue(db.syncDao().pending(10).isEmpty())
        } finally { db.close() }
    }

    @Test fun boundPreviewConfirmationAndRestartReuseOnlyVerifiedHistory() = runBlocking<Unit> {
        val first = database()
        val next = database()
        val folder = Folder()
        val cache = java.nio.file.Files.createTempDirectory("ph").toFile()
        val validated = object : dev.mishakov.pockethub.sync.transport.ValidatedInventoryStore {
            override suspend fun read(name: String) = folder.read(name)
            override suspend fun listNames() = folder.listNames()
            override suspend fun createIfAbsent(name: String, content: String) = folder.createIfAbsent(name, content)
            override val cacheScope = "test"
            var reads = 0
            override fun validator(name: String) = folder.objects[name]?.let {
                dev.mishakov.pockethub.sync.transport.historyDigest(it)
            }
            override suspend fun readHistory(name: String): String {
                reads++
                return folder.read(name)
            }
        }
        try {
            ReminderRepository(first).save(local)
            val writer = BoundReminderSyncSession(first, folder)
            writer.confirmFirstSync(writer.prepareFirstSync())
            fun fresh() = BoundReminderSyncSession(next, validated, cacheDirectory = cache)
            val reader = fresh()
            val preview = reader.prepareFirstSync()
            assertEquals(1, validated.reads)
            assertEquals(1, reader.confirmFirstSync(preview).applied)
            assertEquals(0, fresh().synchronize().applied)
            assertEquals(1, validated.reads)
            folder.objects[SyncSpaceIdentity.OBJECT_NAME] = SyncSpaceIdentity(java.util.UUID.randomUUID().toString()).encode()
            assertTrue(runCatching { fresh().synchronize() }.isFailure)
            assertEquals(1, validated.reads)
            assertEquals(local, next.reminderDao().getById(local.id))
        } finally {
            first.close()
            next.close()
            cache.listFiles()?.forEach { it.delete() }
            cache.delete()
        }
    }

    @Test fun staleLocalPreviewNeverCommitsBindingOrUploadsReminders() = runBlocking {
        val db = database()
        try {
            val folder = Folder()
            db.reminderDao().save(local)
            val session = BoundReminderSyncSession(db, folder)
            val preview = session.prepareFirstSync()
            val changed = local.copy(title = "Edited during preview")
            db.reminderDao().save(changed)
            try {
                session.confirmFirstSync(preview)
                fail("Expected stale local preview rejection")
            } catch (_: IllegalArgumentException) {}
            assertNull(db.syncDao().connection())
            assertEquals(listOf(changed), db.reminderDao().getAllForBackup())
            assertTrue(folder.objects.keys.none { it.startsWith("ph1-") })
        } finally { db.close() }
    }
}
