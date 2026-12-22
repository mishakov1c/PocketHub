package dev.mishakov.pockethub.notifications

import android.Manifest
import android.app.AlarmManager
import android.app.Application
import android.app.NotificationManager
import android.content.Context
import android.content.ContextWrapper
import android.os.PowerManager
import android.content.Intent
import android.content.SharedPreferences
import dev.mishakov.pockethub.sync.SyncHealth
import dev.mishakov.pockethub.sync.SyncPassResult
import java.io.IOException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.launch
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class DeliveryJournalTest {
    private val app: Application get() = RuntimeEnvironment.getApplication()

    @Test fun boundedHistoryKeepsIndependentSuccessTimesAndIgnoresUntrustedText() {
        DeliveryJournal.record(app, DeliverySource.LIST_PULL, DeliveryStep.START)
        DeliveryJournal.record(app, DeliverySource.LIST_PULL, DeliveryStep.OK)
        repeat(DeliveryJournal.LIMIT + 2) {
            DeliveryJournal.record(app, DeliverySource.LIST_SYNC, DeliveryStep.APPLIED, count = it)
        }
        val history = DeliveryJournal.read(ContextWrapper(app))
        assertEquals(DeliveryJournal.LIMIT, history.entries.size)
        assertEquals(DeliveryJournal.LIMIT + 1, history.entries.first().count)
        assertNotEquals("нет записи", history.last(DeliveryStep.OK, DeliverySource.LIST_PULL))
        assertEquals("нет записи", history.last(DeliveryStep.OK, DeliverySource.LIST_SYNC))
        assertNull(DeliveryEntry.parse("1|LIST_PULL|SECRET|false|null|null|null"))
        assertNull(DeliveryEntry.parse("1|LIST_PULL|OK|false|null|null|SECRET"))
        assertNull(DeliveryEntry.parse("malformed"))
    }

    @Test fun testAlarmDoesNotReplaceRealAlarmOrChangeRealDeliveryTime() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val manager = app.getSystemService(AlarmManager::class.java)
        val real = android.app.PendingIntent.getBroadcast(app, 1, Intent(app, ReminderAlarmReceiver::class.java)
            .setAction(ReminderScheduler.ACTION_ALARM), android.app.PendingIntent.FLAG_IMMUTABLE)
        manager.set(AlarmManager.RTC_WAKEUP, System.currentTimeMillis() + 80_000, real)
        val now = System.currentTimeMillis()
        val due = DiagnosticAlarm.schedule(app)
        assertTrue(due in now + 60_000..System.currentTimeMillis() + 60_000)
        assertEquals(2, shadowOf(manager).scheduledAlarms.size)
        val test = shadowOf(manager).scheduledAlarms.single { it.operation != real }
        val intent = shadowOf(requireNotNull(test.operation)).savedIntent
        assertEquals(DiagnosticAlarm.ACTION, intent.action)
        ReminderAlarmReceiver().onReceive(app, intent)
        val events = DeliveryJournal.read(app)
        assertEquals(DeliveryStep.POST, events.entries.first().step)
        assertEquals(due, events.entries.first().due)
        assertNull(events.posted)
        assertNotNull(events.entries.first().trace)
        assertEquals(1, events.entries.map { it.trace }.distinct().size)
        assertTrue(events.entries.all { it.source == DeliverySource.TEST })
        assertTrue(app.getSystemService(NotificationManager::class.java).activeNotifications.any { it.tag == "delivery-test" })
    }

    @Test fun clearingLeavesRealScheduleAndAutoSyncAlone() {
        val due = System.currentTimeMillis() + 90_000
        DeliveryJournal.record(app, DeliverySource.ALARM, DeliveryStep.SET, due)
        DeliveryJournal.record(app, DeliverySource.PERIODIC, DeliveryStep.START)
        SyncHealth.prefs(app).edit().putBoolean(SyncHealth.AUTO, false).apply()
        DeliveryJournal.clear(app)
        val history = DeliveryJournal.read(app)
        assertTrue(history.entries.isEmpty())
        assertEquals(due, history.next)
        assertEquals("нет записи", history.last(DeliveryStep.START, DeliverySource.PERIODIC))
        assertFalse(SyncHealth.enabled(app))
    }

    @Test fun cancelledManualExchangeKeepsTraceAndMetricsAcrossDispatchers() = runBlocking<Unit> {
        val caller = Thread.currentThread()
        val context = app
        val started = kotlinx.coroutines.CompletableDeferred<Long>()
        val job = launch {
            SyncHealth.exchange(context, "manual") {
                assertNotSame(caller, Thread.currentThread())
                val progress = requireNotNull(kotlinx.coroutines.currentCoroutineContext()[
                    dev.mishakov.pockethub.sync.ExchangeProgress])
                progress.stage = DeliveryStage.DOWNLOAD
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    assertEquals(progress.trace, DeliveryTrace.current())
                    dev.mishakov.pockethub.sync.transport.transferCount("requests")
                    started.complete(progress.trace)
                    kotlinx.coroutines.awaitCancellation()
                }
            }
        }
        val id = kotlinx.coroutines.withTimeout(15_000L) { started.await() }
        job.cancel()
        job.join()
        assertTrue(job.isCancelled)
        assertFalse(SyncHealth.running)
        val entry = DeliveryJournal.read(context).entries.first()
        assertEquals(id, entry.trace)
        assertEquals(DeliveryStep.CANCEL, entry.step)
        assertEquals(DeliveryStage.DOWNLOAD, entry.stage)
        assertEquals(1, entry.exchange?.requests)
        assertFalse(SyncHealth.prefs(context).contains(SyncHealth.LAST))
    }

    @Test fun partialCloudExchangePreservesLastFullAndExportsOperationTotals() = runBlocking<Unit> {
        val prefs = SyncHealth.prefs(app)
        prefs.edit().clear().putLong(SyncHealth.LAST, 1L).commit()
        SyncHealth.exchange(app, "manual") {
            val ctx = kotlinx.coroutines.currentCoroutineContext()
            val progress = requireNotNull(ctx[dev.mishakov.pockethub.sync.ExchangeProgress])
            progress.retries++
            val observer = requireNotNull(ctx[dev.mishakov.pockethub.sync.transport.ReminderTransferObserver])
            observer.count("requests", 7)
            observer.count("found", 9)
            observer.count("cached", 6)
            observer.count("downloaded", 3)
            SyncPassResult(2, 1, true)
        }
        assertEquals(1L, prefs.getLong(SyncHealth.LAST, 0L))
        assertTrue(prefs.getLong(SyncHealth.CLOUD, 0L) > 1L)
        assertEquals(prefs.getLong(SyncHealth.CLOUD, 0L), prefs.getLong(SyncHealth.ATTEMPT, Long.MAX_VALUE))
        assertEquals("partial", prefs.getString(SyncHealth.CLOUD_KIND, null))
        assertTrue(SyncHealth.cloudDetails(prefs.all).contains("частичный"))
        val result = DeliveryJournal.read(app).entries.first()
        val row = requireNotNull(result.exchange)
        assertEquals(DeliveryStep.PARTIAL, result.step)
        assertEquals(listOf(7, 9, 6, 3, 2, 1, 1),
            listOf(row.requests, row.found, row.cached, row.downloaded, row.applied, row.sent, row.retries))
        assertTrue(row.duration >= 0)
        assertTrue(deliveryReport(app).export().fullText.contains("из кеша 6"))
    }

    @Test fun manualSuccessAndFailedExchangeAreNotBackgroundSuccessAndExportIsTyped() = runBlocking<Unit> {
        val privateText = "https://private.invalid/secret-title"
        ReminderDiagnostics.record(app, privateText)
        SyncHealth.exchange(app, "manual") { SyncPassResult(1, 0, false) }
        assertTrue(runCatching {
            SyncHealth.exchange(app, "manual") { throw IOException(privateText) }
        }.isFailure)
        val history = DeliveryJournal.read(app)
        assertEquals(DeliveryStep.NETWORK, history.entries.first().step)
        assertEquals("нет записи", history.last(DeliveryStep.OK, DeliverySource.PERIODIC))
        assertNotEquals("нет записи", history.last(DeliveryStep.OK, DeliverySource.MANUAL))
        val report = deliveryReport(app).export()
        assertTrue(report.fullText.contains("8522"))
        assertTrue(report.fullText.contains("Doze"))
        assertFalse(report.recentText.contains("private.invalid"))
        assertFalse(ReminderDiagnostics.exportFile(app, report).readText().contains("secret-title"))
    }

    @Test fun exportedCacheIsBoundedAndClearingDoesNotRemoveOtherFiles() {
        val report = DeliveryReport(emptyList(), listOf("test")).export()
        val copies = List(6) { ReminderDiagnostics.exportFile(app, report) }
        assertEquals(4, copies.count { it.exists() })
        val other = java.io.File(app.cacheDir, "diagnostics/other.txt").apply { writeText("keep") }
        ReminderDiagnostics.clear(app)
        assertTrue(copies.none { it.exists() })
        assertEquals("keep", other.readText())
    }

    @Test fun sevenDayLimitAlsoExpiresSummaryAndOldExportsButPreservesScheduledAlarm() = runBlocking<Unit> {
        val now = System.currentTimeMillis()
        val expired = now - DeliveryJournal.RETENTION_MS - 60_000
        val stale = "$expired|ALARM|POST|true|null|null|null"
        val legacy = "$now|PERIODIC|START|false|null|null|null"
        val future = now + 600_000L
        val prefs = app.getSharedPreferences("delivery_journal_v1", Context.MODE_PRIVATE)
        prefs.edit().putString("events", "$legacy\n$stale")
            .putString("posted", stale).putLong("PERIODIC_OK", expired).putLong("alarm", future).apply()
        val copy = ReminderDiagnostics.exportFile(app, DeliveryReport(emptyList(), listOf("old")).export())
        assertTrue(copy.setLastModified(expired))
        val report = deliveryReport(app).export()
        assertTrue(report.summary.contains("завершение не подтверждено"))
        assertFalse(copy.exists())
        val history = DeliveryJournal.read(app)
        assertEquals(DeliveryStep.START, history.entries.single().step)
        assertNull(history.entries.single().trace)
        assertNull(history.posted)
        assertEquals(future, history.next)
        assertFalse(prefs.contains("PERIODIC_OK"))
        assertFalse(prefs.contains("posted"))
        assertFalse(prefs.getString("events", "")!!.contains(stale))
        assertNull(DeliveryEntry.parse("$legacy|private text"))
    }

    @Test fun partialAndConflictingExchangesNeverProduceASuccess() = runBlocking<Unit> {
        for (result in listOf(SyncPassResult(1, 1, true), SyncPassResult(1, 0, false, 1))) {
            assertFalse(result.complete)
            SyncHealth.exchange(app, "manual") { result }
            val history = DeliveryJournal.read(app)
            assertEquals("нет записи", history.last(DeliveryStep.OK, DeliverySource.MANUAL))
            assertFalse(SyncHealth.prefs(app).contains(SyncHealth.LAST))
            assertEquals(if (result.morePending) DeliveryStep.PARTIAL else DeliveryStep.CONFLICT,
                history.entries.first().step)
            assertNotNull(history.entries.first().trace)
            assertEquals(history.entries.first().trace, history.entries[1].trace)
        }
        assertTrue(SyncPassResult(0, 0, false).complete)
    }

    @Test fun androidStopReasonSurvivesCancellationOnlyForThatJobAndRun() = runBlocking<Unit> {
        val origin = DeliverySource.PERIODIC
        val reason = DeliveryStop.from(android.app.job.JobParameters.STOP_REASON_QUOTA)
        assertEquals(DeliveryStop.QUOTA, reason)
        assertEquals(DeliveryStop.UNAVAILABLE, DeliveryStop.from(null))
        assertEquals(DeliveryStop.UNKNOWN, DeliveryStop.from(Int.MAX_VALUE))
        DeliveryJournal.record(app, origin, DeliveryStep.STOP, trace = 11L, stop = reason)
        DeliveryJournal.record(app, DeliverySource.PENDING, DeliveryStep.CANCEL, trace = 11L)
        DeliveryJournal.record(app, origin, DeliveryStep.CANCEL, trace = 12L)
        DeliveryJournal.record(app, origin, DeliveryStep.CANCEL, trace = 11L, stage = DeliveryStage.DOWNLOAD)
        val rows = DeliveryJournal.read(app).entries
        assertEquals(listOf(reason, null, null, reason), rows.map { it.stop })
        assertEquals(DeliveryStep.CANCEL, rows.first().step)
        assertEquals(DeliveryStep.STOP, rows.last().step)
        val snapshot = deliveryReport(app).export()
        assertTrue(snapshot.summary.contains(reason.title))
        assertTrue(snapshot.fullText.contains("ID 0000000b"))
        assertNull(DeliveryEntry.parse("1|PERIODIC|STOP|false|null|null|null|11|private text"))
    }

    @Test fun thermalStatusIsSampledIndependentlyFromTheAndroidStopReason() = runBlocking<Unit> {
        val power = shadowOf(requireNotNull(app.getSystemService(PowerManager::class.java)))
        power.setCurrentThermalStatus(PowerManager.THERMAL_STATUS_SEVERE)
        val reason = DeliveryStop.from(android.app.job.JobParameters.STOP_REASON_DEVICE_STATE)
        DeliveryJournal.record(app, DeliverySource.LIST_PULL, DeliveryStep.STOP, trace = 78L, stop = reason)
        power.setCurrentThermalStatus(PowerManager.THERMAL_STATUS_NONE)
        DeliveryJournal.record(app, DeliverySource.LIST_PULL, DeliveryStep.CANCEL, trace = 78L)
        val entries = DeliveryJournal.read(app).entries
        assertEquals(listOf(DeliveryThermal.NONE, DeliveryThermal.SEVERE), entries.map { it.thermal })
        assertTrue(entries.all { it.stop == DeliveryStop.DEVICE })
        val report = deliveryReport(app).export()
        assertTrue(report.summary.contains("Тепловые ограничения сейчас · нет"))
        assertTrue(report.fullText.contains("Тепловые ограничения при событии: сильные"))
        assertTrue(report.summary.contains(DeliveryStop.DEVICE.title))
        assertFalse(report.fullText.contains("перегрев", ignoreCase = true))
        assertFalse(report.fullText.contains("HyperOS", ignoreCase = true))
    }

    @Test fun thermalStatusIsTypedAndOldRecordsNeverAcquireANewMeasurement() {
        assertEquals(DeliveryThermal.UNAVAILABLE, DeliveryThermal.read(28) { fail("old API"); 0 })
        assertEquals(DeliveryThermal.UNKNOWN, DeliveryThermal.read(29) { null })
        assertEquals(DeliveryThermal.UNKNOWN, DeliveryThermal.read(33) { Int.MAX_VALUE })
        assertEquals(DeliveryThermal.UNKNOWN, DeliveryThermal.read(35) { throw SecurityException("private") })
        assertEquals(DeliveryThermal.UNKNOWN, DeliveryThermal.read(35) { throw NoSuchMethodError() })
        val levels = listOf(DeliveryThermal.NONE, DeliveryThermal.LIGHT, DeliveryThermal.MODERATE,
            DeliveryThermal.SEVERE, DeliveryThermal.CRITICAL, DeliveryThermal.EMERGENCY, DeliveryThermal.SHUTDOWN)
        levels.forEachIndexed { code, level -> assertEquals(level, DeliveryThermal.read(29) { code }) }
        val raw = "1|LIST_SYNC|STOP|false|null|null|null"
        for (line in listOf(raw, "$raw|11", "$raw|11|QUOTA")) {
            val old = requireNotNull(DeliveryEntry.parse(line))
            assertNull(old.thermal)
            assertTrue(old.describe().contains("нет замера"))
            assertEquals(old, DeliveryEntry.parse(old.encode()))
        }
        assertNull(DeliveryEntry.parse("$raw|11|QUOTA|private text"))
    }

    @Test fun diagnosticWriteFailureIsIsolated() {
        val broken = object : ContextWrapper(app) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = error("unavailable")
        }
        DeliveryJournal.record(broken, DeliverySource.ALARM, DeliveryStep.RECEIVE)
    }
}
