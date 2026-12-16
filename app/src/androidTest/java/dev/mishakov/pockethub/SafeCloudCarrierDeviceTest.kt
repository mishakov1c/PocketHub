package dev.mishakov.pockethub

import android.app.NotificationManager
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.mishakov.pockethub.data.ReminderDatabase
import dev.mishakov.pockethub.data.ReminderEntity
import dev.mishakov.pockethub.data.ReminderRepository
import dev.mishakov.pockethub.model.ReminderDates
import dev.mishakov.pockethub.notifications.ReminderScheduler
import dev.mishakov.pockethub.notifications.SafeCloudTrace
import dev.mishakov.pockethub.sync.ReminderCloudSync
import dev.mishakov.pockethub.sync.SyncConfig
import dev.mishakov.pockethub.sync.SyncProvider
import java.time.LocalDateTime
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SafeCloudCarrierDeviceTest {
    @Test fun nativeWindowsEventEntersAndroidAndSafeTraceContainsNoRecordData() = runBlocking {
        val c = InstrumentationRegistry.getInstrumentation().targetContext
        val db = ReminderDatabase.getInstance(c)
        val dao = db.reminderDao()
        assertNull(db.syncDao().connection())
        val scheduler = ReminderScheduler(c, dao, db.occurrenceDao())
        val sync = ReminderCloudSync(c, db)
        val config = SyncConfig(SyncProvider.WEBDAV, "https://10.0.2.2:8843/fixture/", "ci-user", "ci-disposable")
        val importedId = "synthetic-trace-row"
        val localId = "ci-local-delivery"
        SafeCloudTrace.setEnabled(c, true)
        try {
            val preview = sync.prepareFirstSync(config)
            sync.confirmFirstSync(preview)
            val item = requireNotNull(dao.getById(importedId))
            assertEquals("private synthetic title", item.title)
            assertEquals("2026-12-17T09:00:00", item.dueLocal)
            assertEquals("daily", item.repeat)
            assertTrue(item.active)
            assertEquals("1598747e-129d-437e-9622-ee04bad8a1ce", sync.connectionId())
            sync.synchronize(config, retries = 1)
            scheduler.reconcile("ci-imported-carrier")
            // Prove actual receipt/notification separately: do not rewrite the native carrier's due time.
            val due = ReminderDates.formatStorage(LocalDateTime.now().plusSeconds(12))
            ReminderRepository(dao).save(ReminderEntity(localId, "private CI delivery", due, "once", true, null, null))
            scheduler.reconcile("ci-local-delivery")
            val nm = c.getSystemService(NotificationManager::class.java)
            withTimeout(100_000) {
                while (nm.activeNotifications.none { it.tag == "reminder:$localId" }) delay(250)
            }
            val trace = requireNotNull(c.contentResolver.openInputStream(SafeCloudTrace.export(c)))
                .bufferedReader().use { it.readText() }
            for (stage in listOf("FETCH_START", "FETCH_COUNT", "SYNC_COMMIT", "SYNC_OK", "source=MANUAL",
                "RECONCILE_END", "ALARM_SET", "RECEIVER_ENTER", "NOTIFY_REQUEST", "NOTIFY_RETURNED"))
                assertTrue("Missing trace stage $stage", trace.contains(stage))
            for (privateField in listOf(importedId, localId, item.title, item.dueLocal, "10.0.2.2", "ci-disposable", "1598747e-"))
                assertFalse("Export leaked private field", trace.contains(privateField))
            c.filesDir.resolve("ci-safe-cloud-trace.txt").writeText(trace)
        } finally {
            SafeCloudTrace.setEnabled(c, false)
        }
    }
}
