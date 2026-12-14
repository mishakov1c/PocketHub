package dev.mishakov.pockethub.sync

import androidx.room.Room
import dev.mishakov.pockethub.data.ReminderDatabase
import dev.mishakov.pockethub.data.ReminderEntity
import dev.mishakov.pockethub.data.ReminderRepository
import dev.mishakov.pockethub.sync.transport.ImmutableObjectStore
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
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
        var beforeList: suspend () -> Unit = {}

        override suspend fun listNames(): List<String> {
            beforeList()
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
        override fun clear() { value = null }
    }

    @Test fun realForegroundAndJobShareOnePassWithoutReportingJobSuccess() = runBlocking<Unit> {
        val context = RuntimeEnvironment.getApplication()
        val prefs = SyncHealth.prefs(context)
        prefs.edit().clear().commit()
        val db = database()
        val store = Store()
        val source = ConfigSource(config)
        var sessions = 0
        fun client() = ReminderCloudSync(context, db, source) { sessions++; store }
        val foreground = client()
        val background = client()
        try {
            foreground.confirmFirstSync(foreground.prepareFirstSync())
            sessions = 0
            val entered = CompletableDeferred<Unit>()
            val resume = CompletableDeferred<Unit>()
            store.beforeList = { entered.complete(Unit); resume.await() }
            withTimeout(15_000) {
                val owner = async { foreground.synchronizeQuietly() }
                entered.await()
                val job = async(start = CoroutineStart.UNDISPATCHED) {
                    background.synchronizeAutomatically(8412)
                }
                resume.complete(Unit)
                owner.await()
                assertFalse(job.await().morePending)
            }
            assertEquals(1, sessions)
            assertFalse(prefs.contains(SyncHealth.BACKGROUND_OK))
            val trace = dev.mishakov.pockethub.notifications.ReminderDiagnostics.read(context)
            assertTrue(trace.contains("SYNC_FOREGROUND_REAL"))
            assertTrue(trace.contains("SYNC_JOB_WAIT id=8412"))
            assertTrue(trace.contains("SYNC_JOB_JOINED id=8412"))
            assertFalse(trace.contains(config.folder))
            background.synchronizeAutomatically(8412)
            assertEquals(2, sessions)
            assertTrue(prefs.contains(SyncHealth.BACKGROUND_OK))
        } finally {
            context.getSystemService(android.app.job.JobScheduler::class.java).cancelAll()
            prefs.edit().clear().commit()
            db.close()
        }
    }

    @Test @Config(sdk = [33, 35])
    fun delaySnapshotDoesNotModifyExistingJob() {
        val context = RuntimeEnvironment.getApplication()
        val scheduler = context.getSystemService(android.app.job.JobScheduler::class.java)
        scheduler.cancelAll()
        try {
            ReminderSyncJob.schedulePeriodic(context)
            SyncJobDiagnostics.record(context, 8410, onResume = true)
            val trace = dev.mishakov.pockethub.notifications.ReminderDiagnostics.read(context)
            assertTrue(trace.contains("SYNC_JOB_PENDING id=8410 at=resume"))
            assertEquals(15 * 60_000L, scheduler.allPendingJobs.single().intervalMillis)
        } finally { scheduler.cancelAll() }
    }

    @Test fun onlyCompletedBackgroundPassAdvancesBackgroundSuccess() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val prefs = SyncHealth.prefs(context)
        prefs.edit().clear().commit()
        try {
            SyncHealth.exchange(context, "job-8410") { SyncPassResult(0, 100, true) }
            assertFalse(prefs.contains(SyncHealth.LAST))
            SyncHealth.exchange(context, "foreground") { SyncPassResult(1, 0, false) }
            assertTrue(prefs.contains(SyncHealth.LAST))
            assertFalse(prefs.contains(SyncHealth.BACKGROUND_OK))
            SyncHealth.exchange(context, "job-8412") { SyncPassResult(0, 0, false) }
            val background = prefs.getLong(SyncHealth.BACKGROUND_OK, 0)
            assertTrue(background > 0)
            prefs.edit().putBoolean(SyncHealth.AUTO, false).commit()
            SyncHealth.exchange(context, "foreground") { error("Paused sync ran") }
            SyncHealth.exchange(context, "manual") { SyncPassResult(1, 0, false) }
            assertEquals(background, prefs.getLong(SyncHealth.BACKGROUND_OK, 0))
        } finally {
            prefs.edit().clear().commit()
        }
    }

    @Test fun mailFolderPresetUsesOnlyMailHostAndEscapesSegments() {
        assertEquals("https://webdav.cloud.mail.ru/Reminder%20Sync/child/",
            SyncProvider.MAIL.folderUrl("Reminder Sync/child"))
        for (invalid in listOf("", "/", "../data", "https://example.test/")) {
            assertTrue(runCatching { SyncProvider.MAIL.folderUrl(invalid) }.isFailure)
        }
        assertEquals("https://nextcloud.example.test/remote.php/dav/files/user/test/",
            SyncProvider.NEXTCLOUD.folderUrl("https://nextcloud.example.test/remote.php/dav/files/user/test/"))
    }

    @Test fun jobSchedulingIsNetworkConstrainedAndDeduplicated() {
        val context = RuntimeEnvironment.getApplication()
        val scheduler = context.getSystemService(android.app.job.JobScheduler::class.java)
        scheduler.cancelAll()
        try {
            ReminderSyncJob.schedulePeriodic(context)
            ReminderSyncJob.schedulePeriodic(context)
            ReminderSyncJob.schedulePending(context)
            ReminderSyncJob.schedulePending(context)
            val jobs = scheduler.allPendingJobs
            assertEquals(2, jobs.size)
            assertTrue(jobs.all { it.isPersisted })
            val periodic = jobs.single { it.isPeriodic }
            assertEquals(15 * 60_000L, periodic.intervalMillis)
            assertNotNull(periodic.requiredNetwork)
            val pending = jobs.single { !it.isPeriodic }
            assertEquals(5_000L, pending.minLatencyMillis)
            assertNotNull(pending.requiredNetwork)
        } finally {
            scheduler.cancelAll()
        }
    }

    @Test fun pauseCancelsOnlySyncAndRestoreReinstatesItOnce() {
        val context = RuntimeEnvironment.getApplication()
        val scheduler = context.getSystemService(android.app.job.JobScheduler::class.java)
        scheduler.cancelAll()
        try {
            ReminderSyncJob.restore(context)
            ReminderSyncJob.scheduleFollowUp(context)
            ReminderSyncJob.scheduleFollowUp(context)
            assertEquals(3, scheduler.allPendingJobs.size)
            ReminderSyncJob.setEnabled(context, false)
            ReminderSyncJob.restore(context)
            ReminderSyncJob.scheduleFollowUp(context)
            assertTrue(scheduler.allPendingJobs.isEmpty())
            ReminderSyncJob.setEnabled(context, true)
            ReminderSyncJob.restore(context)
            assertEquals(2, scheduler.allPendingJobs.size)
            assertTrue(scheduler.allPendingJobs.all { it.isPersisted })
        } finally {
            SyncHealth.prefs(context).edit().clear().commit()
            scheduler.cancelAll()
        }
    }

    @Test fun retryPolicyAndBoundedDiagnosticsNeverRetainSecrets() {
        val context = RuntimeEnvironment.getApplication()
        val prefs = SyncHealth.prefs(context)
        prefs.edit().clear().commit()
        try {
            for (status in listOf(401, 403, 404)) assertFalse(SyncHealth.retryable(IOException("HTTP $status")))
            for (status in listOf(408, 429, 503)) assertTrue(SyncHealth.retryable(IOException("HTTP $status")))
            assertFalse(SyncHealth.retryable(IllegalArgumentException("Invalid space")))
            repeat(8) { SyncHealth.failed(context, IOException("HTTP 403 https://private.test/?token=secret")) }
            val errors = prefs.getString(SyncHealth.ERRORS, "")!!
            assertEquals(5, errors.lines().size)
            assertFalse(errors.contains("secret"))
            assertFalse(errors.contains("private.test"))
            assertFalse(prefs.contains(SyncHealth.LAST))
        } finally { prefs.edit().clear().commit() }
    }

    @Test fun pausedAutoStillAllowsExplicitExchange() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val db = database()
        val store = Store()
        try {
            val cloud = ReminderCloudSync(context, db, ConfigSource(config)) { store }
            cloud.confirmFirstSync(cloud.prepareFirstSync())
            ReminderSyncJob.setEnabled(context, false)
            ReminderRepository(db).save(item)
            cloud.synchronizeQuietly()
            assertEquals(1, db.syncDao().pending(10).size)
            assertEquals(1, cloud.synchronize().uploaded)
            assertTrue(SyncHealth.prefs(context).getLong(SyncHealth.LAST, 0) > 0L)
        } finally {
            SyncHealth.prefs(context).edit().clear().commit()
            db.close()
        }
    }

    @Test fun disconnectRefusesPendingAndPreservesBothSides() = runBlocking {
        val db = database()
        val source = ConfigSource(config)
        val store = Store()
        val cloud = ReminderCloudSync(RuntimeEnvironment.getApplication(), db, source) { store }
        try {
            cloud.confirmFirstSync(cloud.prepareFirstSync())
            val space = requireNotNull(cloud.connectionId())
            ReminderRepository(db).save(item.copy(favorite = true))
            assertFalse(cloud.disconnect(space))
            assertEquals(config, source.load())
            cloud.synchronize()
            val original = store.files.toMap()
            assertTrue(runCatching { cloud.disconnect("wrong-space") }.isFailure)
            assertTrue(cloud.connected())
            assertTrue(cloud.disconnect(space))
            assertNull(source.load())
            assertFalse(cloud.connected())
            assertEquals(original, store.files)
            assertTrue(db.reminderDao().getById(item.id)!!.favorite)
            assertTrue(db.syncDao().records().isEmpty())
            assertNull(db.syncDao().clock())
            val next = ReminderCloudSync(RuntimeEnvironment.getApplication(), db, source) { Store() }
            assertEquals(1, next.prepareFirstSync(config).merge.remindersToUpload)
        } finally { db.close() }
    }

    @Test fun safeErrorsNeverExposeRawProviderMessage() {
        val error = IOException("HTTP 403 https://example.test/?token=hidden")
        assertEquals("Доступ запрещён (HTTP 403)", syncErrorMessage(error))
        assertFalse(syncErrorMessage(IOException("private secret")).contains("private"))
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
            val context = RuntimeEnvironment.getApplication()
            val name = requireNotNull(SyncHealth.prefs(context).getString("before_actions_v1", null))
            val backup = java.io.File(context.noBackupFilesDir, name)
            assertFalse(backup.readText().contains("secret"))
            val snapshot = backup.inputStream().use { dev.mishakov.pockethub.data.PocketHubBackup.read(it) }
            assertEquals(item, snapshot.reminders.single())
            sync.synchronize()
            assertEquals(name, SyncHealth.prefs(context).getString("before_actions_v1", null))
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
