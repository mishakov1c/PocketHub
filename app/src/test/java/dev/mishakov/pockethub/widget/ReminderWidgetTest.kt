package dev.mishakov.pockethub.widget

import dev.mishakov.pockethub.data.ReminderEntity
import dev.mishakov.pockethub.data.ReminderOccurrenceEntity
import dev.mishakov.pockethub.model.OccurrenceState
import dev.mishakov.pockethub.model.ReminderDates
import dev.mishakov.pockethub.model.ReminderOccurrenceIdentity
import java.time.ZonedDateTime
import org.junit.Assert.*
import org.junit.Test

class ReminderWidgetTest {
    private val now = ZonedDateTime.parse("2026-03-05T09:00:00Z")
    private fun time(hour: Int, day: Int = 0) = now.toLocalDate().plusDays(day.toLong()).atTime(hour, 0)
    private fun stamp(hour: Int, day: Int = 0) = ReminderDates.formatStorage(time(hour, day))
    private fun row(name: String, hour: Int, day: Int = 0, rule: String = "once") =
        ReminderEntity(name, name, stamp(hour, day), rule, true, null, null)
    private fun action(id: String, hour: Int, state: OccurrenceState, effective: String?) =
        ReminderOccurrenceEntity(ReminderOccurrenceIdentity.id(id, time(hour)), id, stamp(hour), state.key, effective)

    @Test fun nearestThreeDifferentSeriesSkipDisabledInvalidAndFinishedSlots() {
        val hourly = row("hourly", 10, rule = "hourly").copy(hourInterval = 1)
        val rows = listOf(
            row("future", 7, 1), row("b", 13), hourly, row("a", 13),
            row("off", 11).copy(explicitlyActive = false), row("bad", 10).copy(dueLocal = "!"),
            row("skipped", 9), row("done", 10)
        )
        val actions = listOf(
            action("skipped", 9, OccurrenceState.SKIPPED, null),
            action("done", 10, OccurrenceState.COMPLETED, stamp(10))
        )
        val selected = widgetRows(rows, actions, now)
        assertEquals(listOf("hourly", "a", "b"), selected.map { it.id })
        assertEquals(stamp(10), selected.first().slot)
        assertTrue(selected.all { it.canComplete })
        assertEquals(selected, widgetRows(rows.reversed(), actions.reversed(), now))
    }

    @Test fun movedSlotKeepsOriginalAndFuturePreviewsCannotBeCompleted() {
        val moved = action("move", 13, OccurrenceState.MOVED, stamp(10))
        val row = row("move", 13)
        val result = widgetRows(listOf(row, row("later", 6, 2)), listOf(moved), now)
        assertEquals(stamp(13), result.first().slot)
        assertEquals(stamp(10), result.first().effective)
        assertEquals("10:00", result.first().timeLabel)
        assertFalse(result.last().canComplete)
        val next = widgetRows(listOf(row), listOf(moved.copy(effectiveLocal = stamp(11, 1))), now).single()
        assertFalse(next.canComplete)
        assertEquals(stamp(11, 1), next.effective)
        assertEquals("06.03 · 11:00", next.timeLabel)
    }

    @Test fun deliveryDoesNotCompleteAndAClosedRepeatPreviewsTomorrow() {
        val delivered = row("once", 8).copy(active = false, lastHandledLocal = stamp(8))
        val single = widgetRows(listOf(delivered), emptyList(), now).single()
        assertTrue(single.canComplete)
        val closed = action("once", 8, OccurrenceState.COMPLETED, stamp(8))
        assertTrue(widgetRows(listOf(delivered), listOf(closed), now).isEmpty())
        val tomorrow = widgetRows(listOf(row("once", 8, rule = "daily")), listOf(closed), now).single()
        assertEquals(stamp(8, 1), tomorrow.slot)
        assertFalse(tomorrow.canComplete)
    }

    @Test fun sameSlotWithNewTitleRuleOrRevisionInvalidatesClickButDeliveryAndFavouriteDoNot() {
        val item = row("series", 10)
        fun digest(row: ReminderEntity, actions: List<ReminderOccurrenceEntity> = emptyList()) =
            widgetRows(listOf(row), actions, now).single().fingerprint
        val initial = digest(item)
        assertNotEquals(initial, digest(item.copy(title = "Other")))
        assertNotEquals(initial, digest(item.copy(repeat = "daily")))
        assertEquals(initial, digest(item.copy(favorite = true)))
        assertEquals(initial, digest(item.copy(active = false, lastHandledLocal = stamp(10))))
        val moved = action("series", 10, OccurrenceState.MOVED, stamp(11))
        assertNotEquals(digest(item, listOf(moved)), digest(item, listOf(moved.copy(changedLocal = stamp(9)))))
        assertEquals(digest(item, listOf(moved)), digest(item, listOf(moved.copy(deliveredLocal = stamp(11)))))
    }

    @Test fun resizeNeverRequestsMoreThanThreeOrZero() {
        assertTrue(widgetRows(emptyList(), emptyList(), now).isEmpty())
        assertEquals(1, widgetCapacity(92, 1f))
        assertEquals(2, widgetCapacity(140, 1f))
        assertEquals(3, widgetCapacity(188, 1f))
        assertEquals(1, widgetCapacity(188, 2f))
        assertEquals(3, widgetCapacity(580, 1f))
    }
}
