package dev.mishakov.pockethub.sync

import androidx.room.Room
import dev.mishakov.pockethub.data.ReminderDatabase
import dev.mishakov.pockethub.data.ReminderEntity
import dev.mishakov.pockethub.data.ReminderRepository
import dev.mishakov.pockethub.sync.transport.ImmutableObjectStore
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
class ReminderCloudSyncTest {
    private val config = SyncConfig(SyncProvider.WEBDAV, "https://cloud.example.test/AppShelf/", "user", "secret")
    private val item = ReminderEntity("r1", "Test", "2026-12-10T09:00:00", "daily", true, null, null)

    private fun database() = Room.inMemoryDatabaseBuilder(
        RuntimeEnvironment.getApplication(), ReminderDatabase::class.java
    ).build()

    private class Store : ImmutableObjectStore {
        val files = linkedMapOf<String, String>()
        var failReads = 0

        override suspend fun listNames(): List<String> {
            if (failReads > 0) {
                failReads--
                throw IOException("Offline")
            }
            return files.keys.toList()
        }

        override suspend fun read(name: String): String =
            files[name] ?: throw IOException("Missing object")

        override suspend fun createIfAbsent(name: String, content: String) {
            val previous = files[name]
            require(previous == null || previous == content)
            files[name] = content
        }
    }

    private class ConfigSource(var value: SyncConfig?) : SyncConfigSource {
        override fun load(): SyncConfig? = value
        override fun save(config: SyncConfig) { value = config }
    }

    @Test fun firstSyncPreviewThenConfirmedTransfer() = runBlocking {
        val store = Store()
        val source = ConfigSource(config)
        val left = database()
        try {
            val sync = ReminderCloudSync(
                RuntimeEnvironment.getApplication(), left, source
            ) { store }
            ReminderRepository(left).save(item)
            val preview = sync.prepareFirstSync()
            assertEquals(0, preview.merge.remindersToDownload)
            assertEquals(1, preview.merge.remindersToUpload)
            assertTrue(preview.merge.conflicts.isEmpty())
            assertTrue(store.files.isEmpty()) // Preview did not write the cloud.
            sync.confirmFirstSync(preview)
            sync.synchronize()
            assertEquals(1, store.files.count { it.key.startsWith("ph1-") })
            assertEquals(0, left.syncDao().pending(10).size)
        } finally {
            left.close()
        }
        val right = database()
        try {
            val sync = ReminderCloudSync(
                RuntimeEnvironment.getApplication(), right, source
            ) { store }
            val preview = sync.prepareFirstSync()
            assertEquals(1, preview.merge.remindersToDownload)
            assertEquals(0, preview.merge.remindersToUpload)
            sync.confirmFirstSync(preview)
            assertEquals(item, right.reminderDao().getById(item.id))
        } finally {
            right.close()
        }
    }

    @Test fun failedFirstSyncDoesNotPersistCredentials() = runBlocking {
        val db = database()
        try {
            val store = Store()
            store.failReads = 10
            val source = ConfigSource(null)
            val sync = ReminderCloudSync(
                RuntimeEnvironment.getApplication(), db, source
            ) { store }
            try {
                sync.prepareFirstSync(config)
                fail("Expected the initial cloud read to fail")
            } catch (_: IOException) {
            }
            assertNull(source.value)
        } finally {
            db.close()
        }
    }

    @Test fun boundedRetryRecoversFromTransientCloudFailure() = runBlocking {
        val db = database()
        try {
            val store = Store()
            val source = ConfigSource(config)
            val sync = ReminderCloudSync(
                RuntimeEnvironment.getApplication(), db, source
            ) { store }
            ReminderRepository(db).save(item)
            sync.confirmFirstSync(sync.prepareFirstSync())
            store.failReads = 1
            val result = sync.synchronize(retries = 2)
            assertFalse(result.morePending)
        } finally {
            db.close()
        }
    }
}
