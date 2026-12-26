package dev.mishakov.pockethub.data

import androidx.room.Room
import androidx.room.withTransaction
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
        repo.createInbox("Дело 0", "inbox-0")
        assertEquals(100, rows().size)
        assertTrue(db.reminderDao().getActive().isEmpty())
        assertTrue(homeAgenda(rows(), emptyList(), now).today.isEmpty())
        assertTrue(weekAgenda(rows(), emptyList(), now, now.toLocalDate()).days.all { it.slots.isEmpty() })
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

    @Test fun deliveredOpenOnceCanReturnAndRecurringRequiresExplicitOccurrenceSnapshot() = runBlocking {
        val due = ReminderDates.formatStorage(now.toLocalDateTime().minusMinutes(30))
        val delivered = ReminderEntity("delivered", "Открытое", due, "once", false, null, null,
            lastHandledLocal = due, explicitlyActive = true)
        db.reminderDao().save(delivered)
        repo.returnToInbox(delivered)
        assertTrue(rows().single().isInbox); assertNull(rows().single().lastHandledLocal)
        val repeat = ReminderEntity("repeat", "Серия", due, "daily", true, null, null)
        db.reminderDao().save(repeat)
        assertTrue(runCatching { repo.returnToInbox(repeat) }.isFailure)
        repo.returnToInbox(repeat, emptyList())
        assertTrue(requireNotNull(db.reminderDao().getById(repeat.id)).isInbox)
    }
    @Test fun everyRecurringRuleClearsScheduleAndPreservesRootIdentity() = runBlocking {
        val due = now.toLocalDateTime().plusHours(2)
        val oldEpoch = "00000000-0000-4000-8000-000000000031"
        val rules = dev.mishakov.pockethub.model.RepeatRule.entries.filter { it.key != "once" }
        val control = ReminderEntity("control", "Одинаковое название", ReminderDates.formatStorage(due), "once", true, null, null)
        repo.save(control)
        for (rule in rules) {
            val root = ReminderEntity("series-${rule.key}", "Одинаковое название", ReminderDates.formatStorage(due),
                rule.key, true, if (rule.key in setOf("monthly", "yearly")) due.dayOfMonth else null,
                if (rule.key == "yearly") due.monthValue else null,
                hourInterval = if (rule.key == "hourly") 2 else null,
                repeatWeekdays = if (rule.key == "custom_weekdays") 127 else null,
                quietStartHour = if (rule.key == "hourly") 22 else null,
                quietEndHour = if (rule.key == "hourly") 9 else null,
                scheduleEpoch = oldEpoch)
            assertNull(rule.key, root.scheduleIssue()); repo.save(root)
            val saved = requireNotNull(db.reminderDao().getById(root.id))
            val rowsBefore = db.occurrenceDao().getForSeries(root.id)
            repo.returnToInbox(saved, rowsBefore)
            val inbox = requireNotNull(db.reminderDao().getById(root.id))
            assertTrue(inbox.isInbox); assertEquals(root.id, inbox.id); assertEquals(root.title, inbox.title)
            assertNull(inbox.dueLocal); assertNull(inbox.repeatDay); assertNull(inbox.repeatMonth)
            assertNull(inbox.repeatWeekdays); assertNull(inbox.hourInterval); assertNull(inbox.quietStartHour); assertNull(inbox.quietEndHour)
            assertNull(inbox.lastHandledLocal); assertEquals("once", inbox.repeat)
            assertNotNull(inbox.inboxRank); assertNotEquals(oldEpoch, inbox.scheduleEpoch)
            assertNull(inbox.scheduleIssue()); assertFalse(db.reminderDao().getActive().any { it.id == root.id })
            assertTrue(inbox.openForDay(now, emptyList()).isEmpty())
            assertTrue(inbox.deliveryGroups(now, emptyList()).isEmpty())
            repo.scheduleInbox(inbox, due.plusDays(1))
            val again = requireNotNull(db.reminderDao().getById(root.id))
            assertEquals(root.id, again.id); assertEquals("once", again.repeat)
            assertNotEquals(inbox.scheduleEpoch, again.scheduleEpoch); assertNotEquals(oldEpoch, again.scheduleEpoch)
            assertNull(again.inboxRank); assertEquals(ReminderDates.formatStorage(due.plusDays(1)), again.dueLocal)
        }
        assertEquals(control, db.reminderDao().getById(control.id))
        assertEquals(rules.size + 1, db.reminderDao().getAllForBackup().size)
    }

    @Test fun recurringSnapshotStalenessDoesNotClearPendingOccurrenceOrDraft() = runBlocking {
        val due = now.toLocalDateTime().plusHours(2)
        val epoch = "00000000-0000-4000-8000-000000000031"
        val root = ReminderEntity("series-stale", "Серия", ReminderDates.formatStorage(due), "daily", true, null, null, scheduleEpoch = epoch)
        repo.save(root)
        val expected = requireNotNull(db.reminderDao().getById(root.id))
        val emptyAtConfirmation = db.occurrenceDao().getForSeries(root.id)
        val occurrence = ReminderOccurrenceEntity(ReminderOccurrenceIdentity.id(root.id, due, epoch), root.id,
            ReminderDates.formatStorage(due), "moved", ReminderDates.formatStorage(due.plusHours(1)), scheduleEpoch = epoch)
        db.occurrenceDao().save(occurrence)
        assertTrue(runCatching { repo.returnToInbox(expected, emptyAtConfirmation) }.exceptionOrNull() is ReminderChangeBlocked)
        val draft = expected.copy(kind = "inbox", dueLocal = null, repeat = "once", inboxRank = 1024L)
        assertTrue(runCatching { repo.saveEdit(draft, false, expected, expectedOccurrences = emptyAtConfirmation) }.exceptionOrNull() is ReminderChangeBlocked)
        assertEquals(expected, db.reminderDao().getById(root.id)); assertEquals(occurrence, db.occurrenceDao().getById(occurrence.id))
        val disabled = expected.copy(active = false, explicitlyActive = false)
        db.reminderDao().save(disabled)
        assertTrue(runCatching { repo.returnToInbox(disabled, listOf(occurrence)) }.exceptionOrNull() is ReminderChangeBlocked)
        val rescued = expected.copy(syncLocalOnly = true)
        db.reminderDao().save(rescued)
        assertTrue(runCatching { repo.returnToInbox(rescued, listOf(occurrence)) }.exceptionOrNull() is ReminderChangeBlocked)
        db.reminderDao().save(expected)
        repo.saveEdit(draft, false, expected, expectedOccurrences = listOf(occurrence))
        val inbox = requireNotNull(db.reminderDao().getById(root.id))
        assertTrue(inbox.isInbox); assertTrue(db.occurrenceDao().getForSeries(root.id).isEmpty())
        assertNotEquals(epoch, inbox.scheduleEpoch)
    }

    @Test fun rankExhaustionAndBackupV2PreserveUndatedRows() = runBlocking {
        repo.createInbox("Первое", "one"); repo.createInbox("Второе", "two")
        val previous = rows()
        // Adjacent keys exhaust the midpoint and require a rank-only rebalance.
        db.reminderDao().save(previous[0].copy(inboxRank = Long.MAX_VALUE - 1))
        db.reminderDao().save(previous[1].copy(inboxRank = Long.MAX_VALUE))
        repo.createInbox("Третье", "three")
        val ordered = rows(); assertEquals(listOf("one", "two", "three"), ordered.map { it.id })
        assertEquals(setOf(1024L, 2048L, 3072L), ordered.mapNotNull { it.inboxRank }.toSet())
        val bytes = PocketHubBackup(RuntimeEnvironment.getApplication(), db).export()
        val json = org.json.JSONObject(bytes.toString(Charsets.UTF_8))
        assertEquals(2, json.getInt("version"))
        val restored = bytes.inputStream().use { PocketHubBackup.read(it) }
        assertEquals(ordered.sortedBy { it.id }, restored.reminders.sortedBy { it.id })
        assertTrue(json.getJSONArray("reminders").getJSONObject(0).isNull("dueLocal"))
        json.put("version", 1)
        assertTrue(runCatching { json.toString().byteInputStream().use { PocketHubBackup.read(it) } }.isFailure)
    }
    @Test fun thousandUndatedRowsNeverBecomeScheduledProjection() = runBlocking {
        val epoch = "11111111-1111-1111-1111-111111111111"
        db.withTransaction {
            repeat(1000) { index -> db.reminderDao().save(ReminderEntity("bulk-$index", "Дело $index", null, "once", true, null, null,
                kind = "inbox", inboxRank = index.toLong() * 1024, scheduleEpoch = epoch)) }
        }
        val inbox = rows(); assertEquals(1000, inbox.size)
        assertTrue(db.reminderDao().getActive().isEmpty())
        assertTrue(homeAgenda(inbox, emptyList(), now).today.isEmpty())
        val week = weekAgenda(inbox, emptyList(), now, now.toLocalDate())
        assertTrue(week.overdue.isEmpty()); assertTrue(week.days.all { it.slots.isEmpty() })
    }
    @Test fun negativeMidpointLongUnicodeAndLegacyFavoriteMatchWindowsContract() = runBlocking {
        val title = "Длинное название 日本語 🌱 ".repeat(25).trim()
        repo.createInbox(title, "long-1"); repo.createInbox(title, "long-2"); repo.createInbox("Третье", "long-3")
        val all = rows(); assertEquals(title, all[0].title); assertEquals(title, all[1].title)
        assertNotEquals(all[0].id, all[1].id)
        db.reminderDao().save(all[0].copy(inboxRank = -4)); db.reminderDao().save(all[1].copy(inboxRank = -1)); db.reminderDao().save(all[2].copy(inboxRank = 5))
        repo.reorderInbox(rows(), "long-3", "long-2")
        assertEquals(-3L, rows()[1].inboxRank)
        val due = ReminderDates.formatStorage(now.toLocalDateTime().plusHours(2))
        val legacy = ReminderEntity("legacy", "Старое", due, "once", true, null, null, favorite = true)
        repo.save(legacy)
        repo.returnToInbox(legacy)
        val inbox = requireNotNull(db.reminderDao().getById("legacy")); assertTrue(inbox.isInbox); assertTrue(inbox.favorite)
        repo.scheduleInbox(inbox, now.toLocalDateTime().plusHours(2))
        assertTrue(requireNotNull(db.reminderDao().getById("legacy")).favorite)
    }
    @Test fun obsoleteEpochCannotSuppressDeliverySnoozeOrCurrentClosureProjection() = runBlocking {
        val previousEpoch = "11111111-1111-1111-1111-111111111111"
        val currentEpoch = "22222222-2222-2222-2222-222222222222"
        val yesterday = now.toLocalDateTime().minusDays(1).withHour(12)
        val anchor = ReminderDates.formatStorage(yesterday)
        // A converted task may subsequently become an ordinary recurring reminder.
        val series = ReminderEntity("series", "Повтор", anchor, "daily", true, null, null, scheduleEpoch = currentEpoch)
        fun occurrence(slot: LocalDateTime, state: String, effective: LocalDateTime, epoch: String) =
            ReminderOccurrenceEntity(ReminderOccurrenceIdentity.id(series.id, slot, epoch), series.id,
                ReminderDates.formatStorage(slot), state, ReminderDates.formatStorage(effective), scheduleEpoch = epoch)
        val oldClosed = occurrence(yesterday, "completed", yesterday, previousEpoch)
        val oldMoved = occurrence(yesterday.minusDays(1), "moved", now.toLocalDateTime().plusMinutes(30), previousEpoch)
        val oldRows = listOf(oldClosed, oldMoved)
        assertEquals(yesterday, series.latestUnseenScheduled(now, oldRows))
        assertEquals(now.toLocalDateTime().plusMinutes(15), series.snoozeTarget(now, oldRows, emptySet(), 15))
        val overdueOldMoved = oldMoved.copy(effectiveLocal = ReminderDates.formatStorage(now.toLocalDateTime().minusMinutes(5)))
        assertTrue(series.deliveryGroups(now, listOf(oldClosed, overdueOldMoved)).none { overdueOldMoved.id in it.exceptionIds })
        assertTrue(series.openForDay(now, oldRows).none { it.occurrenceId == oldMoved.id })
        val currentClosed = occurrence(yesterday.minusDays(1), "completed", yesterday.minusDays(1), currentEpoch)
        db.reminderDao().save(series)
        listOf(oldClosed, oldMoved, currentClosed).forEach { db.occurrenceDao().save(it) }
        val currentSlots = db.occurrenceDao().currentSlots(now.toLocalDate().toString())
        assertTrue(currentSlots.any { it.id == currentClosed.id })
        assertFalse(db.occurrenceDao().closedThrough(series.id, anchor, now.toLocalDate().toString(), currentEpoch))
        assertTrue(db.occurrenceDao().closedThrough(series.id, anchor, now.toLocalDate().toString(), previousEpoch))
        // Even a malformed local Inbox carrying a legacy anchor cannot be interpreted as a schedule.
        val corruptInbox = series.copy(kind = "inbox", repeat = "once", inboxRank = 1L,
            lastHandledLocal = ReminderDates.formatStorage(now.toLocalDateTime().minusMinutes(5)))
        assertNull(corruptInbox.openHandledToday(now, oldRows))
        assertNull(corruptInbox.nextManageableTarget(now, oldRows))
        assertTrue(corruptInbox.allowedSnoozeMinutes(now, oldRows, emptySet(), listOf(15, 30)).isEmpty())
        assertFalse(corruptInbox.isScheduledSlot(yesterday))
        assertNull(corruptInbox.pendingOccurrences(now).nextDue)
        assertNull(corruptInbox.latestUnseenScheduled(now, oldRows))
        assertNull(corruptInbox.snoozeTarget(now, oldRows, emptySet(), 15))
        assertTrue(corruptInbox.deliveryGroups(now, oldRows).isEmpty())
        assertTrue(corruptInbox.openForDay(now, oldRows).isEmpty())
    }
}
