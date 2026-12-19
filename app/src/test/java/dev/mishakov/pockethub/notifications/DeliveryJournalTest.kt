package dev.mishakov.pockethub.notifications

import android.Manifest
import android.app.AlarmManager
import android.app.Application
import android.app.NotificationManager
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.SharedPreferences
import dev.mishakov.pockethub.sync.SyncHealth
import dev.mishakov.pockethub.sync.SyncPassResult
import java.io.IOException
import kotlinx.coroutines.runBlocking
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

    @Test fun diagnosticWriteFailureIsIsolated() {
        val broken = object : ContextWrapper(app) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = error("unavailable")
        }
        DeliveryJournal.record(broken, DeliverySource.ALARM, DeliveryStep.RECEIVE)
    }
}
