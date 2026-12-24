package dev.mishakov.pockethub.ui

import dev.mishakov.pockethub.data.ReminderEntity
import dev.mishakov.pockethub.data.ReminderOccurrenceEntity
import java.time.ZonedDateTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReminderFilterTest {
    private val now = ZonedDateTime.parse("2026-12-21T09:30:00Z")
    private val normal = ReminderEntity("day", "Проверить почту", "2026-12-21T09:00:00", "daily", true, null, null)
    private val delivered = normal.copy(id = "once", repeat = "once", active = false, lastHandledLocal = normal.dueLocal!!)
    private val disabled = normal.copy(id = "off", active = false, explicitlyActive = false, favorite = true)
    private val other = normal.copy(id = "other", title = "Разминка", favorite = true, dueLocal = "2026-12-21T11:00:00")
    private val rows = listOf(normal, delivered, disabled, other)
    private val lines = reminderLines(rows, emptyMap(), now)

    @Test fun tabsPreserveOrderAndFollowUserSwitchAfterLocalDelivery() {
        fun matching(tab: ReminderTab) = lines.filter { it.matches(tab) }.map { it.item }
        assertEquals(listOf(normal, delivered, other, disabled), matching(ReminderTab.ALL))
        assertEquals(listOf(disabled), matching(ReminderTab.DISABLED))
        assertEquals(listOf(ReminderTab.ALL, ReminderTab.DISABLED), ReminderTab.visible)
        assertEquals(ReminderTab.ALL, ReminderTab.restore("FAVORITES"))
        assertEquals(lines.map { it.item.id }, reminderLines(rows.map { it.copy(favorite = !it.favorite) }, emptyMap(), now).map { it.item.id })
        assertTrue(lines.single { it.item == delivered }.overdue)
        assertFalse(lines.single { it.item == disabled }.overdue)
    }

    @Test fun searchAndFilterIntersectCaseInsensitively() {
        assertEquals(listOf(disabled), lines.filter { it.matches(ReminderTab.DISABLED, "ПОЧТ") }.map { it.item })
        assertTrue(lines.none { it.matches(ReminderTab.DISABLED, "Размин") })
        assertEquals(1, lines.count { it.matches(ReminderTab.DISABLED) })
    }

    @Test fun currentDayUsesTodayAndOtherDatesStayNumericAtMidnight() {
        val row = lines.single { it.item == delivered }
        assertEquals("Сегодня, 09:00", row.dateLabel(now.toLocalDate()))
        assertEquals("21.12.2026, 09:00", row.dateLabel(now.toLocalDate().plusDays(1)))
        assertEquals("21.12.2026, 09:00", row.dateLabel(now.toLocalDate().minusDays(1)))
        assertEquals(null, row.repeatLabel)
        val off = lines.single { it.item == disabled }
        assertEquals("09:00", off.dateLabel(now.toLocalDate()))
        assertEquals("21.12.2026, 09:00", off.copy(item = disabled.copy(repeat = "once")).dateLabel(now.toLocalDate().plusDays(1)))
        val custom = normal.copy(repeat = "custom_weekdays", repeatWeekdays = 32)
        assertEquals("По субботам", row.copy(item = custom).repeatLabel)
        assertEquals("Пн, Ср, Пт", row.copy(item = custom.copy(repeatWeekdays = 21)).repeatLabel)
    }

    @Test fun movedAndSnoozedSortByNewTimeAndRevertForTheNextRecurringSlot() {
        for (state in listOf("moved", "snoozed")) {
            val move = ReminderOccurrenceEntity("id", normal.id, normal.dueLocal!!, state, "2026-12-21T12:00:00")
            val ordered = reminderLines(listOf(normal, other), mapOf(normal.id to listOf(move)), now)
            assertEquals(other, ordered.first().item)
            assertEquals("Сегодня, 12:00", ordered.last().dateLabel(now.toLocalDate()))
            assertEquals(state, ordered.last().state?.key)
            assertFalse(ordered.last().overdue)
            val done = move.copy(state = "completed", changedLocal = "2026-12-21T12:11:00")
            val next = reminderLines(listOf(normal), mapOf(normal.id to listOf(done)), now.plusHours(3)).single()
            assertEquals("22.12.2026, 09:00", next.dateLabel(now.toLocalDate()))
            assertFalse(next.disabled)
            assertEquals(null, next.state)
        }
    }

    @Test fun onlyMatchingClosedOnceIsDisabledWithoutDisplayingHistory() {
        val done = ReminderOccurrenceEntity("id", delivered.id, delivered.dueLocal!!, "completed",
            "2026-12-21T09:01:00", changedLocal = "2026-12-21T09:15:00")
        fun line(action: ReminderOccurrenceEntity) =
            reminderLines(listOf(delivered), mapOf(delivered.id to listOf(action)), now).single()
        assertEquals("Выключено", line(done).dateLabel(now.toLocalDate()))
        assertTrue(line(done).disabled)
        assertFalse(line(done).overdue)
        assertEquals("Выключено", line(done.copy(changedLocal = null)).dateLabel(now.toLocalDate()))
        assertFalse(line(done.copy(originalSlot = "2026-12-20T09:00:00")).disabled)
        assertFalse(line(done.copy(state = "skipped")).overdue)
        assertFalse(line(done.copy(state = "skipped")).completed)
    }

    @Test fun skippedOnceOnlyAppearsAsDisabledAndCannotShowOldTime() {
        val skip = ReminderOccurrenceEntity("id", delivered.id, delivered.dueLocal!!, "skipped")
        val row = reminderLines(listOf(delivered), mapOf(delivered.id to listOf(skip)), now).single()
        assertTrue(row.closed)
        assertTrue(row.matches(ReminderTab.DISABLED))
        assertEquals(null, row.time)
        assertEquals("Выключено", row.dateLabel(now.toLocalDate()))
    }
}
