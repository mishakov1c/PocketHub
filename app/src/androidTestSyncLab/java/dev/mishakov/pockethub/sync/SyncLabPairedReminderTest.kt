package dev.mishakov.pockethub.sync

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.mishakov.pockethub.BuildConfig
import dev.mishakov.pockethub.data.ReminderDatabase
import dev.mishakov.pockethub.data.ReminderEntity
import dev.mishakov.pockethub.data.ReminderOccurrenceRepository
import dev.mishakov.pockethub.data.ReminderRepository
import dev.mishakov.pockethub.sync.transport.SyncLabPolicy
import dev.mishakov.pockethub.sync.transport.WebDavObjectStore
import java.time.Clock
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Explicit two-phase test; not selected by the standalone emulator workflow. */
@RunWith(AndroidJUnit4::class)
class SyncLabPairedReminderTest {
    @Test fun pair() = runBlocking<Unit> {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        assertTrue(BuildConfig.SYNC_LAB)
        assertEquals("dev.mishakov.pockethub.release.synclab", context.packageName)
        fun evidence(action: String, space: String) {
            instrumentation.sendStatus(2, android.os.Bundle().apply {
                putString("stream", "\nSYNC_LAB_ANDROID_${action} space=$space\n")
            })
        }
        val phase = InstrumentationRegistry.getArguments().getString("syncLabPairPhase")
        require(phase == "android-send" || phase == "android-return")
        val db = ReminderDatabase.getInstance(context)
        val config = SyncConfig(SyncProvider.WEBDAV, SyncLabPolicy.ROOT, "sync-lab", "synthetic-fixture-only")
        val sync = ReminderCloudSync(context, db)
        val dav = WebDavObjectStore(config.folder, config.username, config.password)
        val series = "series-7"
        val slot = "2027-02-27T08:00:00"
        val moved = "2027-02-28T16:11:00"

        if (phase == "android-send") {
            assertNull(sync.connectionId())
            assertTrue(db.reminderDao().getAllForBackup().isEmpty())
            assertTrue(dav.listNames().isEmpty())
            sync.confirmFirstSync(sync.prepareFirstSync(config))
            val space = requireNotNull(sync.connectionId())
            ReminderRepository(db).save(ReminderEntity(series, "Synthetic Sync Lab", slot, "daily", true, null, null))
            val clock = Clock.fixed(Instant.parse("2027-02-27T00:00:00Z"), ZoneOffset.UTC)
            val result = ReminderOccurrenceRepository(db, clock).move(series, listOf(slot), null, LocalDateTime.parse(moved))
            assertTrue(result.applied)
            sync.synchronize(config)
            assertEquals(3, dav.listNames().size)
            assertTrue(db.syncDao().pending(1).isEmpty())
            evidence("SENT", space)
        } else {
            val space = requireNotNull(sync.connectionId())
            assertEquals(space, InstrumentationRegistry.getArguments().getString("syncLabPairSpace"))
            assertEquals(moved, db.occurrenceDao().getForSeries(series).single().effectiveLocal)
            assertEquals(4, dav.listNames().size)
            sync.synchronize(config)
            val installed = db.occurrenceDao().getForSeries(series).single()
            assertEquals("snoozed", installed.state)
            assertEquals(slot, installed.originalSlot)
            assertEquals("2027-02-28T16:21:00", installed.effectiveLocal)
            assertEquals(slot, db.reminderDao().getById(series)?.dueLocal)
            assertTrue(db.syncDao().pending(1).isEmpty())
            sync.synchronize(config)
            assertEquals(4, dav.listNames().size)
            evidence("RETURNED", space)
        }
    }
}
