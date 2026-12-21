package dev.mishakov.pockethub.ui

import dev.mishakov.pockethub.data.ReminderEntity
import dev.mishakov.pockethub.data.hasReminderHistory
import dev.mishakov.pockethub.data.ReminderOccurrenceEntity
import java.time.ZonedDateTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReminderFilterTest {
    private val now = ZonedDateTime.parse("2026-12-21T09:30:00Z")
    private val normal = ReminderEntity("day", "Проверить почту", "2026-12-21T09:00:00", "daily", true, null, null)
    private val delivered = normal.copy(id = "once", repeat = "once", active = false, lastHandledLocal = normal.dueLocal)
    private val disabled = normal.copy(id = "off", active = false, explicitlyActive = false, favorite = true)
    private val other = normal.copy(id = "other", title = "Разминка", favorite = true, dueLocal = "2026-12-21T11:00:00")
    private val rows = listOf(normal, delivered, disabled, other)
    private val lines = reminderLines(rows, emptyMap(), now)

    @Test fun tabsPreserveOrderAndFollowUserSwitchAfterLocalDelivery() {
        fun matching(tab: ReminderTab) = lines.filter { it.matches(tab) }.map { it.item }
        assertEquals(listOf(normal, delivered, other, disabled), matching(ReminderTab.ALL))
        assertEquals(listOf(disabled), matching(ReminderTab.DISABLED))
        assertEquals(listOf(other, disabled), matching(ReminderTab.FAVORITES))
        assertTrue(lines.single { it.item == delivered }.overdue)
        assertFalse(lines.single { it.item == disabled }.overdue)
    }

    @Test fun searchAndFilterIntersectCaseInsensitively() {
        assertEquals(listOf(disabled), lines.filter { it.matches(ReminderTab.FAVORITES, "ПОЧТ") }.map { it.item })
        assertTrue(lines.none { it.matches(ReminderTab.DISABLED, "Размин") })
        assertEquals(2, lines.count { it.matches(ReminderTab.FAVORITES) })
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
            val move = ReminderOccurrenceEntity("id", normal.id, normal.dueLocal, state, "2026-12-21T12:00:00")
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

    @Test fun onlyMatchingCompletedOnceIsDisabledAndNeverUsesAScheduledTimeAsCompletion() {
        val done = ReminderOccurrenceEntity("id", delivered.id, delivered.dueLocal, "completed",
            "2026-12-21T09:01:00", changedLocal = "2026-12-21T09:15:00")
        fun line(action: ReminderOccurrenceEntity) =
            reminderLines(listOf(delivered), mapOf(delivered.id to listOf(action)), now).single()
        assertEquals("Сегодня, 09:15", line(done).dateLabel(now.toLocalDate()))
        assertTrue(line(done).disabled)
        assertFalse(line(done).overdue)
        assertEquals("Время выполнения неизвестно", line(done.copy(changedLocal = null)).dateLabel(now.toLocalDate()))
        assertFalse(line(done.copy(originalSlot = "2026-12-20T09:00:00")).disabled)
        assertFalse(line(done.copy(state = "skipped")).overdue)
        assertFalse(line(done.copy(state = "skipped")).completed)
    }

    @Test fun futureMoveAloneIsNotPastHistoryButDeliveryOrPastSlotProtectsIt() {
        val row = ReminderOccurrenceEntity("id", other.id, other.dueLocal, "moved", "2026-12-21T12:30:00")
        fun guarded(action: ReminderOccurrenceEntity) = hasReminderHistory(other, listOf(action), now.toLocalDateTime())
        assertFalse(guarded(row))
        assertTrue(guarded(row.copy(state = "skipped")))
        assertTrue(guarded(row.copy(deliveredLocal = normal.dueLocal)))
        assertTrue(guarded(row.copy(originalSlot = normal.dueLocal)))
        assertTrue(guarded(row.copy(effectiveLocal = normal.dueLocal)))
    }
}
