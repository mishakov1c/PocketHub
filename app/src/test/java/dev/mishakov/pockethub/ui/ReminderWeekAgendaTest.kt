package dev.mishakov.pockethub.ui

import dev.mishakov.pockethub.data.ReminderEntity
import dev.mishakov.pockethub.data.ReminderOccurrenceEntity
import dev.mishakov.pockethub.data.moveTimeProblem
import dev.mishakov.pockethub.model.ReminderDates
import dev.mishakov.pockethub.model.ReminderOccurrenceIdentity
import dev.mishakov.pockethub.ui.home.homeAgenda
import dev.mishakov.pockethub.ui.home.weekAgenda
import dev.mishakov.pockethub.ui.home.weekMonday
import dev.mishakov.pockethub.ui.home.weekRange
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZonedDateTime
import org.junit.Assert.*
import org.junit.Test

internal object WeekFixture {
    val now = ZonedDateTime.parse("2026-12-23T13:17:00+07:00[Asia/Novokuznetsk]")
    val monday = LocalDate.parse("2026-12-21")
    fun d(day: Int, hour: Int, minute: Int = 0) = LocalDateTime.of(2026, 12, day, hour, minute)
    fun reminder(id: String, title: String, due: LocalDateTime, repeat: String = "once", weekdays: Int? = null) =
        ReminderEntity(id, title, ReminderDates.formatStorage(due), repeat, true, null, null,
            repeatWeekdays = weekdays)
    fun exception(item: ReminderEntity, original: LocalDateTime, effective: LocalDateTime, state: String = "moved") =
        ReminderOccurrenceEntity(ReminderOccurrenceIdentity.id(item.id, original), item.id,
            ReminderDates.formatStorage(original), state, ReminderDates.formatStorage(effective))

    val service = reminder("service", "Позвонить в сервис", d(22, 17))
    val book = reminder("book", "Книга 10 мин", d(21, 8), "weekdays").copy(favorite = true)
    val exercise = reminder("exercise", "Зарядка", d(21, 15), "weekdays")
    val tea = reminder("tea", "Чай", d(23, 12))
    val milk = reminder("milk", "Купить молоко", d(23, 18))
    val next = reminder("next", "План следующей недели", d(27, 17))
    val rows = listOf(service, book, exercise, tea, milk, next)
    val actions = listOf(exception(book, d(24, 8), d(25, 14)), exception(tea, d(23, 12), d(23, 15, 30), "snoozed"))

    val dense = listOf(
            830 to "Проверить документы", 915 to "Ответить на письмо", 1000 to "Проверить оплату",
            1145 to "Забрать заказ", 1230 to "Обед", 1320 to "Подготовить список покупок",
            1530 to "Встреча", 1600 to "Забрать документы", 1900 to "Позвонить маме",
            2000 to "Прогулка", 2030 to "Включить увлажнитель", 2130 to "Подвести итоги"
        ).mapIndexed { index, (time, title) -> reminder("dense-$index", title, d(25, time / 100, time % 100)) }
}

class ReminderWeekAgendaTest {
    private val now = WeekFixture.now
    private val monday = WeekFixture.monday
    private val rows = WeekFixture.rows
    private val actions = WeekFixture.actions
    private val service = WeekFixture.service
    private val book = WeekFixture.book
    private fun d(day: Int, hour: Int, minute: Int = 0) = WeekFixture.d(day, hour, minute)
    private fun reminder(id: String, title: String, due: LocalDateTime, repeat: String = "once", weekdays: Int? = null) = WeekFixture.reminder(id, title, due, repeat, weekdays)
    private fun exception(item: ReminderEntity, original: LocalDateTime, effective: LocalDateTime, state: String = "moved") = WeekFixture.exception(item, original, effective, state)

    @Test fun canonicalSevenDayFixtureHasTwoOverdueAndEightUpcoming() {
        val plan = weekAgenda(rows.reversed(), actions.reversed(), now, monday)
        assertEquals(listOf(service.id, book.id), plan.overdue.map { it.item.id })
        assertEquals(listOf(0, 0, 3, 1, 3, 0, 1), plan.days.map { it.slots.size })
        assertEquals(listOf("exercise", "tea", "milk"), plan.days[2].slots.map { it.item.id })
        assertEquals(listOf(d(25, 8), d(24, 8), d(25, 15)), plan.days[4].slots.map { it.slot })
        assertEquals(listOf(d(25, 8), d(25, 14), d(25, 15)), plan.days[4].slots.map { it.time })
        val all = plan.overdue + plan.days.flatMap { it.slots }
        assertEquals(10, all.size)
        assertEquals(all.size, all.map { it.item.id to it.slot }.distinct().size)
        assertEquals(homeAgenda(rows, actions, now).today.filter { it.isDue(now) }, plan.overdue)
        assertEquals(plan.overdue + plan.days[2].slots, homeAgenda(rows, actions, now).today)
        val newRows = rows.map { it.copy(favorite = !it.favorite) }
        val toggled = weekAgenda(newRows, actions, now, monday)
        assertEquals(all.map { it.item.id to it.slot }, (toggled.overdue + toggled.days.flatMap { it.slots }).map { it.item.id to it.slot })
        assertTrue(book.favorite)
    }

