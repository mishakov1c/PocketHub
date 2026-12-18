package dev.mishakov.pockethub.sync

import android.app.AlarmManager
import android.app.PendingIntent
import android.app.job.JobScheduler
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.mishakov.pockethub.BuildConfig
import dev.mishakov.pockethub.data.ReminderDatabase
import dev.mishakov.pockethub.data.ReminderEntity
import dev.mishakov.pockethub.model.ReminderDates
import dev.mishakov.pockethub.notifications.ReminderAlarmReceiver
import dev.mishakov.pockethub.notifications.ReminderDiagnostics
import dev.mishakov.pockethub.notifications.ReminderScheduler
import dev.mishakov.pockethub.sync.transport.SyncLabPolicy
import dev.mishakov.pockethub.sync.transport.SyncWire
import dev.mishakov.pockethub.sync.transport.WebDavObjectStore
import java.io.File
import java.time.LocalDateTime
import java.time.ZoneId
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SyncLabNaturalReminderJobTest {
    @Test fun naturallyDispatchedJobImportsAndRegistersAlarm() = runBlocking<Unit> {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        assertTrue(BuildConfig.SYNC_LAB)
        assertEquals("dev.mishakov.pockethub.release.synclab", context.packageName)
        val database = ReminderDatabase.getInstance(context)
        val config = SyncConfig(SyncProvider.WEBDAV, SyncLabPolicy.ROOT, "sync-lab", "synthetic-fixture-only")
        val dav = WebDavObjectStore(config.folder, config.username, config.password)
        val cloud = ReminderCloudSync(context, database)
        val scheduler = context.getSystemService(JobScheduler::class.java)
        val alarmManager = context.getSystemService(AlarmManager::class.java)
        val prefs = SyncHealth.prefs(context)
        val id = ReminderSyncJob.PENDING
        val target = Intent(context, ReminderAlarmReceiver::class.java).setAction(ReminderScheduler.ACTION_ALARM)
        fun pendingAlarm(): PendingIntent? = PendingIntent.getBroadcast(context, 1, target,
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE)

        assertNull(cloud.connectionId())
        assertTrue(dav.listNames().isEmpty())
        assertTrue(database.reminderDao().getAllForBackup().isEmpty())
        // Only establish the empty binding here. Seed the peer revision after
        // first sync, so no foreground path can import the actual reminder.
        cloud.confirmFirstSync(cloud.prepareFirstSync(config))
        val time = LocalDateTime.now().plusMinutes(7).withSecond(0).withNano(0)
        val row = ReminderEntity("synthetic-natural-job", "Synthetic background check",
            ReminderDates.formatStorage(time), "once", true, null, null)
        val remote = SyncChange(row.id, SyncRevision(1, "synthetic-lab-peer"), ReminderSyncCodec.encode(row))
        assertTrue(dav.putNew(SyncWire.name(remote.revision), SyncWire.encode(
            SyncEnvelope(ReminderSyncCollections.REMINDERS, remote))))
        assertNull(database.reminderDao().getById(row.id))
        // Empty-profile reconciliation creates the PendingIntent token before
        // cancelling its AlarmManager entry. Token existence alone does not
        // mean there is an alarm; require the new ALARM_SET epoch below.
        AndroidSyncConfigSource(context).save(config)
        assertEquals(config, AndroidSyncConfigSource(context).load())
        ReminderDiagnostics.clear(context)
        val journal = File(context.filesDir, "reminder-diagnostics.log")
        val baseline = prefs.getLong(SyncHealth.BACKGROUND_OK, 0L)
        val allowed = listOf("SYNC_JOB_SCHEDULED id=$id", "SYNC_JOB_START id=$id",
            "SYNC_JOB_REAL id=$id", "SYNC_COMMIT applied=1", "ALARM_SET ",
            "SYNC_OK source=job-$id applied=1 uploaded=0 pending=false")
        fun stage(line: String): Int = allowed.indexOfFirst { line.contains(" $it") }
        fun events(): List<String> = journal.readLines(Charsets.UTF_8)
        fun evidence(value: String) {
            instrumentation.sendStatus(2, Bundle().apply { putString("stream", "\n$value\n") })
        }
        try {
            // Real enqueue only, not onStartJob(), runPass(), dispatch,
            // cmd jobscheduler run, foreground sync, or device overrides.
            ReminderSyncJob.schedulePending(context)
            assertEquals(context.packageName, scheduler.getPendingJob(id)?.service?.packageName)
            val deadline = SystemClock.elapsedRealtime() + 150_000L
            while ((prefs.getLong(SyncHealth.BACKGROUND_OK, 0L) <= baseline || events().none { stage(it) == 5 }) &&
                SystemClock.elapsedRealtime() < deadline) delay(500)
            val trace = events()
            val found = trace.map(::stage).filter { it >= 0 }.distinct()
            val elapsed = Regex(" elapsed=([0-9]+) ")
            val times = trace.mapNotNull { line ->
                val index = stage(line)
                val millis = elapsed.find(line)?.groupValues?.get(1)?.toLongOrNull()
                if (index < 0 || millis == null) null else index to millis
            }.distinctBy { it.first }
            val scheduledAt = times.firstOrNull { it.first == 0 }?.second
            evidence("SYNC_LAB_NATURAL_JOB stages=" + times.joinToString(",") {
                allowed[it.first] + "+" + (scheduledAt?.let { baselineMs -> it.second - baselineMs } ?: -1L) + "ms"
            })
            if (prefs.getLong(SyncHealth.BACKGROUND_OK, 0L) <= baseline) {
                val scheduled = found.contains(0)
                val started = found.contains(1)
                val reason = if (android.os.Build.VERSION.SDK_INT >= 34)
                    scheduler.getPendingJobReason(id).toString() else "unavailable"
                val failed = trace.any { it.contains(" SYNC_FAILURE ") || it.contains(" SYNC_JOB_CONFIG_UNAVAILABLE ") }
                throw AssertionError(if (!scheduled) "Job 8411 not scheduled"
                    else if (!started) "Job 8411 scheduler deferral: pending reason code $reason after 150s"
                    else "Job 8411 dispatched but not complete: failure observed=$failed, pending reason code $reason")
            }
            assertEquals(allowed.indices.toList(), found)
            assertFalse(trace.any { it.contains(" SYNC_FOREGROUND_") || it.contains(" SYNC_START source=manual") })
            assertEquals(row.dueLocal, database.reminderDao().getById(row.id)?.dueLocal)
            assertTrue(database.syncDao().pending(1).isEmpty())
            val epoch = time.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
            assertTrue(trace.any { it.contains(" ALARM_SET mode=") && it.endsWith("epochMs=$epoch") })
            assertEquals(context.packageName, pendingAlarm()?.creatorPackage)
            evidence("SYNC_LAB_NATURAL_JOB_PASS job=8411 imported=1 alarm_registered=true delivery_not_tested=true")
        } finally {
            scheduler.cancel(id)
            pendingAlarm()?.let { alarmManager.cancel(it); it.cancel() }
        }
    }
}
