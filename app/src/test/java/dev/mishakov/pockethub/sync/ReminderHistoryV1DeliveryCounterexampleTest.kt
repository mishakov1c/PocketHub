package dev.mishakov.pockethub.sync

import androidx.room.Room
import dev.mishakov.pockethub.data.PocketHubBackup
import dev.mishakov.pockethub.data.ReminderDatabase
import dev.mishakov.pockethub.data.ReminderEntity
import dev.mishakov.pockethub.data.ReminderOccurrenceEntity
import dev.mishakov.pockethub.data.ReminderRepository
import dev.mishakov.pockethub.data.deliveryGroups
import dev.mishakov.pockethub.data.nextScheduledUnseen
import dev.mishakov.pockethub.model.OccurrenceState
import dev.mishakov.pockethub.model.ReminderDates
import dev.mishakov.pockethub.model.ReminderOccurrenceIdentity
import java.time.ZonedDateTime
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * V1 MOVED is a genuinely deliverable override on a fresh peer. Do not
 * overload it as a notification-free historical correction.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class ReminderHistoryV1DeliveryCounterexampleTest {
    @Test fun freshPeerTreatsElapsedMovedAsDeliverableButClosedStatesAsInert() = runBlocking {
        val original = "2026-12-11T09:00:00"
        val effective = "2026-12-11T10:15:00"
        val later = ZonedDateTime.parse("2026-12-12T12:00:00Z")
        val series = ReminderEntity(
            "history-fixture", "Synthetic history reminder", original, "daily", true, null, null
        )
        val slot = requireNotNull(ReminderDates.parseStorage(original))
        val occurrenceId = ReminderOccurrenceIdentity.id(series.id, slot)

        for (state in listOf(OccurrenceState.MOVED, OccurrenceState.SKIPPED, OccurrenceState.COMPLETED)) {
            val app = RuntimeEnvironment.getApplication()
            val database = Room.inMemoryDatabaseBuilder(app, ReminderDatabase::class.java).build()
            try {
                ReminderRepository(database).save(series)
                assertNull("fresh peer has no installed closed ancestor", database.occurrenceDao().getById(occurrenceId))
                val incoming = ReminderOccurrenceEntity(
                    id = occurrenceId,
                    seriesId = series.id,
                    originalSlot = original,
                    state = state.key,
                    effectiveLocal = if (state == OccurrenceState.SKIPPED) null else effective
                )
                val change = SyncChange(
                    occurrenceId, SyncRevision(100, "fixture-peer"), ReminderOccurrenceCodec.encode(incoming)
                )
                val store = ReminderSyncStore(database)
                assertEquals(ChangeRelation.NEWER, store.applyOccurrenceRemote(change))
                assertEquals(ChangeRelation.IDENTICAL, store.applyOccurrenceRemote(change))
                val stored = requireNotNull(database.occurrenceDao().getById(occurrenceId))
                val installedSeries = requireNotNull(database.reminderDao().getById(series.id))
                assertNull(stored.deliveredLocal)
                val groups = installedSeries.deliveryGroups(later, listOf(stored))
                val containsException = groups.any { occurrenceId in it.exceptionIds }
                val reprojectsOriginal = groups.any { it.plannedSlot == slot }
                assertFalse("the original slot must not be projected a second time", reprojectsOriginal)
                when (state) {
                    OccurrenceState.MOVED -> {
                        assertTrue("an elapsed v1 move can still be delivered on a fresh peer", containsException)
                        val group = groups.single { occurrenceId in it.exceptionIds }
                        assertEquals(ReminderDates.parseStorage(effective), group.effectiveLocal)
                    }
                    else -> assertFalse("closed state must stay inert: $state", containsException)
                }
                if (state == OccurrenceState.SKIPPED) {
                    assertEquals(OccurrenceState.SKIPPED.key, stored.state)
                    assertNull("v1 skip must not fabricate an effective time", stored.effectiveLocal)
                    assertNull("wire import must not create local timing evidence", stored.localAudit)
                    val beforeClosed = ZonedDateTime.parse("2026-12-10T12:00:00Z")
                    val next = requireNotNull(ReminderDates.parseStorage("2026-12-12T09:00:00"))
                    assertEquals(next, installedSeries.nextScheduledUnseen(beforeClosed, listOf(stored)))
                    assertTrue(groups.any { it.plannedSlot == next })

                    val oldSpace = "12345678-1234-4123-8123-123456789abc"
                    database.syncDao().bindConnection(SyncConnectionEntity(spaceId = oldSpace))
                    assertEquals(oldSpace, database.syncDao().connection()?.spaceId)
                    val decodedBackup = PocketHubBackup(app, database).export().inputStream()
                        .use { PocketHubBackup.read(it) }
                    val restored = Room.inMemoryDatabaseBuilder(app, ReminderDatabase::class.java).build()
                    try {
                        PocketHubBackup(app, restored).restore(decodedBackup)
                        assertNull("logical backup must not attach to the old cloud", restored.syncDao().connection())
                        val restoredSkip = requireNotNull(restored.occurrenceDao().getById(occurrenceId))
                        val restoredSeries = requireNotNull(restored.reminderDao().getById(series.id))
                        assertEquals(stored, restoredSkip)
                        assertNull(restoredSkip.effectiveLocal)
                        assertNull(restoredSkip.localAudit)
                        assertEquals(next, restoredSeries.nextScheduledUnseen(beforeClosed, listOf(restoredSkip)))
                        val restoredGroups = restoredSeries.deliveryGroups(later, listOf(restoredSkip))
                        assertTrue(restoredGroups.any { it.plannedSlot == next })
                        assertFalse(restoredGroups.any { it.plannedSlot == slot || occurrenceId in it.exceptionIds })
                    } finally {
                        restored.close()
                    }
                }
                assertEquals(series.repeat, installedSeries.repeat)
                assertEquals(series.dueLocal, installedSeries.dueLocal)
            } finally {
                database.close()
            }
        }
    }
}
