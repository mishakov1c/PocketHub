package dev.mishakov.pockethub.model

import java.time.LocalDateTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ReminderDatesTest {
    @Test
    fun storageTimeMatchesDesktopFormat() {
        val date = LocalDateTime.of(2026, 11, 23, 19, 5, 44)
        assertEquals("2026-11-23T19:05:00", ReminderDates.formatStorage(date))
        assertEquals(
            LocalDateTime.of(2026, 11, 23, 19, 5),
            ReminderDates.parseStorage("2026-11-23T19:05:00")
        )
    }

    @Test
    fun invalidDateDoesNotCrashTheList() {
        assertNull(ReminderDates.parseStorage("2026-99-99T19:00:00"))
        assertNull(ReminderDates.parseStorage("2026-02-31T19:00:00"))
        assertEquals("Некорректная дата", ReminderDates.formatDisplay("not-a-date"))
    }

    @Test
    fun monthlyRetainsTheOriginalDayAndYearlyRetainsLeapDay() {
        val day31 = LocalDateTime.of(2026, 1, 31, 9, 0)
        val leapDay = LocalDateTime.of(2028, 2, 29, 9, 0)
        assertEquals(31, ReminderDates.repeatDay(RepeatRule.MONTHLY, day31))
        assertNull(ReminderDates.repeatMonth(RepeatRule.MONTHLY, day31))
        assertEquals(29, ReminderDates.repeatDay(RepeatRule.YEARLY, leapDay))
        assertEquals(2, ReminderDates.repeatMonth(RepeatRule.YEARLY, leapDay))
    }

    @Test
    fun oneTimeDailyAndWeeklyDoNotHaveCalendarAnchors() {
        val date = LocalDateTime.of(2026, 11, 16, 10, 0)
        listOf(RepeatRule.ONCE, RepeatRule.HOURLY, RepeatRule.DAILY, RepeatRule.WEEKLY).forEach { rule ->
            assertNull(ReminderDates.repeatDay(rule, date))
            assertNull(ReminderDates.repeatMonth(rule, date))
        }
    }

    @Test
    fun allRepeatKeysRoundTripAndUnknownKeyFallsBackToOnce() {
        assertEquals(
            listOf("once", "hourly", "daily", "weekdays", "weekends", "custom_weekdays", "weekly", "monthly", "yearly"),
            RepeatRule.entries.map { it.key }
        )
        RepeatRule.entries.forEach { rule ->
            assertEquals(rule, RepeatRule.fromKey(rule.key))
        }
        assertEquals(RepeatRule.ONCE, RepeatRule.fromKey("unknown"))
    }

    @Test
    fun calendarAnchorsSurviveStorageRoundTrip() {
        val dates = listOf(
            LocalDateTime.of(2027, 1, 31, 23, 59),
            LocalDateTime.of(2027, 4, 30, 0, 0),
            LocalDateTime.of(2028, 2, 29, 9, 0),
            LocalDateTime.of(2027, 12, 31, 12, 30)
        )
        dates.forEach { original ->
            val restored = requireNotNull(ReminderDates.parseStorage(ReminderDates.formatStorage(original)))
            assertEquals(original, restored)
            assertEquals(original.dayOfMonth, ReminderDates.repeatDay(RepeatRule.MONTHLY, restored))
            assertEquals(original.dayOfMonth, ReminderDates.repeatDay(RepeatRule.YEARLY, restored))
            assertEquals(original.monthValue, ReminderDates.repeatMonth(RepeatRule.YEARLY, restored))
        }
    }

    @Test
    fun leapDayIsAcceptedOnlyInLeapYears() {
        assertEquals(
            LocalDateTime.of(2028, 2, 29, 9, 0),
            ReminderDates.parseStorage("2028-02-29T09:00:00")
        )
        assertNull(ReminderDates.parseStorage("2027-02-29T09:00:00"))
        assertNull(ReminderDates.parseStorage("2100-02-29T09:00:00"))
        assertNull(ReminderDates.parseStorage("2028-02-29T24:00:00"))
    }
}
