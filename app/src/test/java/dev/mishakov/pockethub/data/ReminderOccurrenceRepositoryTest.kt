package dev.mishakov.pockethub.data

import android.Manifest
import android.app.Application
import androidx.room.Room
import dev.mishakov.pockethub.model.OccurrenceState
import dev.mishakov.pockethub.model.ReminderDates
import dev.mishakov.pockethub.model.ReminderOccurrenceIdentity
import dev.mishakov.pockethub.notifications.ReminderScheduler
import java.time.Clock
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.TimeZone
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class ReminderOccurrenceRepositoryTest {
    private lateinit var app: Application
    private lateinit var database: ReminderDatabase
    private lateinit var repository: ReminderOccurrenceRepository
    private lateinit var reminders: ReminderRepository
    private lateinit var oldZone: TimeZone
    private val clock = MutableClock(Instant.parse("2026-12-11T10:00:00Z"))
    private val delivered = CopyOnWriteArrayList<LocalDateTime>()

    @Before fun setUp() {
        oldZone = TimeZone.getDefault()
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
        app = RuntimeEnvironment.getApplication()
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        database = Room.inMemoryDatabaseBuilder(app, ReminderDatabase::class.java).build()
        repository = ReminderOccurrenceRepository(database, clock)
        reminders = ReminderRepository(database)
    }

    @After fun tearDown() {
        database.close()
        TimeZone.setDefault(oldZone)
    }

    private fun series(
        id: String = "s1",
        due: String = "2026-12-11T09:00:00",
        repeat: String = "daily",
        hourInterval: Int? = null,
        quietStart: Int? = null,
        quietEnd: Int? = null,
        lastHandled: String? = null,
        active: Boolean = true
    ) = ReminderEntity(
        id = id, title = "Test", dueLocal = due, repeat = repeat, active = active,
        repeatDay = null, repeatMonth = null, hourInterval = hourInterval,
        lastHandledLocal = lastHandled, quietStartHour = quietStart, quietEndHour = quietEnd
    )

    private suspend fun seed(item: ReminderEntity) = database.reminderDao().save(item)

    private fun scheduler() = ReminderScheduler(
        app, database.reminderDao(), database.occurrenceDao(), clock
    ) { _, delivery -> delivered += delivery.effectiveLocal }

    private suspend fun row(series: ReminderEntity, slot: String): ReminderOccurrenceEntity? {
        val parsed = ReminderDates.parseStorage(slot)!!
        return database.occurrenceDao().getById(
            ReminderOccurrenceIdentity.id(series.id, parsed)
        )
    }

    @Test fun eachCoincidentCycleSupportsOnlyExplicitSingleActionsAndDayScope() = runBlocking {
        val effective = LocalDateTime.parse("2026-12-11T10:00:00")
        val original = effective.minusHours(1)
        val stamps = listOf(original, effective).map(ReminderDates::formatStorage)
        for (command in listOf("complete", "skip", "snooze", "move", "day")) {
            for (selectedIndex in 0..1) {
                val item = series("collision-$command-$selectedIndex", "2026-12-11T08:00:00", "hourly",
                    hourInterval = 1, lastHandled = stamps.last())
                seed(item)
                val moved = ReminderOccurrenceEntity(ReminderOccurrenceIdentity.id(item.id,original),item.id,
                    stamps.first(),"moved",stamps.last(),deliveredLocal=stamps.last())
                database.occurrenceDao().save(moved)
                val group = requireNotNull(repository.plan(OccurrenceTarget(item.id,stamps,stamps.last(),item.title)))
                val preview = effective.plusMinutes(5)
                // No direct single action may ever write multiple originals.
                assertTrue(repository.complete(item.id,stamps,stamps.last(),group).stale)
                assertTrue(repository.skip(item.id,stamps,stamps.last(),group).stale)
                assertTrue(repository.snooze(item.id,stamps,stamps.last(),5,group,preview).stale)
                assertTrue(repository.move(item.id,stamps,stamps.last(),effective.plusMinutes(20),group,true).stale)
                assertEquals(listOf(moved),repository.pending(item.id))
                val selected = listOf(original,effective)[selectedIndex]
                val plan = group.selectOriginal(selected)
                assertEquals(listOf(stamps[selectedIndex]), plan.target.slots)
                assertTrue(plan.canSkipRemaining)
                val result = when(command) {
                    "complete" -> repository.complete(item.id,plan.target.slots,stamps.last(),plan)
                    "skip" -> repository.skip(item.id,plan.target.slots,stamps.last(),plan)
                    "snooze" -> repository.snooze(item.id,plan.target.slots,stamps.last(),5,plan,preview)
                    "move" -> repository.move(item.id,plan.target.slots,stamps.last(),effective.plusMinutes(20),plan,true)
                    else -> repository.skipRemainingToday(item.id,plan.target.slots,stamps.last(),expected=plan)
                }
                assertTrue("$command $selectedIndex: $result",result.applied)
                assertEquals(item, database.reminderDao().getById(item.id))
                val expectedState = when(command) {
                    "complete" -> OccurrenceState.COMPLETED
                    "snooze" -> OccurrenceState.SNOOZED
                    "move" -> OccurrenceState.MOVED
                    else -> OccurrenceState.SKIPPED
                }
                assertEquals(expectedState,row(item,stamps[selectedIndex])?.stateValue())
                if (command == "day") {
                    assertEquals(OccurrenceState.SKIPPED,row(item,stamps[1-selectedIndex])?.stateValue())
                    assertEquals(OccurrenceState.SKIPPED,row(item,"2026-12-11T11:00:00")?.stateValue())
                    assertNull(row(item,"2026-12-11T08:00:00"))
                    assertNull(row(item,"2026-12-12T00:00:00"))
                } else {
                    assertEquals(if (selectedIndex == 1) moved else null,row(item,stamps[1-selectedIndex]))
                    assertNull(row(item,"2026-12-11T11:00:00"))
                }
                val after = repository.pending(item.id)
                val queue = database.syncDao().pending(1000)
                assertTrue(repository.skip(item.id,plan.target.slots,stamps.last(),plan).stale)
                assertEquals(after,repository.pending(item.id))
                assertEquals(queue,database.syncDao().pending(1000))
            }
        }
    }

    @Test fun todayHourlyShowsAllOpenSlotsWithoutChangingDeliveryAndActionsTargetExactSlot() = runBlocking {
        TimeZone.setDefault(TimeZone.getTimeZone("Asia/Novokuznetsk"))
        clock.value = Instant.parse("2026-12-22T12:15:00Z")
        val now = clock.instant().atZone(ZoneId.systemDefault())
        assertEquals(19, now.hour)
        val item = series(due = "2026-12-18T16:00:00", repeat = "hourly", hourInterval = 2,
            quietStart = 19, quietEnd = 10, lastHandled = "2026-12-22T18:00:00")
        seed(item)
        fun slot(hour: Int) = now.toLocalDate().atTime(hour, 0)
        fun stamp(hour: Int) = ReminderDates.formatStorage(slot(hour))
        val moved = ReminderOccurrenceEntity(ReminderOccurrenceIdentity.id(item.id,slot(10)), item.id,
            stamp(10), OccurrenceState.MOVED.key, effectiveLocal = stamp(12), deliveredLocal = stamp(12))
        val skipped = ReminderOccurrenceEntity(ReminderOccurrenceIdentity.id(item.id,slot(12)), item.id,
            stamp(12), OccurrenceState.SKIPPED.key)
        database.occurrenceDao().save(moved)
        database.occurrenceDao().save(skipped)
        suspend fun visible() = dev.mishakov.pockethub.ui.home.homeAgenda(
            listOf(item), repository.pending(item.id), now).today
        val before = visible()
        assertEquals(listOf(12,14,16,18),before.map { it.time.hour })
        assertEquals(listOf(10,14,16,18),before.map { it.slot.hour })
        assertEquals(moved,before.first().exception)
        assertTrue(item.deliveryGroups(now, repository.pending(item.id)).isEmpty())
        assertEquals(18,item.copy(lastHandledLocal = null).deliveryGroups(now, repository.pending(item.id)).single().plannedSlot!!.hour)
        val fourteen = before[1]
        assertTrue(repository.complete(item.id,fourteen.slots,fourteen.expected).applied)
        assertTrue(repository.complete(item.id,fourteen.slots,fourteen.expected).stale)
        val after = visible()
        assertEquals(listOf(10,16,18),after.map { it.slot.hour })
        val sixteen = after[1]
        assertTrue(repository.hasOtherRemainingToday(item.id,sixteen.slots,sixteen.expected,allScheduledToday = true))
        assertTrue(repository.skipRemainingToday(item.id,sixteen.slots,sixteen.expected,allScheduledToday = true).applied)
        assertEquals(listOf(before.first()), visible())
        assertEquals(moved, row(item, stamp(10)))
        assertEquals(item, database.reminderDao().getById(item.id))
        assertEquals(OccurrenceState.COMPLETED, row(item,stamp(14))?.stateValue())
        assertEquals(OccurrenceState.SKIPPED, row(item,stamp(18))?.stateValue())
        assertEquals(slot(10).plusDays(1),item.nextScheduledUnseen(now,repository.pending(item.id)))
    }

    @Test fun todayPairOrdersByEffectiveAndOriginalIdentityAndCarriesOnlyOpenTasks() = runBlocking {
        val now = java.time.ZonedDateTime.parse("2026-12-23T10:00:00Z")
        fun single(id: String, time: String = "2026-12-23T11:00:00") = series(id, time, "once")
        val once = single("01", "2026-12-22T18:00:00")
        val two = series("02", "2026-12-22T09:00:00")
        val delivered = single("03", "2026-12-23T10:00:00").copy(active = false, lastHandledLocal = "2026-12-23T10:00:00")
        val rows = listOf(once, two, delivered, single("04").copy(explicitlyActive = false),
            single("05"), single("06", "2026-12-24T11:00:00").copy(favorite = true),
            single("07").copy(title = "D"), single("08").copy(title = "C"), single("09").copy(title = "B"),
            single("10").copy(title = "A"), series("11", "2026-12-22T12:00:00"))
        val actions = listOf(two, single("05")).map {
            ReminderOccurrenceEntity(ReminderOccurrenceIdentity.id(it.id, LocalDateTime.parse(it.dueLocal!!)),
                it.id, it.dueLocal!!, if (it == two) "moved" else "completed",
                if (it == two) "2026-12-22T19:00:00" else it.dueLocal!!)
        }
        val result = dev.mishakov.pockethub.ui.home.homeAgenda(rows.reversed(), actions, now).today
        assertEquals(listOf("01","02","02","03","07","08","09","10","11"), result.map { it.item.id })
        assertEquals(listOf(18,19,9,10,11,11,11,11,12), result.map { it.time.hour })
        assertEquals(4, result.count { it.isDue(now) })
        assertEquals(5, result.count { !it.isDue(now) })
        assertEquals(3, result.count { it.isDue(now.minusSeconds(1)) })
        val tomorrow = dev.mishakov.pockethub.ui.home.homeAgenda(rows, actions, now.plusDays(1)).today
        assertTrue(tomorrow.none { it.slot == now.toLocalDate().atTime(9, 0) && it.item == two })
        assertTrue(tomorrow.any { it.time == now.toLocalDate().minusDays(1).atTime(19, 0) })
    }

    @Test fun weekProjectionMovesThursdayAcrossWeekBoundaryAndEarlyCompleteTargetsExactSlot() = runBlocking {
        clock.value = Instant.parse("2026-12-21T08:00:00Z")
        val now = clock.instant().atZone(ZoneOffset.UTC)
        val item = series(due = "2026-12-21T11:00:00").copy(favorite = true)
        val other = item.copy(id = "independent")
        seed(item)
        seed(other)
        suspend fun week(day: java.time.LocalDate) =
            dev.mishakov.pockethub.ui.home.weekAgenda(listOf(item, other), database.occurrenceDao().getAll(), now, day)
        val before = database.syncDao().pending(100)
        val monday = now.toLocalDate()
        val thursday = monday.plusDays(3)
        val friday = monday.plusDays(4)
        val thurs = week(monday).days[3].slots.single { it.item.id == item.id }
        assertEquals(thursday.atTime(11, 0), thurs.slot)
        // Projection / navigation cannot mutate schedule, journal, or exceptions.
        week(monday.plusWeeks(2))
        assertEquals(before, database.syncDao().pending(100))
        assertTrue(database.occurrenceDao().getAll().isEmpty())
        val plan = requireNotNull(repository.plan(thurs.target()))
        val movedTo = friday.atTime(11, 0)
        assertTrue(plan.warnings(movedTo).isNotEmpty())
        assertTrue(repository.move(item.id, thurs.slots, thurs.expected, movedTo, plan, confirmed = true).applied)
        assertFalse(week(monday).days[3].slots.any { it.item.id == item.id })
        val collision = week(monday).days[4].slots.filter { it.item.id == item.id }
        assertEquals(listOf(thursday.atTime(11, 0), friday.atTime(11, 0)), collision.map { it.slot })
        assertEquals(listOf(movedTo, movedTo), collision.map { it.time })
        val moved = collision.first()
        val movedPlan = requireNotNull(repository.plan(moved.target()))
        val nextMonday = monday.plusWeeks(1).atTime(14, 0)
        assertTrue(repository.move(item.id, moved.slots, moved.expected, nextMonday, movedPlan, confirmed = true).applied)
        assertEquals(1, week(monday).days[4].slots.count { it.item.id == item.id })
        val transferred = week(monday.plusWeeks(1)).days[0].slots.single { it.item.id == item.id && it.slot == thurs.slot }
        assertEquals(nextMonday, transferred.time)
        val current = requireNotNull(repository.plan(transferred.target()))
        assertTrue(repository.complete(item.id, transferred.slots, transferred.expected, current).applied)
        assertTrue(repository.complete(item.id, transferred.slots, transferred.expected, current).stale)
        assertTrue(week(monday.plusWeeks(1)).days[0].slots.none { it.slot == thurs.slot })
        assertTrue(week(monday.plusWeeks(1)).days[0].slots.any { it.item.id == item.id && it.slot == monday.plusWeeks(1).atTime(11, 0) })
        assertEquals(item, database.reminderDao().getById(item.id))
        assertEquals(other, database.reminderDao().getById(other.id))
        assertEquals(OccurrenceState.COMPLETED, row(item, thurs.slots.single())!!.stateValue())
    }

    @Test fun futureBoundaryQuietCorrectionAndStaleDayScopeAreCheckedAtCommit() = runBlocking {
        val item = series(due = "2026-12-11T11:00:00", repeat = "hourly", hourInterval = 1)
        seed(item)
        val slots = listOf(item.dueLocal!!)
        val plan = requireNotNull(repository.plan(OccurrenceTarget(item.id, slots, item.dueLocal!!, item.title)))
        assertEquals(mapOf(30 to LocalDateTime.parse("2026-12-11T11:30:00")), plan.choices(listOf(30,31)))
        assertEquals(13, plan.remaining.size)
        val later = "2026-12-11T13:00:00"
        assertTrue(repository.complete(item.id, listOf(later), later).applied)
        assertTrue(repository.skipRemainingToday(item.id, slots, item.dueLocal!!, expected = plan).stale)
        assertNull(row(item, item.dueLocal!!))
        val quiet = series("q", "2026-12-11T11:45:00", "hourly", 4, 12, 14)
        seed(quiet)
        assertEquals(LocalDateTime.parse("2026-12-11T14:15:00"),
            quiet.snoozeTarget(plan.now, emptyList(), setOf(LocalDateTime.parse(quiet.dueLocal!!)), 30))
        assertEquals(listOf(5), series(repeat = "once").allowedSnoozeMinutes(plan.now, emptyList(),
            setOf(LocalDateTime.parse("2026-12-11T23:30:00")), listOf(5,30)))
        assertTrue(series(repeat = "once").allowedSnoozeMinutes(plan.now, emptyList(),
            setOf(LocalDateTime.parse("2026-12-11T23:31:00")), listOf(5,30)).isEmpty())
    }

    @Test fun selectedEffectiveDayIncludesTiesAndRejectsStaleAfterMidnight() = runBlocking {
        val item = series(due = "2026-12-09T09:00:00")
        seed(item)
        val targetTime = "2026-12-10T12:00:00"
        for (day in 9..10) {
            val original = LocalDateTime.of(2026, 12, day, 9, 0)
            database.occurrenceDao().save(ReminderOccurrenceEntity(
                ReminderOccurrenceIdentity.id(item.id, original), item.id, ReminderDates.formatStorage(original),
                "moved", targetTime, deliveredLocal = targetTime))
        }
        val before = repository.pending(item.id)
        val slots = listOf(before.last().originalSlot)
        val plan = requireNotNull(repository.plan(OccurrenceTarget(item.id, slots, targetTime, item.title)))
        assertEquals(2, plan.remaining.size)
        assertTrue(repository.skipRemainingToday(item.id, slots, targetTime, expected = plan).applied)
        val rows = repository.pending(item.id)
        assertEquals(2, rows.size)
        assertTrue(rows.all { it.state == "skipped" })
        val today = item.openForDay(plan.now, rows).single().originalSlot
        val stamp = ReminderDates.formatStorage(today)
        val ordinary = requireNotNull(repository.plan(OccurrenceTarget(item.id, listOf(stamp), stamp, item.title)))
        clock.value = clock.instant().plusSeconds(86400)
        assertTrue(repository.complete(item.id, listOf(stamp), stamp, ordinary).stale)
        assertEquals(rows, repository.pending(item.id))
    }

    @Test fun nextExplicitEffectiveLimitsSnoozeAndInvalidLocalClockIsNotSilentlyMoved() = runBlocking {
        val item = series(due = "2026-12-11T11:00:00")
        seed(item)
        val slot = LocalDateTime.parse(item.dueLocal!!)
        val sibling = slot.plusDays(1)
        val first = ReminderOccurrenceEntity(ReminderOccurrenceIdentity.id(item.id, sibling), item.id,
            ReminderDates.formatStorage(sibling), "moved", "2026-12-11T12:00:00")
        val now = clock.instant().atZone(ZoneOffset.UTC)
        assertEquals(listOf(30), item.allowedSnoozeMinutes(now, listOf(first), setOf(slot), listOf(30,31)))
        assertEquals(listOf(30,31), item.allowedSnoozeMinutes(now,
            listOf(first.copy(effectiveLocal = item.dueLocal!!)), setOf(slot), listOf(30,31)))
        val berlin = ZoneId.of("Europe/Berlin")
        val spring = LocalDateTime.parse("2027-03-28T01:45:00")
        assertNull(item.snoozeTarget(spring.atZone(berlin), emptyList(), setOf(spring), 30))
        val plan = requireNotNull(repository.plan(OccurrenceTarget(item.id, listOf(item.dueLocal!!), item.dueLocal!!, item.title)))
        TimeZone.setDefault(TimeZone.getTimeZone("Europe/Berlin"))
        assertTrue(repository.skip(item.id, listOf(item.dueLocal!!), item.dueLocal!!, plan).stale)
        assertTrue(repository.pending(item.id).isEmpty())
    }

    @Test fun outboxFailureRollsBackTheWholeConfirmedDay() = runBlocking {
        val item = series(repeat = "hourly", hourInterval = 2)
        seed(item)
        val slots = listOf(item.dueLocal!!)
        val plan = requireNotNull(repository.plan(OccurrenceTarget(item.id, slots, item.dueLocal!!, item.title)))
        assertTrue(plan.remaining.size > 1)
        database.openHelper.writableDatabase.execSQL(
            "CREATE TRIGGER fail_second BEFORE INSERT ON sync_outbox " +
                "WHEN (SELECT COUNT(*) FROM sync_outbox) > 0 BEGIN SELECT RAISE(ABORT, 'fixture'); END")
        assertTrue(runCatching {
            repository.skipRemainingToday(item.id, slots, item.dueLocal!!, expected = plan)
        }.isFailure)
        assertTrue(database.syncDao().pending(20).isEmpty())
        assertTrue(repository.pending(item.id).isEmpty())
        assertEquals(item, database.reminderDao().getById(item.id))
    }

    @Test fun reenableOnceUsesEffectiveTimeInBothDirections() = runBlocking {
        val reminders = ReminderRepository(database, clock)
        val one = series("one", "2026-12-11T09:00:00", "once")
        val two = series("two", "2026-12-13T09:00:00", "once")
        listOf(one, two).forEach { item ->
            seed(item)
            val time = LocalDateTime.parse(if (item.id == one.id) "2026-12-13T12:00:00" else "2026-12-11T12:00:00")
            assertTrue(repository.move(item.id, listOf(item.dueLocal!!), item.dueLocal!!, time).applied)
            reminders.setActive(item.id, false)
        }
        clock.value = Instant.parse("2026-12-12T10:00:00Z")
        reminders.setActive(one.id, true, checkDeadline = true)
        assertTrue(requireNotNull(database.reminderDao().getById(one.id)).active)
        assertEquals("2026-12-13T12:00:00", repository.pending(one.id).single().effectiveLocal)
        val before = database.syncDao().pending(20)
        assertTrue(runCatching { reminders.setActive(two.id, true, checkDeadline = true) }
            .exceptionOrNull() is ReminderChangeBlocked)
        assertEquals(before, database.syncDao().pending(20))
        assertFalse(requireNotNull(database.reminderDao().getById(two.id)).explicitlyActive)
    }

    @Test fun reenableKeepsFutureSnoozeAndMoveButRetiresExpiredExplicitAndOrdinary() = runBlocking {
        val day = LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC).toLocalDate()
        val reminders = ReminderRepository(database, clock)
        val anchor = day.minusDays(5).atTime(0, 0)
        val series = series(due = ReminderDates.formatStorage(anchor))
        seed(series)
        val rows = listOf("moved","snoozed","moved").mapIndexed { index, state ->
            val slot = anchor.plusDays(index.toLong())
            val effective = day.plusDays(if (index == 0) -1L else index.toLong()).atTime(15, 0)
            ReminderOccurrenceEntity(ReminderOccurrenceIdentity.id(series.id, slot), series.id,
                ReminderDates.formatStorage(slot), state, ReminderDates.formatStorage(effective))
        }
        rows.forEach { database.occurrenceDao().save(it) }
        reminders.setActive(series.id, false, expected = series)
        val disabled = requireNotNull(database.reminderDao().getById(series.id))
        assertTrue(disabled.openForDay(clock.instant().atZone(ZoneOffset.UTC), rows).isEmpty())
        reminders.setActive(series.id, true, checkDeadline = true)
        val enabled = requireNotNull(database.reminderDao().getById(series.id))
        assertTrue(enabled.active && enabled.explicitlyActive)
        val after = repository.pending(series.id)
        assertEquals("skipped", after.first { it.id == rows.first().id }.state)
        assertTrue(after.containsAll(rows.drop(1)))
        assertTrue(enabled.openForDay(clock.instant().atZone(ZoneOffset.UTC), after).isEmpty())
        assertTrue(enabled.deliveryGroups(clock.instant().atZone(ZoneOffset.UTC), after).isEmpty())
    }

    @Test fun thursdayToFridayKeepsTheFridayOccurrenceAndRejectsStaleConfirmations() = runBlocking {
        clock.value = Instant.parse("2026-12-21T09:00:00Z")
        val item = series(due = "2026-12-21T11:00:00")
        seed(item)
        val original = "2026-12-24T11:00:00"
        val target = LocalDateTime.parse("2026-12-25T14:00:00")
        val plan = requireNotNull(repository.plan(OccurrenceTarget(item.id, listOf(original), original, item.title)))
        assertTrue(plan.warnings(target).isNotEmpty())
        assertFalse(repository.move(item.id, listOf(original), original, target, plan).applied)
        assertTrue(database.syncDao().pending(20).isEmpty())
        val tuesday = "2026-12-22T11:00:00"
        assertTrue(repository.complete(item.id, listOf(tuesday), tuesday).applied)
        assertTrue(repository.move(item.id, listOf(original), original, target, plan, true).stale)
        assertTrue(confirmedMove(item.id, listOf(original), original, target).applied)
        val current = repository.pending(item.id)
        assertEquals(listOf(11,14), item.openForDay(plan.now, current, target.toLocalDate(), false).map { it.effectiveLocal.hour })
        assertEquals(item, database.reminderDao().getById(item.id))
        assertEquals(LocalDateTime.parse(item.dueLocal!!), item.nextScheduledUnseen(plan.now, current))
    }

    @Test fun singleMovePreservesOverdueAndUpcomingIdentitiesAcrossDates() = runBlocking {
        for (hour in listOf(9, 11)) for (days in listOf(0L, 1L, 8L)) {
            val original = LocalDateTime.of(2026, 12, 11, hour, 0)
            val stamp = ReminderDates.formatStorage(original)
            val item = series("move-$hour-$days", stamp)
            seed(item)
            val slots = listOf(stamp)
            val plan = requireNotNull(repository.plan(OccurrenceTarget(item.id, slots, stamp, item.title)))
            val target = original.plusDays(days).withHour(14).withMinute(30)
            assertNull(moveTimeProblem(target, original, plan.now))
            assertEquals(days > 0, plan.warnings(target).isNotEmpty())
            if (days > 0) {
                assertFalse(repository.move(item.id, slots, stamp, target, plan).applied)
                assertNull(row(item, stamp))
            }
            assertTrue(repository.move(item.id, slots, stamp, target, plan, confirmed = days > 0).applied)
            assertTrue(repository.move(item.id, slots, stamp, target, plan, confirmed = true).stale)
            val rows = repository.pending(item.id)
            val moved = rows.single()
            assertEquals(ReminderOccurrenceIdentity.id(item.id, original), moved.id)
            assertEquals(stamp, moved.originalSlot)
            assertEquals(ReminderDates.formatStorage(target), moved.effectiveLocal)
            assertEquals(item, database.reminderDao().getById(item.id))
            assertEquals(1, database.syncDao().pending(20).count { it.recordId == moved.id })
            val onTarget = item.openForDay(plan.now, rows, target.toLocalDate(), false)
            assertEquals(1, onTarget.count { it.effectiveLocal == target })
            assertEquals(1, item.openForDay(plan.now, rows, original.toLocalDate().plusDays(1), false)
                .count { it.effectiveLocal == original.plusDays(1) })
        }
    }

    @Test fun moveNeverShiftsInvalidLocalTimeOrAcceptsAnElapsedInstant() {
        val berlin = ZoneId.of("Europe/Berlin")
        val spring = Instant.parse("2026-03-29T00:00:00Z").atZone(berlin)
        val old = spring.toLocalDateTime().minusHours(1)
        assertNotNull(moveTimeProblem(old, old, spring))
        assertNotNull(moveTimeProblem(spring.toLocalDateTime(), old, spring))
        assertNotNull(moveTimeProblem(LocalDateTime.parse("2026-03-29T02:30"), old, spring))
        val future = LocalDateTime.parse("2026-03-29T03:00")
        assertNotNull(moveTimeProblem(future, future, spring))
        assertNull(moveTimeProblem(future, old, spring))
        val autumn = Instant.parse("2026-10-25T01:15:00Z").atZone(berlin)
        assertNotNull(moveTimeProblem(LocalDateTime.parse("2026-10-25T02:30"), old, autumn))
    }

    @Test fun completeClosesOnlyOneSlotAndRejectsLateActions() = runBlocking {
        val item = series(repeat = "hourly", hourInterval = 2, lastHandled = "2026-12-11T09:00:00").copy(favorite = true)
        seed(item)
        val now = clock.instant().atZone(ZoneOffset.UTC)
        val before = dev.mishakov.pockethub.ui.home.homeAgenda(listOf(item), emptyList(), now)
        assertEquals(9, before.today.first().time.hour)
        assertEquals(before.today.map { it.slot }, dev.mishakov.pockethub.ui.home.homeAgenda(listOf(item.copy(favorite = false)), emptyList(), now).today.map { it.slot })
        assertTrue(repository.complete(item.id, listOf(item.dueLocal!!), item.dueLocal!!).applied)
        assertTrue(repository.complete(item.id, listOf(item.dueLocal!!), item.dueLocal!!).stale)
        assertTrue(repository.snooze(item.id, listOf(item.dueLocal!!), item.dueLocal!!, 5).stale)
        val actions = repository.pending(item.id)
        assertEquals(OccurrenceState.COMPLETED, actions.single().stateValue())
        assertEquals(item, database.reminderDao().getById(item.id))
        val after = dev.mishakov.pockethub.ui.home.homeAgenda(listOf(item), actions, now)
        assertEquals(11, after.today.first().time.hour)
        assertEquals(before.today.drop(1), after.today)
        assertTrue(database.reminderDao().getById(item.id)!!.favorite)
    }

    private suspend fun confirmedMove(id: String, slots: List<String>, expected: String?, time: LocalDateTime): OccurrenceActionResult {
        val plan = requireNotNull(repository.plan(OccurrenceTarget(id, slots, expected, "")))
        assertTrue(plan.warnings(time).isNotEmpty())
        assertFalse(repository.move(id, slots, expected, time).applied)
        return repository.move(id, slots, expected, time, plan, confirmed = true)
    }

    @Test fun todayDistinguishesMovedAndNextPlannedAndSkipsOnlyTheSelectedSlot() = runBlocking {
        val item = series()
        seed(item)
        val movedTime = LocalDateTime.parse("2026-12-12T11:00:00")
        assertTrue(confirmedMove(item.id, listOf(item.dueLocal!!), item.dueLocal!!, movedTime).applied)
        clock.value = Instant.parse("2026-12-12T08:00:00Z")
        val now = clock.instant().atZone(ZoneOffset.UTC)
        fun agenda(actions: List<ReminderOccurrenceEntity>) =
            dev.mishakov.pockethub.ui.home.homeAgenda(listOf(item), actions, now).today
        val visible = agenda(repository.pending(item.id))
        assertEquals(2, visible.size)
        val (planned, moved) = visible
        assertEquals(item.id, planned.item.id)
        assertEquals(item.id, moved.item.id)
        assertNull(planned.exception)
        assertEquals(OccurrenceState.MOVED, moved.exception?.stateValue())
        assertEquals(item.dueLocal!!, moved.slots.single())
        val sameDayTime = LocalDateTime.parse("2026-12-12T10:00:00")
        assertTrue(repository.move(item.id, planned.slots, planned.expected, sameDayTime).applied)
        val bothMoved = agenda(repository.pending(item.id))
        assertEquals(listOf(sameDayTime, movedTime), bothMoved.map { it.time })
        assertEquals(planned.slot, bothMoved.first().slot)
        assertEquals(moved.slot, bothMoved.last().slot)
        assertTrue(repository.skip(item.id, moved.slots, moved.expected).applied)
        assertEquals(listOf(bothMoved.first()), agenda(repository.pending(item.id)))
        assertEquals(item, database.reminderDao().getById(item.id))
    }

    @Test fun offlineTimingEditsKeepOnlyCurrentDeadlineAndRejectObsoleteActions() = runBlocking {
        val item = series(repeat = "once")
        seed(item)
        val movedTime = "2026-12-11T12:00:00"
        val changedAgain = "2026-12-11T13:00:00"
        assertTrue(repository.move(item.id, listOf(item.dueLocal!!), item.dueLocal!!,
            LocalDateTime.parse(movedTime)).applied)
        assertTrue(repository.move(item.id, listOf(item.dueLocal!!), movedTime,
            LocalDateTime.parse(changedAgain)).applied)
        val stored = requireNotNull(row(item, item.dueLocal!!))
        assertNull(stored.localAudit)
        assertEquals(changedAgain, stored.effectiveLocal)
        val agenda = dev.mishakov.pockethub.ui.home.homeAgenda(
            listOf(item), listOf(stored), clock.instant().atZone(ZoneOffset.UTC)
        )
        assertEquals(changedAgain, agenda.today.single().expected)
        assertTrue(database.syncDao().pending(10).all { it.payload?.contains("localAudit") == false })
        assertTrue(repository.skip(item.id, listOf(item.dueLocal!!), movedTime).stale)
        assertTrue(repository.skip(item.id, listOf(item.dueLocal!!), changedAgain).applied)
        val skipped = requireNotNull(row(item, item.dueLocal!!))
        assertEquals(OccurrenceState.SKIPPED, skipped.stateValue())
        assertNull(skipped.effectiveLocal)
        assertNull(skipped.localAudit)
    }

    @Test fun skipAfterMidnightKeepsOnlyTheNextRegularOccurrence() = runBlocking {
        val item = series()
        seed(item)
        val due = "2026-12-12T09:00:00"
        assertTrue(confirmedMove(item.id, listOf(item.dueLocal!!), item.dueLocal!!, LocalDateTime.parse(due)).applied)
        clock.value = Instant.parse("2026-12-12T10:00:00Z")
        assertTrue(repository.skip(item.id, listOf(item.dueLocal!!), due).applied)
        val skipped = requireNotNull(row(item, item.dueLocal!!))
        assertNull(skipped.localAudit)
        assertNull(skipped.effectiveLocal)
        assertTrue(repository.move(item.id, listOf(item.dueLocal!!), due, LocalDateTime.parse(due).plusHours(3)).stale)
        assertTrue(repository.complete(item.id, listOf(item.dueLocal!!), due).stale)
        assertEquals(item, database.reminderDao().getById(item.id))
        assertNull(row(item, due))
        val agenda = dev.mishakov.pockethub.ui.home.homeAgenda(
            listOf(item), repository.pending(item.id), clock.instant().atZone(ZoneOffset.UTC)
        )
        assertEquals(listOf(due), agenda.today.map { it.slots.single() })
    }

    @Test fun compactedRepeatRejectsOldActionsButKeepsExistingOpenExceptions() = runBlocking {
        val item = series(due = "2026-12-08T09:00:00")
        seed(item)
        val kept = "2026-12-09T09:00:00"
        val closed = "2026-12-10T09:00:00"
        val moved = "2026-12-11T11:00:00"
        // Create the live exception while its original day is still open.
        // After midnight an ordinary repeat cannot be recreated from a stale menu.
        clock.value = Instant.parse("2026-12-09T10:00:00Z")
        assertTrue(confirmedMove(item.id, listOf(kept), kept, LocalDateTime.parse(moved)).applied)
        clock.value = Instant.parse("2026-12-10T10:00:00Z")
        assertTrue(repository.skip(item.id, listOf(closed), closed).applied)
        clock.value = Instant.parse("2026-12-11T10:00:00Z")
        assertNull(repository.plan(OccurrenceTarget(item.id, listOf(item.dueLocal!!), item.dueLocal!!, item.title)))
        assertTrue(repository.skip(item.id, listOf(item.dueLocal!!), item.dueLocal!!).stale)
        assertNull(row(item, item.dueLocal!!))
        assertTrue(repository.complete(item.id, listOf(kept), moved).applied)
        assertEquals(OccurrenceState.COMPLETED, row(item, kept)?.stateValue())
    }

    @Test fun legacyMoveRetainsOnlyCurrentDeadlineOnEdit() = runBlocking {
        val item = series(repeat = "once")
        seed(item)
        val previous = "2026-12-11T12:00:00"
        val next = "2026-12-11T13:00:00"
        database.occurrenceDao().save(ReminderOccurrenceEntity(
            ReminderOccurrenceIdentity.id(item.id, LocalDateTime.parse(item.dueLocal!!)),
            item.id, item.dueLocal!!, OccurrenceState.MOVED.key, previous
        ))
        assertTrue(repository.move(item.id, listOf(item.dueLocal!!), previous, LocalDateTime.parse(next)).applied)
        val current = requireNotNull(row(item, item.dueLocal!!))
        assertEquals(next, current.effectiveLocal)
        assertNull(current.localAudit)
    }

    @Test fun disabledOverdueRequiresFutureTimeAndStaleEditorCannotUndoChanges() = runBlocking {
        val old = series(repeat = "once", due = "2000-01-01T10:00:00", active = false)
        reminders.save(old)
        val pending = database.syncDao().pending(20)
        assertTrue(runCatching { reminders.setActive(old.id, true, checkDeadline = true) }
            .exceptionOrNull() is ReminderChangeBlocked)
        assertTrue(runCatching { reminders.saveEdit(old.copy(active = true), true, old) }
            .exceptionOrNull() is ReminderChangeBlocked)
        assertEquals(old, database.reminderDao().getById(old.id))
        assertEquals(pending, database.syncDao().pending(20))
        val renamed = old.copy(title = "Другое название")
        reminders.saveEdit(renamed, false, old)
        val rearmed = renamed.copy(active = true, explicitlyActive = true, dueLocal = "2099-12-24T10:30:00")
        assertTrue(runCatching { reminders.saveEdit(rearmed, true, old) }.exceptionOrNull() is ReminderChangeBlocked)
        reminders.saveEdit(rearmed, true, renamed)
        assertEquals(listOf(rearmed), database.reminderDao().getAllForBackup())
        reminders.deleteConfirmed(rearmed)
        assertTrue(runCatching { reminders.saveEdit(renamed, false, rearmed) }.exceptionOrNull() is ReminderChangeBlocked)
        assertNull(database.reminderDao().getById(old.id))
    }

    @Test fun closedOnceRequiresNewDeadlineAndRejectsLateActionsForOriginalId() = runBlocking {
        val one = series(repeat = "once").copy(favorite = true)
        reminders.save(one)
        assertTrue(repository.complete(one.id, listOf(one.dueLocal!!), one.dueLocal!!).applied)
        val closed = requireNotNull(database.reminderDao().getById(one.id))
        assertTrue(runCatching { reminders.setActive(one.id, true) }.exceptionOrNull() is ReminderChangeBlocked)
        assertTrue(runCatching {
            reminders.saveEdit(one, true, closed, restart = true)
        }.exceptionOrNull() is ReminderChangeBlocked)
        reminders.saveEdit(one.copy(title = "Новое название"), false, closed)
        val renamed = requireNotNull(database.reminderDao().getById(one.id))
        assertEquals("Новое название", renamed.title)
        assertTrue(renamed.hasClosedSlot(repository.pending(one.id)))
        val next = renamed.copy(dueLocal = "2099-02-02T09:00:00", active = true)
        assertTrue(runCatching {
            reminders.saveEdit(next, true, closed, restart = true)
        }.exceptionOrNull() is ReminderChangeBlocked)
        reminders.saveEdit(next, true, renamed, restart = true)
        assertNull(database.reminderDao().getById(one.id))
        assertTrue(repository.pending(one.id).isEmpty())
        val saved = database.reminderDao().getAllForBackup().single()
        assertEquals("5a4c75bdcb385dae6a8b82ca7fbb8375", saved.id)
        assertTrue(saved.active && saved.explicitlyActive && saved.favorite)
        assertEquals(next.dueLocal!!, saved.dueLocal!!)
        assertNull(saved.lastHandledLocal)
        assertTrue(repository.complete(one.id, listOf(one.dueLocal!!), one.dueLocal!!).stale)
        assertEquals(saved, database.reminderDao().getById(saved.id))
    }

    @Test fun confirmedDeleteRechecksDefinitionAndRemovesClosedSlotsAndPendingMoves() = runBlocking {
        val item = series(lastHandled = "2026-12-11T09:00:00")
        reminders.save(item)
        assertTrue(repository.skip(item.id, listOf(item.dueLocal!!), item.dueLocal!!).applied)
        val tomorrow = "2026-12-12T09:00:00"
        assertTrue(repository.move(item.id, listOf(tomorrow), tomorrow, LocalDateTime.parse(tomorrow).plusHours(1)).applied)
        val slots = repository.pending(item.id)
        assertEquals(2, slots.size)
        reminders.saveEdit(item.copy(title = "Новое название"), false)
        assertTrue(runCatching { reminders.deleteConfirmed(item) }.exceptionOrNull() is ReminderChangeBlocked)
        assertEquals(slots, repository.pending(item.id))
        reminders.deleteConfirmed(requireNotNull(database.reminderDao().getById(item.id)))
        assertNull(database.reminderDao().getById(item.id))
        assertTrue(repository.pending(item.id).isEmpty())
        val removed = database.syncDao().pending(20).filter { it.payload == null }.map { it.recordId }
        assertTrue(removed.containsAll(slots.map { it.id } + item.id))
        assertTrue(repository.complete(item.id, listOf(item.dueLocal!!), item.dueLocal!!).stale)
    }

    @Test fun skippedIsNotCompletedAndCompletedOnceCannotRing() = runBlocking {
        val one = series(repeat = "once")
        val two = one.copy(id = "s2")
        seed(one)
        seed(two)
        assertTrue(repository.complete(one.id, listOf(one.dueLocal!!), one.dueLocal!!).applied)
        assertTrue(repository.skip(two.id, listOf(two.dueLocal!!), two.dueLocal!!).applied)
        val now = clock.instant().atZone(ZoneOffset.UTC)
        val agenda = dev.mishakov.pockethub.ui.home.homeAgenda(
            database.reminderDao().getAllForBackup(), database.occurrenceDao().getAll(), now)
        assertTrue(agenda.today.isEmpty())
        assertEquals(OccurrenceState.COMPLETED, row(one, one.dueLocal!!)?.stateValue())
        assertEquals(OccurrenceState.SKIPPED, row(two, two.dueLocal!!)?.stateValue())
        assertTrue(database.reminderDao().getActive().isEmpty())
        assertTrue(one.deliveryGroups(now, repository.pending(one.id)).isEmpty())
    }

    @Test fun snoozeKeepsTheSeriesAndSuppressesTheOriginalOccurrence() = runBlocking {
        val item = series(lastHandled = "2026-12-11T09:00:00")
        seed(item)
        val result = repository.snooze(item.id, listOf(item.dueLocal!!), item.dueLocal!!, 10)
        assertTrue(result.applied)
        val stored = requireNotNull(row(item, item.dueLocal!!))
        assertEquals(OccurrenceState.SNOOZED.key, stored.state)
        assertEquals("2026-12-11T10:10:00", stored.effectiveLocal)
        assertNull(stored.deliveredLocal)
        assertEquals(item, database.reminderDao().getById(item.id))

        val exceptions = database.occurrenceDao().getForSeries(item.id)
        assertNull(item.latestUnseenScheduled(clock.value.atZone(ZoneId.of("UTC")), exceptions))
        assertEquals(
            LocalDateTime.parse("2026-12-12T09:00:00"),
            item.nextScheduledUnseen(clock.value.atZone(ZoneId.of("UTC")), exceptions)
        )
        val journal = database.syncDao().pending(10)
        assertEquals(1, journal.size)
        assertEquals("reminder_occurrences", journal.single().collection)
        assertFalse(journal.single().payload!!.contains("deliveredLocal"))
    }

    @Test fun snoozeIntervalsFollowTheFixedBoundaries() = runBlocking {
        val item = series(due = "2026-12-11T15:00:00", repeat = "hourly", hourInterval = 1,
            lastHandled = "2026-12-11T15:00:00")
        seed(item)
        clock.value = Instant.parse("2026-12-11T15:25:00Z")
        assertEquals(
            listOf(5),
            repository.allowedSnoozeMinutes(item.id, listOf("2026-12-11T15:00:00"), SnoozeIntervalStore.get(app).intervals())
        )
        clock.value = Instant.parse("2026-12-11T15:30:00Z")
        assertTrue(
            repository.allowedSnoozeMinutes(item.id, listOf("2026-12-11T15:00:00"), SnoozeIntervalStore.get(app).intervals()).isEmpty()
        )
        val rejected = repository.snooze(item.id, listOf("2026-12-11T15:00:00"), "2026-12-11T15:00:00", 5)
        assertFalse(rejected.applied)
        assertFalse(rejected.stale)
        assertNull(row(item, "2026-12-11T15:00:00"))
    }

    @Test fun quietHoursShiftSnoozeButKeepItInsideTheDay() = runBlocking {
        val item = series(
            due = "2026-12-11T17:15:00", repeat = "hourly", hourInterval = 5,
            quietStart = 22, quietEnd = 8, lastHandled = "2026-12-11T17:15:00"
        )
        seed(item)
        clock.value = Instant.parse("2026-12-11T17:15:00Z")
        val allowed = repository.allowedSnoozeMinutes(
            item.id, listOf(item.dueLocal!!), listOf(60, 300)
        )
        assertEquals(listOf(60), allowed)
        assertTrue(repository.snooze(item.id, listOf(item.dueLocal!!), item.dueLocal!!, 300).applied.not())
    }

    @Test fun deliveredDailyRepeatKeepsItsIdentityAcrossHomeListAndNotification() = runBlocking {
        val slot = "2026-12-20T10:30:00"
        val item = series(due = slot, lastHandled = slot)
        seed(item)
        clock.value = Instant.parse("2026-12-20T10:30:00Z")
        val first = requireNotNull(repository.nextTarget(item.id))
        assertEquals(listOf(slot), first.slots)
        assertTrue(repository.snooze(item.id, first.slots, first.expectedEffective, 10).applied)
        clock.value = Instant.parse("2026-12-20T10:40:00Z")
        scheduler().reconcile("test")
        assertEquals(listOf(LocalDateTime.parse("2026-12-20T10:40:00")), delivered)
        val stored = requireNotNull(row(item, slot))
        assertNotNull(stored.deliveredLocal)
        clock.value = Instant.parse("2026-12-20T13:02:00Z")
        val now = clock.instant().atZone(ZoneOffset.UTC)
        val home = dev.mishakov.pockethub.ui.home.homeAgenda(listOf(item), listOf(stored), now).today.single()
        val menu = requireNotNull(repository.nextTarget(item.id))
        assertEquals(first.slots, menu.slots)
        assertEquals(home.slots, menu.slots)
        assertEquals(home.expected, menu.expectedEffective)
        assertEquals(stored, reminderListEntries(listOf(item), mapOf(item.id to listOf(stored)), now).single().exception)
        assertTrue(repository.allowedSnoozeMinutes(item.id, first.slots, listOf(10), first.expectedEffective).isEmpty())
        assertTrue(repository.snooze(item.id, first.slots, first.expectedEffective, 10).stale)
        val before = database.syncDao().pending(10)
        for (day in listOf(21, 22)) {
            val future = "2026-12-${day}T10:30:00"
            assertEquals(listOf(10), repository.allowedSnoozeMinutes(item.id, listOf(future), listOf(10)))
            assertTrue(repository.snooze(item.id, listOf(future), slot, 10).stale)
            assertFalse(repository.snooze(item.id, listOf(slot, future), null, 10).applied)
            assertNull(row(item, future))
        }
        assertEquals(before, database.syncDao().pending(10))
        assertTrue(repository.snooze(item.id, menu.slots, menu.expectedEffective, 10).applied)
        val second = database.occurrenceDao().getForSeries(item.id).single()
        assertEquals(stored.id, second.id)
        assertEquals("2026-12-20T13:12:00", second.effectiveLocal)
        assertNull(second.localAudit)
        clock.value = Instant.parse("2026-12-20T13:12:00Z")
        scheduler().reconcile("test")
        for (day in listOf(21, 22)) {
            clock.value = Instant.parse("2026-12-${day}T10:30:00Z")
            scheduler().reconcile("test")
            scheduler().reconcile("repeat")
        }
        assertEquals(listOf("20T10:40", "20T13:12", "21T10:30", "22T10:30").map {
            LocalDateTime.parse("2026-12-$it")
        }, delivered)
    }

    @Test fun explicitMoveMayBringTomorrowForwardAndSnoozeUsesMovedTime() = runBlocking {
        val item = series(due = "2026-12-12T10:30:00")
        seed(item)
        val early = "2026-12-11T11:00:00"
        val slots = listOf(item.dueLocal!!)
        assertTrue(repository.move(item.id, slots, item.dueLocal!!, LocalDateTime.parse(early)).applied)
        assertTrue(repository.snooze(item.id, slots, early, 10).applied)
        clock.value = Instant.parse("2026-12-11T11:00:00Z")
        assertTrue(repository.snooze(item.id, slots, early, 10).stale)
        val current = requireNotNull(row(item, item.dueLocal!!))
        assertEquals("2026-12-11T11:10:00", current.effectiveLocal)
        assertTrue(repository.move(item.id, slots, current.effectiveLocal, LocalDateTime.parse(item.dueLocal!!)).applied)
        val restored = database.occurrenceDao().getForSeries(item.id).single()
        assertEquals(item.dueLocal!!, restored.effectiveLocal)
        assertEquals(current.id, restored.id)
        assertNull(restored.localAudit)
        clock.value = Instant.parse("2026-12-12T10:30:00Z")
        scheduler().reconcile("test")
        scheduler().reconcile("repeat")
        assertEquals(listOf(LocalDateTime.parse(item.dueLocal!!)), delivered)
    }

    @Test fun repeatedSnoozeRevalidatesAndUpdatesTheSameOccurrence() = runBlocking {
        val item = series(lastHandled = "2026-12-11T09:00:00")
        seed(item)
        assertTrue(repository.snooze(item.id, listOf(item.dueLocal!!), item.dueLocal!!, 5).applied)
        val first = requireNotNull(row(item, item.dueLocal!!))
        clock.value = Instant.parse("2026-12-11T10:04:00Z")
        assertTrue(repository.snooze(item.id, listOf(item.dueLocal!!), first.effectiveLocal, 10).applied)
        clock.value = Instant.parse("2026-12-11T10:05:00Z")
        assertTrue(repository.snooze(item.id, listOf(item.dueLocal!!), first.effectiveLocal, 10).stale)
        val second = requireNotNull(row(item, item.dueLocal!!))
        assertEquals(first.id, second.id)
        assertEquals("2026-12-11T10:15:00", second.effectiveLocal)
        assertEquals(1, database.occurrenceDao().getForSeries(item.id).size)
    }

    @Test fun moveAllowsAnotherDayAndQuietHoursWithoutChangingTheSeries() = runBlocking {
        val item = series(
            due = "2026-12-11T17:15:00", repeat = "hourly", hourInterval = 5,
            quietStart = 22, quietEnd = 8, lastHandled = "2026-12-11T17:15:00"
        )
        seed(item)
        val target = LocalDateTime.parse("2026-12-12T23:30:00")
        assertTrue(confirmedMove(item.id, listOf(item.dueLocal!!), item.dueLocal!!, target).applied)
        val stored = requireNotNull(row(item, item.dueLocal!!))
        assertEquals(OccurrenceState.MOVED.key, stored.state)
        assertEquals("2026-12-12T23:30:00", stored.effectiveLocal)
        assertEquals(item, database.reminderDao().getById(item.id))
    }

    @Test fun moveRejectsPastTimeButAllowsAnyFutureTime() = runBlocking {
        val item = series(lastHandled = "2026-12-11T09:00:00")
        seed(item)
        assertEquals(
            false,
            repository.move(item.id, listOf(item.dueLocal!!), item.dueLocal!!,
                LocalDateTime.parse("2026-12-11T09:59:00")).applied
        )
        assertTrue(
            repository.move(item.id, listOf(item.dueLocal!!), item.dueLocal!!,
                LocalDateTime.parse("2026-12-11T10:01:00")).applied
        )
    }

    @Test fun skipOneLeavesTheRestOfTheSeriesUntouched() = runBlocking {
        val item = series(repeat = "hourly", hourInterval = 1, lastHandled = "2026-12-11T09:00:00")
        seed(item)
        assertTrue(repository.skip(item.id, listOf("2026-12-11T10:00:00"), "2026-12-11T10:00:00").applied)
        val stored = requireNotNull(row(item, "2026-12-11T10:00:00"))
        assertEquals(OccurrenceState.SKIPPED.key, stored.state)
        assertNull(stored.effectiveLocal)
        assertEquals(item, database.reminderDao().getById(item.id))
        assertEquals(
            LocalDateTime.parse("2026-12-11T11:00:00"),
            item.nextScheduledUnseen(
                clock.value.atZone(ZoneId.of("UTC")),
                database.occurrenceDao().getForSeries(item.id)
            )
        )
    }

    @Test fun staleNotificationActionIsRejectedAndCannotReapply() = runBlocking {
        val item = series(lastHandled = "2026-12-11T09:00:00")
        seed(item)
        assertTrue(repository.snooze(item.id, listOf(item.dueLocal!!), item.dueLocal!!, 5).applied)
        val stale = repository.snooze(item.id, listOf(item.dueLocal!!), item.dueLocal!!, 10)
        assertFalse(stale.applied)
        assertTrue(stale.stale)
        assertFalse(repository.skip(item.id, listOf(item.dueLocal!!), item.dueLocal!!).applied)
        assertEquals("2026-12-11T10:05:00", row(item, item.dueLocal!!)?.effectiveLocal)
        assertEquals(1, database.occurrenceDao().getForSeries(item.id).size)
    }

    @Test fun onceOnlySkipClosesTheReminderWithoutDelivery() = runBlocking {
        val item = series(due = "2026-12-11T20:00:00", repeat = "once")
        seed(item)
        assertTrue(repository.skip(item.id, listOf(item.dueLocal!!), item.dueLocal!!).applied)
        val stored = requireNotNull(row(item, item.dueLocal!!))
        assertEquals(OccurrenceState.SKIPPED.key, stored.state)
        val closed = requireNotNull(database.reminderDao().getById(item.id))
        assertFalse(closed.active)
        assertEquals(item.dueLocal!!, closed.lastHandledLocal)
    }

    @Test fun snoozeReopensDeliveredOnceOnlyAndDeliversAtTheNewTime() = runBlocking {
        val item = series(due = "2026-12-11T10:00:00", repeat = "once")
        seed(item)
        assertEquals(1, database.reminderDao().markHandled(item.id, item.dueLocal!!, item.dueLocal!!))
        assertFalse(database.reminderDao().getById(item.id)!!.active)
        assertTrue(repository.snooze(item.id, listOf(item.dueLocal!!), item.dueLocal!!, 10).applied)
        assertTrue(database.reminderDao().getById(item.id)!!.active)
        clock.value = Instant.parse("2026-12-11T10:10:00Z")
        scheduler().reconcile("test")
        assertEquals(listOf(LocalDateTime.parse("2026-12-11T10:10:00")), delivered)
        val closed = requireNotNull(database.reminderDao().getById(item.id))
        assertFalse(closed.active)
        assertEquals(item.dueLocal!!, closed.lastHandledLocal)
        assertNotNull(row(item, item.dueLocal!!)?.deliveredLocal)
        scheduler().reconcile("restart")
        assertEquals(1, delivered.size)
    }

    @Test fun skipRemainingTodayCancelsSnoozedAndMovedOccurrencesOnlyForThatSeries() = runBlocking {
        val item = series(
            repeat = "hourly", hourInterval = 2, lastHandled = "2026-12-11T09:00:00"
        )
        val other = series(
            id = "s2", repeat = "hourly", hourInterval = 2, lastHandled = "2026-12-11T09:00:00"
        )
        seed(item)
        seed(other)
        clock.value = Instant.parse("2026-12-11T11:00:00Z")
        // Snooze 11:00 to 11:30 and move 13:00 to 18:00.
        assertTrue(repository.snooze(item.id, listOf("2026-12-11T11:00:00"), "2026-12-11T11:00:00", 30).applied)
        assertTrue(confirmedMove(item.id, listOf("2026-12-11T13:00:00"), "2026-12-11T13:00:00",
            LocalDateTime.parse("2026-12-11T18:00:00")).applied)
        val targetEffective = row(item, "2026-12-11T11:00:00")!!.effectiveLocal
        assertTrue(repository.skipRemainingToday(item.id, listOf("2026-12-11T11:00:00"), targetEffective).applied)

        val rows = database.occurrenceDao().getForSeries(item.id)
        // Scheduled 15, 17, 19, 21 and 23 plus the snoozed 11 and moved 13.
        assertEquals(7, rows.size)
        assertTrue(rows.all { it.state == OccurrenceState.SKIPPED.key })
        assertTrue(rows.none { it.originalSlot.startsWith("2026-12-12") })
        assertTrue(database.occurrenceDao().getForSeries(other.id).isEmpty())
        assertEquals(item, database.reminderDao().getById(item.id))
        assertEquals(
            LocalDateTime.parse("2026-12-12T01:00:00"),
            item.nextScheduledUnseen(
                clock.value.atZone(ZoneId.of("UTC")),
                database.occurrenceDao().getForSeries(item.id)
            )
        )
    }

    @Test fun scheduleChangeAndDeletionClearOccurrenceRows() = runBlocking {
        val item = series(lastHandled = "2026-12-11T09:00:00")
        seed(item)
        assertTrue(repository.snooze(item.id, listOf(item.dueLocal!!), item.dueLocal!!, 5).applied)
        assertEquals(1, database.occurrenceDao().getForSeries(item.id).size)
        reminders.save(item.copy(dueLocal = "2026-12-11T11:00:00"))
        assertTrue(database.occurrenceDao().getForSeries(item.id).isEmpty())
        assertTrue(repository.move(item.id, listOf("2026-12-11T11:00:00"), "2026-12-11T11:00:00",
            LocalDateTime.parse("2026-12-11T12:00:00")).applied)
        assertEquals(1, database.occurrenceDao().getForSeries(item.id).size)
        reminders.delete(item.id)
        assertTrue(database.occurrenceDao().getForSeries(item.id).isEmpty())
    }

    @Test fun snoozeWorksForWeekdayAndCalendarSeries() = runBlocking {
        val weekday = series(
            id = "weekday", due = "2026-12-14T09:00:00", repeat = "weekdays",
            lastHandled = "2026-12-14T09:00:00"
        )
        val monthly = series(
            id = "monthly", due = "2026-12-31T09:00:00", repeat = "monthly",
            lastHandled = null
        )
        seed(weekday)
        seed(monthly)
        assertTrue(repository.snooze(weekday.id, listOf(weekday.dueLocal!!), weekday.dueLocal!!, 10).applied)
        clock.value = Instant.parse("2026-12-14T09:00:00Z")
        assertTrue(repository.snooze(weekday.id, listOf(weekday.dueLocal!!), weekday.dueLocal!!, 10).stale)
        assertEquals(
            OccurrenceState.SNOOZED.key,
            row(weekday, weekday.dueLocal!!)?.state
        )
        assertEquals(listOf(10), repository.allowedSnoozeMinutes(monthly.id, listOf(monthly.dueLocal!!), listOf(10)))
        clock.value = Instant.parse("2026-12-31T09:00:00Z")
        val allowed = repository.allowedSnoozeMinutes(
            monthly.id, listOf(monthly.dueLocal!!), SnoozeIntervalStore.get(app).intervals()
        )
        assertTrue(allowed.contains(10))
    }

    @Test fun scheduleChangeKeepsExceptionsWhoseSlotStillExists() = runBlocking {
        val item = series(
            due = "2026-12-14T09:00:00", repeat = "custom_weekdays",
            lastHandled = "2026-12-14T09:00:00"
        ).copy(repeatWeekdays = 3) // Monday and Tuesday
        seed(item)
        clock.value = Instant.parse("2026-12-14T09:00:00Z")
        assertTrue(repository.snooze(item.id, listOf(item.dueLocal!!), item.dueLocal!!, 10).applied)
        assertEquals(1, database.occurrenceDao().getForSeries(item.id).size)
        reminders.save(item.copy(repeatWeekdays = 5)) // Monday and Wednesday
        val kept = database.occurrenceDao().getForSeries(item.id)
        assertEquals(1, kept.size)
        assertEquals(OccurrenceState.SNOOZED.key, kept.single().state)
        assertEquals(item.dueLocal!!, database.reminderDao().getById(item.id)?.dueLocal)
    }

    @Test fun onceOnlySkipIsRejectedWhenRepeated() = runBlocking {
        val item = series(due = "2026-12-11T20:00:00", repeat = "once")
        seed(item)
        assertTrue(repository.skip(item.id, listOf(item.dueLocal!!), item.dueLocal!!).applied)
        val again = repository.skip(item.id, listOf(item.dueLocal!!), item.dueLocal!!)
        assertFalse(again.applied)
        assertTrue(again.stale)
    }

    @Test fun occurrenceStateSurvivesProcessRestart() = runBlocking {
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
        val name = "occurrence-restart-test.db"
        app.deleteDatabase(name)
        fun open() = Room.databaseBuilder(app, ReminderDatabase::class.java, name).build()
        val item = series(lastHandled = "2026-12-11T09:00:00")
        try {
            val first = open()
            try {
                first.reminderDao().save(item)
                assertTrue(
                    ReminderOccurrenceRepository(first, clock)
                        .snooze(item.id, listOf(item.dueLocal!!), item.dueLocal!!, 10).applied
                )
            } finally {
                first.close()
            }
            val reopened = open()
            try {
                val stored = reopened.occurrenceDao().getForSeries(item.id).single()
                assertEquals(OccurrenceState.SNOOZED.key, stored.state)
                assertEquals("2026-12-11T10:10:00", stored.effectiveLocal)
                clock.value = Instant.parse("2026-12-11T10:10:00Z")
                val delivered = mutableListOf<LocalDateTime>()
                ReminderScheduler(app, reopened.reminderDao(), reopened.occurrenceDao(), clock) { _, group ->
                    delivered += group.effectiveLocal
                }.reconcile("restart")
                assertEquals(listOf(LocalDateTime.parse("2026-12-11T10:10:00")), delivered)
                assertNotNull(reopened.occurrenceDao().getById(stored.id)?.deliveredLocal)
            } finally {
                reopened.close()
            }
        } finally {
            app.deleteDatabase(name)
        }
    }

    private class MutableClock(var value: Instant) : Clock() {
        override fun getZone(): ZoneId = ZoneOffset.UTC
        override fun withZone(zone: ZoneId): Clock = Clock.fixed(value, zone)
        override fun instant(): Instant = value
    }
}