    @Test fun overdueSectionReclassifiesAtTheClockTickAndClosesWithoutDayDuplicates() {
        val due = now.toLocalDateTime().plusMinutes(1)
        val next = now.toLocalDateTime().plusHours(2)
        val near = reminder("near", "Наступающий срок", due)
        val later = reminder("later", "Предстоящее дело", next)
        val items = listOf(near, later)
        val tick = now.plusMinutes(1)
        val pre = weekAgenda(items, emptyList(), now, monday)
        assertTrue(pre.overdue.isEmpty())
        assertEquals(listOf(near.id, later.id), pre.days[2].slots.map { it.item.id })
        val today = homeAgenda(items, emptyList(), now).today
        assertTrue(today.none { it.isDue(now) })
        // Reclassify the same cached Today projection at precisely the due minute.
        assertEquals(listOf(near.id), today.filter { it.isDue(tick) }.map { it.item.id })
        val at = weekAgenda(items, emptyList(), tick, monday)
        assertEquals(listOf(near.id), at.overdue.map { it.item.id })
        assertEquals(listOf(later.id), at.days[2].slots.map { it.item.id })
        assertEquals(2, (at.overdue + at.days.flatMap { it.slots }).map { it.item.id to it.slot }.distinct().size)
        assertTrue(weekAgenda(items, emptyList(), tick, monday.plusWeeks(1)).overdue.isEmpty())
        val closed = listOf(exception(near, due, due, "completed"))
        val post = weekAgenda(items, closed, tick, monday)
        assertTrue(post.overdue.isEmpty())
        assertEquals(listOf(later.id), post.days[2].slots.map { it.item.id })
        val postToday = homeAgenda(items, closed, tick).today
        assertEquals(listOf(later.id), postToday.map { it.item.id })
        assertTrue(postToday.none { it.isDue(tick) })
    }

    @Test fun denseAndFutureWeeksKeepAllIdentitiesAndCarryOnlyOnce() {
        val dense = WeekFixture.dense
        val plan = weekAgenda(rows + dense, actions, now, monday)
        assertEquals(2, plan.overdue.size)
        assertEquals(20, plan.days.sumOf { it.slots.size })
        assertEquals(15, plan.days[4].slots.size)
        val futureMonday = monday.plusWeeks(1)
        val future = weekAgenda(rows + dense, actions, now, futureMonday)
        assertTrue(future.overdue.isEmpty())
        assertEquals(futureMonday, future.days.first().date)
        assertTrue(future.days.flatMap { it.slots }.none { it.item.id == service.id })
        val huge = (0..999).map { index -> reminder("huge-$index", "Одинаковое название", d(25, 10)) }
        val many = weekAgenda(huge, emptyList(), now, monday)
        assertEquals(1000, many.days[4].slots.size)
        assertEquals(1000, many.days[4].slots.map { it.item.id }.distinct().size)
    }

    @Test fun manyFutureExceptionsAreNotTruncatedAndClosedOrOrphanRowsStayHidden() {
        val hourly = reminder("hourly", "Час", d(23, 0), "hourly").copy(hourInterval = 1)
        val moved = (0..30).map { offset ->
            exception(hourly, d(23, 0).plusHours(offset.toLong()), d(26, 10))
        }
        val closed = exception(hourly, d(26, 11), d(26, 11), "completed")
        val orphan = exception(hourly.copy(id = "removed"), d(23, 0), d(26, 10))
        val invalidSeries = service.copy(id = "invalid-series")
        val invalid = exception(invalidSeries, d(22, 17), d(26, 10)).copy(id = "not-an-occurrence")
        val plan = weekAgenda(listOf(hourly, service.copy(explicitlyActive = false), invalidSeries), moved + closed + orphan + invalid, now, monday)
        val saturday = plan.days[5].slots
        assertEquals(31, saturday.count { it.time == d(26, 10) && it.slot != it.time })
        assertEquals(32, saturday.count { it.time == d(26, 10) })
        assertEquals(54, saturday.size)
        assertFalse(saturday.any { it.slot == d(26, 11) })
        assertFalse(plan.overdue.any { it.item.id in setOf(service.id, invalidSeries.id) })
        assertFalse(plan.days.flatMap { it.slots }.any { it.item.id == invalidSeries.id })
    }

