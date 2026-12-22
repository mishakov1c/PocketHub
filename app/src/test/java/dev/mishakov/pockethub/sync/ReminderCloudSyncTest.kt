package dev.mishakov.pockethub.sync

import android.Manifest
import android.app.AlarmManager
import android.app.NotificationManager
import android.app.job.JobScheduler
import android.content.Context
import android.content.Intent
import android.os.PowerManager
import androidx.room.Room
import dev.mishakov.pockethub.model.ReminderDates
import dev.mishakov.pockethub.notifications.DeliveryJournal
import dev.mishakov.pockethub.notifications.DeliverySource
import dev.mishakov.pockethub.notifications.DeliveryStep
import dev.mishakov.pockethub.notifications.DeliveryStage
import dev.mishakov.pockethub.notifications.ReminderDiagnostics
import java.time.LocalDateTime
import java.time.ZoneId
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowAlarmManager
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

    @Test fun statusShowsLiveQueueConflictPauseAndPartialCloudIndependently() {
        val complete = mapOf(SyncHealth.LAST_RESULT to DeliveryStep.OK.name, SyncHealth.CLOUD to 1L)
        assertEquals("Обмен с облаком завершён", SyncHealth.currentStatus(complete, 0, 0))
        assertTrue(SyncHealth.currentStatus(complete, 1, 0).startsWith("Ожидается отправка"))
        assertTrue(SyncHealth.currentStatus(complete, 2, 1).startsWith("Обнаружены конфликты"))
        assertTrue(SyncHealth.currentStatus(complete + (SyncHealth.AUTO to false), 0, 0).contains("приостановлена"))
        val partial = complete + mapOf(SyncHealth.LAST_RESULT to DeliveryStep.PARTIAL.name, SyncHealth.CLOUD_KIND to "partial")
        assertTrue(SyncHealth.currentStatus(partial, 1, 0).startsWith("Обмен завершён частично"))
        assertTrue(SyncHealth.cloudDetails(complete).startsWith("Последний успешный обмен с облаком (полный)\n"))
        assertTrue(SyncHealth.cloudDetails(partial + (SyncHealth.LAST_RESULT to "error"))
            .startsWith("Последний успешный обмен с облаком (частичный)\n"))
    }

    @Test fun unavailableQueueCountDoesNotConfirmFullOrScheduleBlindRetry() = runBlocking<Unit> {
        val context = RuntimeEnvironment.getApplication()
        val prefs = SyncHealth.prefs(context)
        prefs.edit().clear().putLong(SyncHealth.LAST, 1L).commit()
        val db = database()
        try {
            db.syncDao().outboxSize()
            db.close()
            val result = SyncHealth.exchange(context, "manual", db) { SyncPassResult(0, 0, false) }
            val entry = DeliveryJournal.read(context).entries.first()
            assertFalse(result.morePending)
            assertEquals(DeliveryStep.PARTIAL, entry.step)
            assertNull(entry.exchange?.pending)
            assertEquals(1L, prefs.getLong(SyncHealth.LAST, 0L))
            assertEquals(entry.time, prefs.getLong(SyncHealth.CLOUD, 0L))
            assertEquals(entry.time, prefs.getLong(SyncHealth.ATTEMPT, 0L))
        } finally { db.close(); prefs.edit().clear().commit() }
    }

    @Test fun automaticAfterManualSkipsOnlyFreshEmptyQueueAndReportsLatestFailure() = runBlocking<Unit> {
        val app = RuntimeEnvironment.getApplication()
        val prefs = SyncHealth.prefs(app)
        prefs.edit().clear().commit()
        val db = database()
        val store = Store()
        var sessions = 0
        val cloud = ReminderCloudSync(app, db, ConfigSource(config)) { sessions++; store }
        try {
            cloud.confirmFirstSync(cloud.prepareFirstSync())
            cloud.synchronize(retries = 1)
            val full = prefs.getLong(SyncHealth.LAST, 0L)
            assertTrue(full > 0L)
            sessions = 0
            cloud.synchronizeAutomatically(ReminderSyncJob.PENDING)
            assertEquals(0, sessions)
            ReminderRepository(db).save(item)
            store.beforeList = { throw java.net.SocketTimeoutException("https://private.invalid/?token=secret") }
            assertTrue(runCatching { cloud.synchronizeAutomatically(ReminderSyncJob.PENDING) }.isFailure)
            assertEquals(1, sessions)
            assertEquals("error", prefs.getString(SyncHealth.LAST_RESULT, ""))
            assertFalse(ReminderSyncJob.recentlySynced(app))
            assertTrue(SyncHealth.currentStatus(prefs.all, 1, 0).startsWith("Ошибка синхронизации"))
            assertEquals(full, prefs.getLong(SyncHealth.CLOUD, 0))
            assertEquals(prefs.getLong(SyncHealth.ATTEMPT, 0), prefs.getLong(SyncHealth.ERROR_AT, -1))
            assertEquals("full", prefs.getString(SyncHealth.CLOUD_KIND, null))
            val failed = DeliveryJournal.read(app).entries.first()
            assertEquals(DeliveryStep.TIMEOUT, failed.step)
            assertEquals(failed.time, prefs.getLong(SyncHealth.ERROR_AT, 0L))
            assertEquals(1L, failed.exchange?.pending)
            assertFalse(failed.describe().contains("secret"))
            val backoff = prefs.getLong(SyncHealth.RETRY_AT, 0L)
            assertTrue(backoff > prefs.getLong(SyncHealth.ERROR_AT, 0L))
            cloud.synchronizeAutomatically()
            assertEquals(1, sessions)
            assertTrue(runCatching { cloud.synchronizeAutomatically(ReminderSyncJob.PENDING) }.isFailure)
            assertTrue(prefs.getLong(SyncHealth.RETRY_AT, 0L) > backoff)
            store.beforeList = {}
            cloud.synchronizeAutomatically(ReminderSyncJob.PENDING,
                reason = dev.mishakov.pockethub.notifications.ExchangeReason.NETWORK)
            val success = DeliveryJournal.read(app).entries.first()
            assertEquals(DeliveryStep.OK, success.step)
            assertEquals(success.time, prefs.getLong(SyncHealth.CLOUD, 0L))
            assertEquals(success.time, prefs.getLong(SyncHealth.LAST, 0L))
            assertEquals(success.time, prefs.getLong(SyncHealth.ATTEMPT, 0L))
            assertEquals(1, success.exchange?.sent)
            assertEquals(0L, success.exchange?.pending)
            assertTrue(prefs.contains(SyncHealth.LAST_ERROR))
            assertFalse(prefs.contains(SyncHealth.RETRY_AT))
            assertEquals(DeliveryStep.OK.name, prefs.getString(SyncHealth.LAST_RESULT, ""))
        } finally { db.close(); prefs.edit().clear().commit() }
    }

    @Test fun failedReminderReadReportsItsStageAndRetainsTheQueue() = runBlocking<Unit> {
        val context = RuntimeEnvironment.getApplication()
        val db = database()
        val store = Store()
        val client = ReminderCloudSync(context, db, ConfigSource(config)) { store }
        try {
            client.confirmFirstSync(client.prepareFirstSync())
            ReminderRepository(db).save(item.copy(dueLocal = "2039-03-01T17:00:00"))
            val pending = db.syncDao().outboxSize()
            assertTrue(pending > 0L)
            // The first listing validates the saved binding. Fail inside inventory instead.
            var reads = 0
            store.beforeList = { if (++reads == 2) throw IOException("Offline") }
            assertTrue(runCatching { client.synchronizeAutomatically(8410) }.exceptionOrNull() is IOException)
            assertEquals(pending, db.syncDao().outboxSize())
            val failure = DeliveryJournal.read(context).entries.first()
            assertEquals(DeliverySource.PERIODIC, failure.source)
            assertEquals(DeliveryStep.NETWORK, failure.step)
            assertEquals(DeliveryStage.DOWNLOAD, failure.stage)
            assertTrue(failure.trace != null)
            val attempt = DeliveryJournal.read(context).entries.filter { it.trace == failure.trace }
            assertEquals(DeliveryStep.EXCHANGE, attempt.last().step)
            assertTrue(attempt.any { it.step == DeliveryStep.STAGE && it.stage == DeliveryStage.DOWNLOAD })
            assertTrue(attempt.none { it.step == DeliveryStep.OK })
            client.synchronizeAutomatically(8410)
            assertEquals(0L, db.syncDao().outboxSize())
            assertEquals(DeliveryStep.OK, DeliveryJournal.read(context).entries.first().step)
        } finally {
            db.close()
            SyncHealth.prefs(context).edit().clear().commit()
        }
    }

    @Test fun bootAndUpgradeNeedNoImmediateKeyAccessAndDoNotResetPendingRetries() = runBlocking<Unit> {
        val app = RuntimeEnvironment.getApplication()
        val metadata = app.getSharedPreferences("reminder_sync", Context.MODE_PRIVATE)
        val jobs = app.getSystemService(JobScheduler::class.java)
        val prefs = SyncHealth.prefs(app)
        val source = ConfigSource(config)
        val db = database()
        val store = Store()
        val cloud = ReminderCloudSync(app, db, source) { store }
        jobs.cancelAll()
        try {
            ReminderSyncJob.restoreIfConfigured(app)
            assertTrue(jobs.allPendingJobs.isEmpty())
            assertFalse(ReminderSyncJob.runPass(app, 8411, cloud)) // unconfirmed: no bootstrap
            assertTrue(store.files.isEmpty())
            cloud.confirmFirstSync(cloud.prepareFirstSync())
            source.value = null // Keystore temporarily unavailable
            metadata.edit().putString("provider", config.provider.id).commit()
            ReminderSyncJob.restoreIfConfigured(app)
            ReminderSyncJob.restoreIfConfigured(app)
            assertEquals(setOf(8410, 8411), jobs.allPendingJobs.map { it.id }.toSet())
            assertTrue(jobs.allPendingJobs.all { it.isPersisted && it.requiredNetwork != null })
            assertTrue(ReminderSyncJob.runPass(app, 8411, cloud))
            val later = System.currentTimeMillis() + 3_600_000L
            ReminderSyncJob.requestCatchUp(app, SyncWindow.Signal.IDLE_EXIT, later)
            assertEquals(5_000L, jobs.getPendingJob(8411)!!.minLatencyMillis)
            source.value = config
            assertFalse(ReminderSyncJob.runPass(app, 8411, cloud))
            assertTrue(prefs.contains(SyncHealth.BACKGROUND_OK))
            ReminderSyncJob.setEnabled(app, false)
            ReminderSyncJob.restoreIfConfigured(app)
            ReminderSyncJob.requestCatchUp(app, SyncWindow.Signal.SCREEN_ON, later)
            assertTrue(jobs.allPendingJobs.isEmpty())
            assertFalse(ReminderSyncJob.runPass(app, 8411, cloud))
        } finally {
            metadata.edit().clear().commit()
            prefs.edit().clear().commit()
            jobs.cancelAll()
            db.close()
        }
    }

    @Test fun screenAndIdleWindowsRespectStalenessAndUseOneNetworkConstrainedJob() {
        val app = RuntimeEnvironment.getApplication()
        val metadata = app.getSharedPreferences("reminder_sync", Context.MODE_PRIVATE)
        val jobs = app.getSystemService(JobScheduler::class.java)
        val prefs = SyncHealth.prefs(app)
        val window = SyncWindow()
        val now = System.currentTimeMillis()
        val interval = 15L * 60_000
        jobs.cancelAll()
        try {
            assertNull(window.opportunity(Intent.ACTION_SCREEN_ON, false, false, false))
            assertNull(window.opportunity(Intent.ACTION_SCREEN_OFF, false, false, false))
            assertNull(window.opportunity(PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED, false, true, false))
            assertNull(window.opportunity(PowerManager.ACTION_DEVICE_LIGHT_IDLE_MODE_CHANGED, false, false, true))
            assertNull(window.opportunity(PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED, false, false, true))
            val exit = requireNotNull(window.opportunity(PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED, false, false, false))
            val light = requireNotNull(window.opportunity(PowerManager.ACTION_DEVICE_LIGHT_IDLE_MODE_CHANGED, false, false, false))
            val screen = requireNotNull(window.opportunity(Intent.ACTION_SCREEN_ON, true, false, false))
            ReminderSyncJob.requestCatchUp(app, exit, now)
            assertTrue(jobs.allPendingJobs.isEmpty())
            metadata.edit().putString("provider", config.provider.id).commit()
            prefs.edit().putLong(SyncHealth.LAST, now).commit()
            ReminderSyncJob.requestCatchUp(app, screen, now + interval - 1)
            assertTrue(jobs.allPendingJobs.isEmpty())
            ReminderSyncJob.requestCatchUp(app, exit, now + interval)
            val job = jobs.allPendingJobs.single()
            assertEquals(ReminderSyncJob.PENDING, job.id)
            assertEquals(0L, job.minLatencyMillis)
            assertNotNull(job.requiredNetwork)
            assertTrue(job.isPersisted)
            jobs.cancel(job.id)
            repeat(50) { ReminderSyncJob.requestCatchUp(app, light, now + interval + it) }
            assertTrue(jobs.allPendingJobs.isEmpty())
            ReminderSyncJob.requestCatchUp(app, screen, now + 5 * interval)
            assertEquals(1, jobs.allPendingJobs.size)
        } finally {
            jobs.cancelAll()
            metadata.edit().clear().commit()
            prefs.edit().clear().commit()
        }
    }

    @Test fun freshWindowSkipsDuplicateTransferButCannotSwallowNewOutbox() = runBlocking<Unit> {
        val app = RuntimeEnvironment.getApplication()
        val db = database()
        val store = Store()
        val cloud = ReminderCloudSync(app, db, ConfigSource(config)) { store }
        try {
            cloud.confirmFirstSync(cloud.prepareFirstSync())
            var lists = 0
            store.beforeList = { lists++ }
            assertFalse(ReminderSyncJob.runPass(app, 8411, cloud, opportunity = true))
            assertEquals(0, lists)
            assertFalse(SyncHealth.prefs(app).contains(SyncHealth.BACKGROUND_OK))
            ReminderRepository(db).save(item.copy(dueLocal = "2039-03-01T17:00:00"))
            assertFalse(ReminderSyncJob.runPass(app, 8411, cloud, opportunity = true))
            assertTrue(lists > 0)
            assertTrue(db.syncDao().pending(1).isEmpty())
            assertEquals(1, store.files.keys.count { it.startsWith("ph1-") })
            lists = 0
            assertFalse(ReminderSyncJob.runPass(app, 8410, cloud))
            assertTrue(lists > 0) // a normal trigger is not suppressed
        } finally {
            db.close()
            SyncHealth.prefs(app).edit().clear().commit()
        }
    }

    @Test fun backgroundPassAppliesCreateRescheduleDeleteAndOverdueExactlyOnceWithoutActivity() = runBlocking<Unit> {
        val app = RuntimeEnvironment.getApplication()
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        ShadowAlarmManager.setCanScheduleExactAlarms(true)
        val alarms = shadowOf(app.getSystemService(AlarmManager::class.java))
        val notifications = app.getSystemService(NotificationManager::class.java)
        val phone = database()
        val other = database()
        val store = Store()
        val cloud = ReminderCloudSync(app, phone, ConfigSource(config)) { store }
        val sender = BoundReminderSyncSession(other, store)
        val repo = ReminderRepository(other)
        val due = LocalDateTime.now().plusDays(2).withSecond(0).withNano(0)
        fun epoch(time: LocalDateTime) = time.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        suspend fun receive() {
            sender.synchronize()
            assertFalse(ReminderSyncJob.runPass(app, ReminderSyncJob.PERIODIC, cloud))
        }
        try {
            cloud.confirmFirstSync(cloud.prepareFirstSync())
            sender.confirmFirstSync(sender.prepareFirstSync())
            val first = item.copy(repeat = "once", dueLocal = ReminderDates.formatStorage(due))
            repo.save(first)
            receive()
            assertEquals(first, phone.reminderDao().getById(first.id))
            assertEquals(epoch(due), alarms.scheduledAlarms.single().triggerAtMs)
            val moved = first.copy(title = "Changed", dueLocal = ReminderDates.formatStorage(due.plusHours(2)))
            repo.save(moved)
            receive()
            assertEquals(moved, phone.reminderDao().getById(first.id))
            assertEquals(epoch(due.plusHours(2)), alarms.scheduledAlarms.single().triggerAtMs)
            repo.delete(first.id)
            receive()
            assertNull(phone.reminderDao().getById(first.id))
            assertTrue(alarms.scheduledAlarms.isEmpty())
            assertTrue(notifications.activeNotifications.isEmpty())
            assertTrue(loadSyncConflictViews(phone).isEmpty())
            val late = first.copy(id = "late", dueLocal = ReminderDates.formatStorage(due.minusDays(3)))
            repo.save(late)
            receive()
            assertEquals(late.dueLocal, phone.reminderDao().getById(late.id)?.lastHandledLocal)
            assertEquals(1, notifications.activeNotifications.size)
            receive()
            assertEquals(1, notifications.activeNotifications.size)
            val log = ReminderDiagnostics.read(app)
            assertEquals(1, log.lines().count { it.contains("DELIVERY_CALL id=late ") })
            assertTrue(log.contains("SYNC_OK source=job-8410 applied=1"))
            assertTrue(log.contains("RECONCILE_REQUEST source=cloud-sync"))
            repo.delete(late.id)
            receive()
            // Unlike the undelivered series above, this device has a local delivery.
            // Keep its notification and history while the deletion is unresolved.
            val conflict = loadSyncConflictViews(phone).single()
            assertFalse(conflict.deletionBlocked)
            assertEquals(SeriesConflictCodec.DELETE, conflict.series?.kind)
            assertEquals(late.dueLocal, phone.reminderDao().getById(late.id)?.lastHandledLocal)
            assertEquals(1, notifications.activeNotifications.size)
            assertTrue(alarms.scheduledAlarms.isEmpty())
            receive()
            assertEquals(1, notifications.activeNotifications.size)
            assertEquals(1, ReminderDiagnostics.read(app).lines().count { it.contains("DELIVERY_CALL id=late ") })
            assertTrue(alarms.scheduledAlarms.isEmpty())
        } finally {
            phone.close()
            other.close()
            SyncHealth.prefs(app).edit().clear().commit()
        }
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
            val joined = DeliveryJournal.read(context)
            assertEquals("нет записи", joined.last(DeliveryStep.OK, DeliverySource.FOLLOW_UP))
            assertTrue(joined.entries.any { it.source == DeliverySource.FOLLOW_UP && it.step == DeliveryStep.JOINED })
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
