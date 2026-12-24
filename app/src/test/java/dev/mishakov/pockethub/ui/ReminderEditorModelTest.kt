package dev.mishakov.pockethub.ui

import dev.mishakov.pockethub.data.NEW_DEADLINE_REQUIRED
import dev.mishakov.pockethub.data.hasSameSchedule
import dev.mishakov.pockethub.model.ReminderDates
import dev.mishakov.pockethub.model.RepeatRule
import java.time.LocalDateTime
import java.time.ZoneOffset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ReminderEditorModelTest {
    private val now = LocalDateTime.of(2026, 12, 24, 10, 0)
    private val day = now.toLocalDate()
    private val once = EditorDraft("Книга 10 мин", now.plusMinutes(30), RepeatRule.ONCE, true, 1, 0, null, null)

    @Test fun initialTimeHonorsExplicitDayAndMidnight() {
        assertEquals(once.due, creationTime(now))
        val late = day.atTime(23, 45)
        assertEquals(day.plusDays(1).atTime(0, 15), creationTime(late))
        assertEquals(day.atTime(23, 59), creationTime(late, day))
        assertNull(creationTime(day.atTime(23, 59), day))
        assertEquals(day.plusDays(8).atTime(9, 0), creationTime(late, day.plusDays(8)))
    }

    @Test fun defaultsAndEditsKeepOrderAndResolveAgainstTheCorrectClock() {
        val buttons = QuickTime.defaults
        assertEquals(listOf("+15 мин", "+30 мин", "+1 час", "09:00", "12:00", "18:00", "Завтра 09:00"),
            QuickTime.decode(null).map { it.label })
        val chosen = now.plusDays(7)
        assertEquals(chosen.withHour(9), buttons[3].resolve(chosen, now))
        assertEquals(now.withHour(9), buttons[3].resolve(now, now))
        val first = checkNotNull(buttons.first().resolve(chosen, now))
        assertEquals(now.plusMinutes(15), first)
        assertEquals(first, buttons.first().resolve(first, now))
        assertEquals(now.plusDays(1).withHour(9), buttons.last().resolve(chosen, now))
        assertEquals(day.plusDays(1).atTime(0, 5), buttons.first().resolve(chosen, day.atTime(23, 50)))
        val extra = QuickTime(QuickTimeType.AFTER, 120)
        assertEquals("+2 ч", extra.label)
        val edited = buttons.reversed().drop(1) + extra
        assertEquals(edited, QuickTime.decode(QuickTime.encode(edited + extra)))
        assertTrue(QuickTime.decode(QuickTime.encode(emptyList())).isEmpty())
        assertNull(QuickTime(QuickTimeType.AFTER, Long.MAX_VALUE).resolve(chosen, now))
    }

    @Test fun titleValidationDoesNotTruncateLegacyText() {
        for (length in listOf(0, 120, 121, 200, 201)) {
            val draft = once.copy(title = "ж".repeat(length))
            val item = draft.item("id", null)
            assertEquals(length, item.title.length)
            assertEquals(length == 0 || length > 200, draft.problem(item, null, false, false, now) != null)
        }
        val legacy = once.copy(title = " " + "я".repeat(210) + " ")
        val initial = legacy.item("id", null).copy(title = legacy.title)
        val edited = legacy.copy(active = false)
        val item = edited.item("id", initial)
        assertNull(edited.problem(item, initial, false, false, now))
        assertEquals(initial.title, item.title)
        val padded = once.copy(title = " " + "я".repeat(200) + " ")
        assertNull(padded.problem(padded.item("id", null), null, false, false, now))
        val blank = once.copy(title = "  ")
        assertEquals(EditorField.TITLE, blank.problem(blank.item("id", null), null, false, false, now)?.field)
    }

    @Test fun hourlyPreviewUsesTheSamePhaseAndValidationAsDelivery() {
        val hourly = once.copy(rule = RepeatRule.HOURLY, due = day.atTime(23, 0), quietStart = 22, quietEnd = 9)
        fun EditorDraft.next() = item("id", null).nextPlan(now, ZoneOffset.UTC)
        assertEquals(day.plusDays(1).atTime(9, 0), hourly.next())
        assertEquals(day.plusDays(1).atTime(11, 0), hourly.copy(hours = 3).next())
        assertEquals(day.atTime(14, 0), hourly.copy(due = day.atTime(12, 0), quietStart = 12, quietEnd = 14).next())
        for (draft in listOf(hourly.copy(hours = 0), hourly.copy(hours = 25), hourly.copy(hours = 24), hourly.copy(quietEnd = 22))) {
            assertTrue(draft.problem(draft.item("id", null), null, false, false, now) != null)
            assertNull(draft.next())
        }
        assertEquals(once.due, hourly.copy(hours = 24, due = once.due).next())
    }

    @Test fun nineRulesApplyOnlyRelevantFields() {
        assertEquals(9, RepeatRule.entries.size)
        for (rule in RepeatRule.entries) {
            val draft = once.copy(rule = rule, weekdays = 21, hours = 1, quietStart = 22, quietEnd = 9)
            val item = draft.item("id", null)
            assertNull(draft.problem(item, null, false, false, now))
            assertEquals(rule == RepeatRule.HOURLY, item.quietEndHour != null)
            assertEquals(rule == RepeatRule.HOURLY, item.hourInterval != null)
            assertEquals(rule == RepeatRule.CUSTOM_WEEKDAYS, item.repeatWeekdays != null)
            if (rule == RepeatRule.CUSTOM_WEEKDAYS) {
                assertEquals(once.due.plusDays(1), item.nextPlan(now, ZoneOffset.UTC))
                val empty = draft.copy(weekdays = 0)
                assertEquals(EditorField.DAYS, empty.problem(empty.item("id", null), null, false, false, now)?.field)
            }
        }
    }

    @Test fun previewSkipsExcludedSlotsOfAnExistingSeries() {
        val item = once.copy(rule = RepeatRule.DAILY).item("id", null)
        val skipped = dev.mishakov.pockethub.data.ReminderOccurrenceEntity("slot", item.id, item.dueLocal!!, "skipped")
        assertEquals(once.due, item.nextPlan(now, ZoneOffset.UTC))
        assertEquals(once.due.plusDays(1), item.nextPlan(now, ZoneOffset.UTC, listOf(skipped)))
    }

    @Test fun calendarAnchorSurvivesTimeChangeOnClampedDate() {
        val february = LocalDateTime.of(2027, 2, 28, 8, 0)
        for ((rule, anchorDay) in listOf(RepeatRule.MONTHLY to 31, RepeatRule.YEARLY to 29)) {
            val draft = once.copy(rule = rule, due = february)
            val initial = draft.item("id", null).copy(repeatDay = anchorDay)
            val edited = draft.copy(due = february.plusHours(1)).item(initial.id, initial)
            assertEquals(anchorDay, edited.repeatDay)
            val next = if (anchorDay == 31) LocalDateTime.of(2027, 3, 31, 9, 0) else LocalDateTime.of(2028, 2, 29, 9, 0)
            assertEquals(next, edited.nextPlan(february.plusHours(2), ZoneOffset.UTC))
            assertEquals(1, draft.copy(due = february.plusDays(1)).item(initial.id, initial).repeatDay)
        }
    }

    @Test fun overdueRenameDoesNotRearmOrChangeSchedule() {
        val disabled = once.copy(active = false, due = day.minusDays(4).atTime(17, 0))
        val initial = disabled.item("id", null)
        assertTrue(initial.needsNewDeadline(now))
        val renamed = disabled.copy(title = "Другое")
        val item = renamed.item("id", initial)
        assertTrue(item.hasSameSchedule(initial))
        assertFalse(item.active)
        assertNull(renamed.problem(item, initial, false, false, now))
        val enabled = disabled.copy(active = true)
        for (closed in listOf(true, false)) {
            assertEquals(NEW_DEADLINE_REQUIRED, enabled.problem(enabled.item("id", initial), initial, closed, true, now)?.message)
            val valid = enabled.copy(due = now.plusMinutes(10))
            assertNull(valid.problem(valid.item("id", initial), initial, closed, true, now))
        }
        val series = disabled.copy(rule = RepeatRule.DAILY)
        assertEquals(EditorField.DEADLINE, series.problem(series.item("id", initial), initial, false, false, now)?.field)
        assertEquals(ReminderDates.formatStorage(disabled.due), initial.dueLocal!!)
        val legacy = renamed.copy(due = disabled.due.withSecond(42))
        val withSeconds = initial.copy(dueLocal = "2026-12-20T17:00:42")
        assertTrue(legacy.item("id", withSeconds).hasSameSchedule(withSeconds))
    }
}