    @Test fun boundariesAreLocalAndPastNavigationClamps() {
        val berlin = ZonedDateTime.parse("2026-03-28T23:55:00+01:00[Europe/Berlin]")
        val week = weekAgenda(emptyList(), emptyList(), berlin, LocalDate.parse("2020-01-01"))
        assertEquals(LocalDate.parse("2026-03-23"), week.monday)
        assertEquals(LocalDate.parse("2026-03-29"), week.days.last().date)
        assertEquals(LocalDate.parse("2026-03-30"), weekMonday(berlin.toLocalDate().plusDays(2)))
        assertEquals("28.12.26–03.01.27", weekRange(LocalDate.parse("2026-12-28"), compact = true))
        assertEquals("21–27 декабря 2026", weekRange(monday))
    }

    @Test fun springGapDoesNotLoseDistinctScheduledOriginalSlots() {
        val berlin = ZonedDateTime.parse("2026-03-29T00:05:00+01:00[Europe/Berlin]")
        val day = berlin.toLocalDate()
        val hourly = reminder("hourly-gap", "Час", day.atStartOfDay(), "hourly").copy(hourInterval = 1)
        val plan = weekAgenda(listOf(hourly), emptyList(), berlin, weekMonday(day))
        val all = (plan.overdue + plan.days.last().slots).filter { it.item.id == hourly.id }
        assertEquals(24, all.size)
        assertEquals((0..23).map { day.atTime(it, 0) }, all.map { it.slot })
        assertEquals(all[2].time.atZone(berlin.zone).toInstant(), all[3].time.atZone(berlin.zone).toInstant())
        val afterGap = ZonedDateTime.parse("2026-03-29T03:00:00+02:00[Europe/Berlin]")
        val after = weekAgenda(listOf(hourly), emptyList(), afterGap, weekMonday(day))
        assertEquals((0..3).map { day.atTime(it, 0) }, after.overdue.map { it.slot })
        assertEquals(24, after.overdue.size + after.days.last().slots.size)
    }

    @Test fun autumnOverlapHasExactlyOneOriginalForEachHour() {
        val berlin = ZonedDateTime.parse("2026-10-25T00:05:00+02:00[Europe/Berlin]")
        val day = berlin.toLocalDate()
        val hourly = reminder("hourly-overlap", "Час", day.atStartOfDay(), "hourly").copy(hourInterval = 1)
        val plan = weekAgenda(listOf(hourly), emptyList(), berlin, weekMonday(day))
        val all = plan.overdue + plan.days.last().slots
        assertEquals((0..23).map { day.atTime(it, 0) }, all.map { it.slot })
        assertEquals(1, all.count { it.slot == day.atTime(2, 0) })
        assertEquals(all, homeAgenda(listOf(hourly), emptyList(), berlin).today)
        val secondCopy = ZonedDateTime.parse("2026-10-25T02:05:00+01:00[Europe/Berlin]")
        val firstCopy = ZonedDateTime.parse("2026-10-25T02:05:00+02:00[Europe/Berlin]")
        assertEquals(weekAgenda(listOf(hourly), emptyList(), firstCopy, weekMonday(day)),
            weekAgenda(listOf(hourly), emptyList(), secondCopy, weekMonday(day)))
    }

    @Test fun futureMoveUsesActualDateAndTimeAndOverdueStaysToday() {
        assertEquals(d(25, 14), moveInitialTime(d(25, 14), now))
        assertEquals(d(23, 13, 47), moveInitialTime(d(22, 17), now))
        val late = now.withHour(23).withMinute(45)
        assertEquals(d(23, 23, 59), moveInitialTime(d(22, 17), late))
        val end = now.withHour(23).withMinute(59).withSecond(30)
        assertEquals(d(23, 23, 59), moveInitialTime(d(22, 17), end))
        assertTrue(moveTimeProblem(d(23, 23, 59), d(22, 17), end)!!.contains("Выберите другую дату"))
        assertNull(moveTimeProblem(d(24, 9), d(22, 17), end))
    }
}
