package dev.mishakov.pockethub.model

import java.time.LocalDateTime
import org.junit.Assert.*
import org.junit.Test

class ReminderScheduleFilterTest {
    private fun date(value: String) = LocalDateTime.parse(value)

    @Test fun weekdaysSkipWeekend() {
        val anchor = date("2026-12-11T09:00")
        val range = ReminderScheduleFilter.aroundWeekdays(anchor, 31, date("2026-12-13T12:00"))
        assertEquals(anchor, range.latestDue)
        assertEquals(date("2026-12-14T09:00"), range.nextDue)
    }

    @Test fun futureAnchorOnExcludedDay() {
        val range = ReminderScheduleFilter.aroundWeekdays(date("2026-12-12T09:00"), 31, date("2026-12-11T12:00"))
        assertNull(range.latestDue)
        assertEquals(date("2026-12-14T09:00"), range.nextDue)
    }

    @Test fun customSundayOnly() {
        val range = ReminderScheduleFilter.aroundWeekdays(date("2026-12-11T09:00"), 64, date("2026-12-13T09:00"))
        assertEquals(date("2026-12-13T09:00"), range.latestDue)
        assertEquals(date("2026-12-20T09:00"), range.nextDue)
    }

    @Test fun overnightQuietHours() {
        assertTrue(ReminderScheduleFilter.isQuiet(22, 22, 7))
        assertTrue(ReminderScheduleFilter.isQuiet(0, 22, 7))
        assertFalse(ReminderScheduleFilter.isQuiet(7, 22, 7))
        assertFalse(ReminderScheduleFilter.isQuiet(21, 22, 7))
        assertFalse(ReminderScheduleFilter.validQuietHours(7, 7))
        assertFalse(ReminderScheduleFilter.hasAllowedHourlySlot(date("2026-12-11T23:00"), 24, 22, 7))
        assertTrue(ReminderScheduleFilter.hasAllowedHourlySlot(date("2026-12-11T23:00"), 2, 22, 7))
    }
}
