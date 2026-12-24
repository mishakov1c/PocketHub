package dev.mishakov.pockethub.data

import androidx.room.Room
import dev.mishakov.pockethub.model.ReminderDates
import dev.mishakov.pockethub.model.ReminderOccurrenceIdentity
import dev.mishakov.pockethub.ui.home.homeAgenda
import dev.mishakov.pockethub.ui.home.weekAgenda
import java.time.*
import java.util.TimeZone
import kotlinx.coroutines.runBlocking
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class InboxRepositoryTest {
    private lateinit var db: ReminderDatabase
    private lateinit var repo: ReminderRepository
    private lateinit var actions: ReminderOccurrenceRepository
    private lateinit var zone: TimeZone
    private val clock = Clock.fixed(Instant.parse("2026-12-24T10:00:00Z"), ZoneOffset.UTC)
    private val now = clock.instant().atZone(ZoneOffset.UTC)

    @Before fun setup() {
        zone = TimeZone.getDefault(); TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), ReminderDatabase::class.java).build()
        repo = ReminderRepository(db, clock); actions = ReminderOccurrenceRepository(db, clock)
    }
    @After fun tearDown() { db.close(); TimeZone.setDefault(zone) }
    private suspend fun rows() = db.reminderDao().getAllForBackup().sortedWith(compareBy({ it.inboxRank }, { it.id }))

    @Test fun quickInputOrderAndCompleteWithoutNotifications() = runBlocking {
        repeat(100) { repo.createInbox("Дело $it", "inbox-$it") }
        assertTrue(rows().all { it.isInbox && it.dueLocal == null && it.scheduleIssue() == null })
        assertEquals(100, rows().size)
        assertTrue(db.reminderDao().getActive().isEmpty())
        val before = rows()
        repo.reorderInbox(before, before.last().id, before.first().id)
        assertEquals(before.last().id, rows().first().id)
        val first = rows().first(); repo.renameInbox(first, "Проверить")
        assertEquals("Проверить", rows().first().title)
        repo.finishInbox(rows().first())
        assertEquals(99, rows().size)
        assertTrue(db.occurrenceDao().getAll().isEmpty())
        assertTrue(runCatching { repo.createInbox("  ") }.isFailure)
        assertTrue(runCatching { repo.createInbox("Другое", rows().first().id) }.isFailure)
    }

    @Test fun sameRootRoundtripRejectsOldNotificationAndOldException() = runBlocking {
        repo.createInbox("Купить батарейки", "root")
        val firstInbox = rows().single()
        val deadline = now.toLocalDateTime().plusHours(2)
        repo.scheduleInbox(firstInbox, deadline)
        val scheduled = rows().single(); assertEquals("root", scheduled.id)
        assertNotEquals(firstInbox.scheduleEpoch, scheduled.scheduleEpoch)
        assertEquals(1, db.reminderDao().getActive().size)
        val due = requireNotNull(scheduled.dueLocal)
        val oldId = ReminderOccurrenceIdentity.id(scheduled.id, deadline, scheduled.scheduleEpoch)
        repo.returnToInbox(scheduled)
        val returned = rows().single(); assertEquals("root", returned.id)
        assertTrue(db.reminderDao().getActive().isEmpty())
        // Even an impossible stale exception cannot enter any projection.
        val stale = ReminderOccurrenceEntity(oldId, "root", due, "moved", due, scheduleEpoch = scheduled.scheduleEpoch)
        assertTrue(returned.openForDay(now, listOf(stale)).isEmpty())
        assertTrue(returned.deliveryGroups(now, listOf(stale)).isEmpty())
        repo.scheduleInbox(returned, deadline)
        val again = rows().single()
        assertEquals("root", again.id); assertNotEquals(scheduled.scheduleEpoch, again.scheduleEpoch)
        assertNotEquals(oldId, ReminderOccurrenceIdentity.id(again.id, deadline, again.scheduleEpoch))
        assertTrue(actions.skip("root", listOf(due), due, expectedEpoch = scheduled.scheduleEpoch).stale)
        assertTrue(actions.skip("root", listOf(due), due).stale)
        assertTrue(actions.skip("root", listOf(due), due, expectedEpoch = again.scheduleEpoch).applied)
        assertEquals(1, db.occurrenceDao().getAll().size)
    }

    @Test fun deliveredOpenOnceCanReturnAndClosedOrRepeatingCannot() = runBlocking {
        val due = ReminderDates.formatStorage(now.toLocalDateTime().minusMinutes(30))
        val delivered = ReminderEntity("delivered", "Открытое", due, "once", false, null, null,
            lastHandledLocal = due, explicitlyActive = true)
        db.reminderDao().save(delivered)
        repo.returnToInbox(delivered)
        assertTrue(rows().single().isInbox); assertNull(rows().single().lastHandledLocal)
        val repeat = ReminderEntity("repeat", "Серия", due, "daily", true, null, null)
        db.reminderDao().save(repeat)
        assertTrue(runCatching { repo.returnToInbox(repeat) }.isFailure)
    }
}
