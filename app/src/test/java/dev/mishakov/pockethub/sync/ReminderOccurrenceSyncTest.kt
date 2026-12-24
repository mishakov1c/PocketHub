package dev.mishakov.pockethub.sync

import android.app.Application
import androidx.room.Room
import dev.mishakov.pockethub.data.ReminderDatabase
import dev.mishakov.pockethub.data.ReminderEntity
import dev.mishakov.pockethub.data.ReminderOccurrenceEntity
import dev.mishakov.pockethub.data.ReminderOccurrenceRepository
import dev.mishakov.pockethub.data.ReminderRepository
import dev.mishakov.pockethub.model.OccurrenceState
import dev.mishakov.pockethub.model.ReminderDates
import dev.mishakov.pockethub.model.ReminderOccurrenceIdentity
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.TimeZone
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class ReminderOccurrenceSyncTest {
    private lateinit var app: Application
    private lateinit var database: ReminderDatabase
    private lateinit var store: ReminderSyncStore
    private lateinit var oldZone: TimeZone
    private val clock = MutableClock(Instant.parse("2026-12-11T10:00:00Z"))
    private val item = ReminderEntity(
        "r1", "Test", "2026-12-11T09:00:00", "daily", true, null, null,
        lastHandledLocal = "2026-12-11T09:00:00"
    )

    @Before fun setUp() {
        oldZone = TimeZone.getDefault()
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
        app = RuntimeEnvironment.getApplication()
        database = Room.inMemoryDatabaseBuilder(app, ReminderDatabase::class.java).build()
        store = ReminderSyncStore(database)
    }

    @After fun tearDown() {
        database.close()
        TimeZone.setDefault(oldZone)
    }

    private fun occurrence(
        slot: String = requireNotNull(item.dueLocal),
        state: OccurrenceState = OccurrenceState.SNOOZED,
        effective: String? = "2026-12-11T10:10:00"
    ): ReminderOccurrenceEntity {
        val parsed = ReminderDates.parseStorage(slot)!!
        return ReminderOccurrenceEntity(
            id = ReminderOccurrenceIdentity.id(item.id, parsed),
            seriesId = item.id,
            originalSlot = slot,
            state = state.key,
            effectiveLocal = effective
        )
    }

    private fun change(
        row: ReminderOccurrenceEntity,
        counter: Long = 100,
        payload: String? = ReminderOccurrenceCodec.encode(row)
    ) = SyncChange(row.id, SyncRevision(counter, "remote"), payload)

    @Test fun localActionsAreJournaledAsOccurrenceChanges() = runBlocking {
        ReminderRepository(database).save(item)
        val repository = ReminderOccurrenceRepository(database, clock)
        assertTrue(repository.snooze(item.id, listOf(requireNotNull(item.dueLocal)), requireNotNull(item.dueLocal), 10).applied)
        val pending = database.syncDao().pending(10)
        assertEquals(2, pending.size)
        assertEquals(ReminderSyncCollections.REMINDERS, pending[0].collection)
        assertEquals(ReminderSyncCollections.OCCURRENCES, pending[1].collection)
        assertEquals("2026-12-11T10:10:00", database.occurrenceDao().getById(pending[1].recordId)?.effectiveLocal)
        assertFalse(pending[1].payload!!.contains("deliveredLocal"))
    }

    @Test fun completionKeepsOriginalSlotClosedAndRejectsStaleMove() = runBlocking {
        ReminderRepository(database).save(item)
        val repository = ReminderOccurrenceRepository(database, clock)
        assertTrue(repository.complete(item.id, listOf(requireNotNull(item.dueLocal)), requireNotNull(item.dueLocal)).applied)
        val closed = database.occurrenceDao().getAll().single()
        assertTrue(repository.move(item.id, listOf(requireNotNull(item.dueLocal)), requireNotNull(item.dueLocal),
            java.time.LocalDateTime.parse(requireNotNull(item.dueLocal)).plusHours(2)).stale)
        assertTrue(repository.snooze(item.id, listOf(requireNotNull(item.dueLocal)), requireNotNull(item.dueLocal), 5).stale)
        assertEquals(closed, database.occurrenceDao().getAll().single())
        assertEquals(OccurrenceState.COMPLETED, closed.stateValue())
        assertEquals(requireNotNull(item.dueLocal), closed.originalSlot)
        val pending = database.syncDao().pending(10).last()
        assertEquals(closed, ReminderOccurrenceCodec.decode(closed.id, pending.payload!!))
    }

    @Test fun remoteOccurrenceApplyIsIdempotentAndNeverEchoes() = runBlocking {
        ReminderRepository(database).save(item)
        val row = occurrence()
        val change = change(row)
        assertEquals(ChangeRelation.NEWER, store.applyOccurrenceRemote(change))
        val afterFirst = database.syncDao().pending(10)
        assertEquals(1, afterFirst.size) // only the reminder bootstrap change
        assertEquals(row, database.occurrenceDao().getById(row.id))
        assertEquals(ChangeRelation.IDENTICAL, store.applyOccurrenceRemote(change))
        assertEquals(afterFirst, database.syncDao().pending(10))
    }

    @Test fun remoteMoveResetsTheLocalDeliveryMarkerOnlyWhenTheTimeChanges() = runBlocking {
        ReminderRepository(database).save(item)
        val row = occurrence()
        store.applyOccurrenceRemote(change(row))
        database.occurrenceDao().markDelivered(row.id, "2026-12-11T10:10:00")
        val sameTime = row.copy(state = OccurrenceState.MOVED.key)
        assertEquals(ChangeRelation.NEWER, store.applyOccurrenceRemote(change(sameTime, counter = 101)))
        assertNotNull(database.occurrenceDao().getById(row.id)?.deliveredLocal)
        val moved = row.copy(
            state = OccurrenceState.MOVED.key,
            effectiveLocal = "2026-12-12T09:00:00"
        )
        assertEquals(ChangeRelation.NEWER, store.applyOccurrenceRemote(change(moved, counter = 102)))
        assertNull(database.occurrenceDao().getById(row.id)?.deliveredLocal)
        assertEquals("2026-12-12T09:00:00", database.occurrenceDao().getById(row.id)?.effectiveLocal)
    }

    @Test fun unknownSeriesAndSlotsOutsideTheScheduleAreRejectedWithoutAdvancingTheJournal() = runBlocking {
        ReminderRepository(database).save(item)
        val clockBefore = database.syncDao().clock()
        val pendingBefore = database.syncDao().pending(10)
        val missingOriginal = requireNotNull(ReminderDates.parseStorage(requireNotNull(item.dueLocal)))
        val missing = ReminderOccurrenceEntity(
            id = ReminderOccurrenceIdentity.id("missing", missingOriginal),
            seriesId = "missing",
            originalSlot = requireNotNull(item.dueLocal),
            state = OccurrenceState.SNOOZED.key,
            effectiveLocal = "2026-12-11T10:10:00"
        )
        try {
            store.applyOccurrenceRemote(change(missing))
            fail("Unknown series must be rejected")
        } catch (_: IllegalArgumentException) {
            // Expected.
        }
        assertEquals(clockBefore, database.syncDao().clock())
        assertEquals(pendingBefore, database.syncDao().pending(10))

        // A stale action for a slot that is no longer scheduled must not resurrect.
        val changed = item.copy(dueLocal = "2026-12-11T11:00:00")
        store.applyRemote(SyncChange(item.id, SyncRevision(200, "remote"), ReminderSyncCodec.encode(changed)))
        val pendingAfterSchedule = database.syncDao().pending(10)
        try {
            store.applyOccurrenceRemote(change(occurrence(), counter = 300))
            fail("A stale occurrence must be rejected")
        } catch (_: IllegalArgumentException) {
            // Expected.
        }
        assertEquals(pendingAfterSchedule, database.syncDao().pending(10))
        assertNull(database.occurrenceDao().getById(occurrence().id))
    }

    @Test fun scheduleChangePrunesExceptionsAndTombstoneDeletesThem() = runBlocking {
        ReminderRepository(database).save(item)
        val repository = ReminderOccurrenceRepository(database, clock)
        assertTrue(repository.snooze(item.id, listOf(requireNotNull(item.dueLocal)), requireNotNull(item.dueLocal), 10).applied)
        assertEquals(1, database.occurrenceDao().getForSeries(item.id).size)

        val shifted = item.copy(dueLocal = "2026-12-11T11:00:00", lastHandledLocal = null)
        store.applyRemote(SyncChange(item.id, SyncRevision(300, "remote"), ReminderSyncCodec.encode(shifted)))
        assertTrue(database.occurrenceDao().getForSeries(item.id).isEmpty())
        assertTrue(database.syncDao().pending(10).any {
            it.collection == ReminderSyncCollections.OCCURRENCES && it.payload == null
        })

        assertTrue(repository.snooze(item.id, listOf("2026-12-11T11:00:00"), "2026-12-11T11:00:00", 10).applied)
        clock.value = Instant.parse("2026-12-11T11:00:00Z")
        assertTrue(repository.snooze(item.id, listOf("2026-12-11T11:00:00"), "2026-12-11T11:00:00", 10).stale)
        assertEquals(1, database.occurrenceDao().getForSeries(item.id).size)
        store.applyRemote(SyncChange(item.id, SyncRevision(400, "remote"), null))
        assertNull(database.reminderDao().getById(item.id))
        assertTrue(database.occurrenceDao().getForSeries(item.id).isEmpty())
    }

    @Test fun staleOccurrenceChangeCannotResurrectAnExceptionAfterScheduleEdit() = runBlocking {
        ReminderRepository(database).save(item)
        val repository = ReminderOccurrenceRepository(database, clock)
        assertTrue(repository.snooze(item.id, listOf(requireNotNull(item.dueLocal)), requireNotNull(item.dueLocal), 10).applied)
        val occurrenceChange = database.syncDao().pending(20).single {
            it.collection == ReminderSyncCollections.OCCURRENCES
        }
        val row = requireNotNull(database.occurrenceDao().getById(occurrenceChange.recordId))
        ReminderRepository(database).save(item.copy(dueLocal = "2026-12-11T11:00:00"))
        assertTrue(database.occurrenceDao().getForSeries(item.id).isEmpty())

        val relation = store.applyOccurrenceRemote(SyncChange(
            row.id, SyncRevision(occurrenceChange.counter, occurrenceChange.deviceId),
            ReminderOccurrenceCodec.encode(row)
        ))
        assertEquals(ChangeRelation.OLDER, relation)
        assertNull(database.occurrenceDao().getById(row.id))
        assertEquals("2026-12-11T11:00:00", database.reminderDao().getById(item.id)?.dueLocal)
    }

    @Test fun remoteSkipClosesADeliveredOnceOnlyReminder() = runBlocking {
        val once = item.copy(repeat = "once", dueLocal = "2026-12-11T20:00:00", lastHandledLocal = null)
        ReminderRepository(database).save(once)
        val row = occurrence(
            slot = requireNotNull(once.dueLocal), state = OccurrenceState.SKIPPED, effective = null
        )
        assertEquals(ChangeRelation.NEWER, store.applyOccurrenceRemote(change(row)))
        val stored = requireNotNull(database.reminderDao().getById(once.id))
        assertFalse(stored.active)
        assertEquals(requireNotNull(once.dueLocal), stored.lastHandledLocal)
        assertTrue(database.syncDao().pending(10).none { it.collection == ReminderSyncCollections.OCCURRENCES })
    }

    @Test fun bootstrapJournalsLegacyOccurrenceRowsOnce() = runBlocking {
        database.reminderDao().save(item)
        val row = occurrence()
        database.occurrenceDao().save(row)
        store.bootstrap()
        val pending = database.syncDao().pending(10)
        assertEquals(setOf(ReminderSyncCollections.REMINDERS, ReminderSyncCollections.OCCURRENCES),
            pending.map { it.collection }.toSet())
        store.bootstrap()
        assertEquals(pending, database.syncDao().pending(10))
    }

    private class MutableClock(var value: Instant) : Clock() {
        override fun getZone(): ZoneId = ZoneOffset.UTC
        override fun withZone(zone: ZoneId): Clock = Clock.fixed(value, zone)
        override fun instant(): Instant = value
    }
}
