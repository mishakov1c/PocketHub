package dev.mishakov.pockethub.model

import java.time.LocalDateTime
import java.time.ZonedDateTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ReminderRecurrenceTest {
    private fun date(s: String): LocalDateTime = LocalDateTime.parse(s)

    @Test fun hourlyIsAnchoredAndLateDeliveryDoesNotShift() {
        val anchor = date("2026-11-16T09:00:00")
        val range = ReminderRecurrence.around(anchor, RepeatRule.HOURLY, 2, date("2026-11-16T13:42:00"))
        assertEquals(date("2026-11-16T13:00:00"), range.latestDue)
        assertEquals(date("2026-11-16T15:00:00"), range.nextDue)
    }

    @Test fun hourlyAcrossMidnightIsNotSilencedYet() {
        val range = ReminderRecurrence.around(date("2026-11-16T23:00:00"), RepeatRule.HOURLY, 2, date("2026-11-17T02:00:00"))
        assertEquals(date("2026-11-17T01:00:00"), range.latestDue)
        assertEquals(date("2026-11-17T03:00:00"), range.nextDue)
    }

    @Test fun dailyAndWeeklyKeepOriginalClockTime() {
        val anchor = date("2026-11-16T09:30:00")
        assertEquals(date("2026-11-16T09:30:00"),
            ReminderRecurrence.around(anchor, RepeatRule.DAILY, null, date("2026-11-17T08:00:00")).latestDue)
        assertEquals(date("2026-11-23T09:30:00"),
            ReminderRecurrence.around(anchor, RepeatRule.WEEKLY, null, date("2026-11-23T08:00:00")).nextDue)
    }

    @Test fun monthly31stClampsWithoutDrifting() {
        val a = date("2026-01-31T10:00:00")
        val feb = ReminderRecurrence.around(a, RepeatRule.MONTHLY, null, date("2026-02-28T10:01:00"))
        assertEquals(date("2026-02-28T10:00:00"), feb.latestDue)
        assertEquals(date("2026-03-31T10:00:00"), feb.nextDue)
    }

    @Test fun importedClampedCalendarCursorRetainsOriginalDayWithoutInventingPastSlots() {
        val monthly = date("2027-02-28T09:00")
        assertEquals(SurroundingOccurrences(null, monthly),
            ReminderRecurrence.around(monthly, RepeatRule.MONTHLY, null,
                monthly.minusDays(1), repeatDay = 31))
        assertEquals(SurroundingOccurrences(monthly, date("2027-03-31T09:00")),
            ReminderRecurrence.around(monthly, RepeatRule.MONTHLY, null, monthly, repeatDay = 31))
        val yearly = date("2027-02-28T11:00")
        assertEquals(SurroundingOccurrences(yearly, date("2028-02-29T11:00")),
            ReminderRecurrence.around(yearly, RepeatRule.YEARLY, null,
                yearly.atZone(java.time.ZoneId.of("UTC")), repeatDay = 29, repeatMonth = 2))
        assertEquals(SurroundingOccurrences(null, null),
            ReminderRecurrence.around(yearly, RepeatRule.YEARLY, null, yearly, repeatDay = 31, repeatMonth = 2))
    }

    @Test fun leapDayClampsAndReturnsToLeapDay() {
        val a = date("2024-02-29T11:00:00")
        val range = ReminderRecurrence.around(a, RepeatRule.YEARLY, null, date("2027-03-01T00:00:00"))
        assertEquals(date("2027-02-28T11:00:00"), range.latestDue)
        assertEquals(date("2028-02-29T11:00:00"), range.nextDue)
    }

    @Test fun onceOnlyHasNoNextAfterDue() {
        val a = date("2026-11-16T09:00:00")
        assertNull(ReminderRecurrence.around(a, RepeatRule.ONCE, null, a).nextDue)
        assertEquals(a, ReminderRecurrence.around(a, RepeatRule.ONCE, null, a).latestDue)
    }

    @Test fun newFutureRemindersAreNotOverdue() {
        val a = date("2026-11-16T09:00:00")
        val around = ReminderRecurrence.around(a, RepeatRule.DAILY, null, date("2026-11-15T22:00:00"))
        assertNull(around.latestDue)
        assertEquals(a, around.nextDue)
    }

    @Test fun invalidHourlyIntervalIsNotScheduled() {
        val a = date("2026-11-16T09:00:00")
        listOf(null, -1, 0, 25).forEach { hours ->
            val around = ReminderRecurrence.around(a, RepeatRule.HOURLY, hours, date("2026-11-17T09:00:00"))
            assertNull(around.latestDue)
            assertNull(around.nextDue)
            val future = ReminderRecurrence.around(a, RepeatRule.HOURLY, hours, date("2026-11-15T09:00:00"))
            assertNull(future.nextDue)
        }
    }

    @Test fun deliveredSlotCannotRepeatOrRewind() {
        val slot = date("2026-11-16T13:00:00")
        assertTrue(ReminderRecurrence.isUnseen(null, slot))
        assertTrue(ReminderRecurrence.isUnseen("2026-11-16T11:00:00", slot))
        assertFalse(ReminderRecurrence.isUnseen("2026-11-16T13:00:00", slot))
        assertFalse(ReminderRecurrence.isUnseen("2026-11-16T15:00:00", slot))
        assertTrue(ReminderRecurrence.isUnseen("corrupted-date", slot))
    }

    @Test fun allHourlyIntervalsStayAnchoredAcrossYearBoundary() {
        val anchor = date("2026-12-31T23:15:00")
        for (hours in 1..24) {
            val range = ReminderRecurrence.around(
                anchor, RepeatRule.HOURLY, hours, anchor.plusHours(hours * 100L).plusMinutes(42)
            )
            assertEquals(anchor.plusHours(hours * 100L), range.latestDue)
            assertEquals(anchor.plusHours(hours * 101L), range.nextDue)
        }
    }

    @Test fun missingSpringClockTimeIsNotDeliveredBeforeItsAlarmInstant() {
        val anchor = date("2026-03-07T02:30:00")
        val now = ZonedDateTime.parse("2026-03-08T03:00:00-04:00[America/New_York]")
        val range = ReminderRecurrence.around(anchor, RepeatRule.DAILY, null, now)
        assertEquals(anchor, range.latestDue)
        assertEquals(date("2026-03-08T02:30:00"), range.nextDue)
        assertEquals(now.toInstant().plusSeconds(1800), range.nextDue!!.atZone(now.zone).toInstant())
    }

    @Test fun autumnClockRollbackDoesNotHideAnAlreadyDueLocalSlot() {
        val anchor = date("2026-10-31T01:30:00")
        val secondOneTen = ZonedDateTime.parse("2026-11-01T01:10:00-05:00[America/New_York]")
        val range = ReminderRecurrence.around(anchor, RepeatRule.DAILY, null, secondOneTen)
        assertEquals(date("2026-11-01T01:30:00"), range.latestDue)
        assertEquals(date("2026-11-02T01:30:00"), range.nextDue)
    }

    @Test fun weekRulesFilterTheAnchorAndCrossWeekBoundaries() {
        val friday = date("2026-12-11T09:00")
        val sunday = date("2026-12-13T10:00")
        val monday = date("2026-12-14T09:00")
        assertEquals(SurroundingOccurrences(friday, monday), ReminderRecurrence.around(friday, RepeatRule.WEEKDAYS, null, sunday))
        assertEquals(
            SurroundingOccurrences(date("2026-12-13T09:00"), date("2026-12-19T09:00")),
            ReminderRecurrence.around(friday, RepeatRule.WEEKENDS, null, monday)
        )
        val saturday = date("2026-12-12T09:00")
        assertEquals(
            SurroundingOccurrences(null, monday),
            ReminderRecurrence.around(saturday, RepeatRule.CUSTOM_WEEKDAYS, null, sunday, repeatWeekdays = 1)
        )
        assertEquals(
            SurroundingOccurrences(monday, monday.plusWeeks(1)),
            ReminderRecurrence.around(saturday, RepeatRule.CUSTOM_WEEKDAYS, null, monday, repeatWeekdays = 1)
        )
    }

    @Test fun invalidWeekdayMasksNeverProduceOccurrences() {
        val anchor = date("2026-12-11T09:00")
        for (invalid in listOf(null, 0, -1, 128, 129)) {
            assertEquals(
                SurroundingOccurrences(null, null),
                ReminderRecurrence.around(anchor, RepeatRule.CUSTOM_WEEKDAYS, null, anchor, repeatWeekdays = invalid)
            )
        }
    }

    @Test fun overnightQuietHoursPreserveHourlyPhaseAcrossDays() {
        val anchor = date("2026-12-11T17:15")
        val range = ReminderRecurrence.around(
            anchor, RepeatRule.HOURLY, 5, date("2026-12-12T06:59"), quietStartHour = 22, quietEndHour = 8
        )
        assertEquals(SurroundingOccurrences(anchor, date("2026-12-12T08:15")), range)
        assertEquals(
            SurroundingOccurrences(date("2026-12-12T08:15"), date("2026-12-12T13:15")),
            ReminderRecurrence.around(anchor, RepeatRule.HOURLY, 5, date("2026-12-12T08:15"), quietStartHour = 22, quietEndHour = 8)
        )
    }

    @Test fun daytimeQuietHoursIncludeStartAndExcludeEnd() {
        val anchor = date("2026-12-11T08:00")
        val range = ReminderRecurrence.around(
            anchor, RepeatRule.HOURLY, 2, date("2026-12-11T10:00"), quietStartHour = 10, quietEndHour = 14
        )
        assertEquals(SurroundingOccurrences(anchor, date("2026-12-11T14:00")), range)
    }

    @Test fun invalidOrFullyBlockedQuietHoursHaveNoOccurrences() {
        val anchor = date("2026-12-11T23:00")
        for ((start, end) in listOf(22 to 9, 22 to 22, 24 to 9, null to 9)) {
            assertEquals(
                SurroundingOccurrences(null, null),
                ReminderRecurrence.around(anchor, RepeatRule.HOURLY, 24, anchor, quietStartHour = start, quietEndHour = end)
            )
        }
    }

    @Test fun dstGapDoesNotShiftAnHourlyAlertIntoQuietHours() {
        val anchor = date("2026-03-07T02:30")
        val now = ZonedDateTime.parse("2026-03-08T03:35-04:00[America/New_York]")
        val range = ReminderRecurrence.around(anchor, RepeatRule.HOURLY, 2, now, quietStartHour = 3, quietEndHour = 4)
        assertEquals(SurroundingOccurrences(date("2026-03-08T00:30"), date("2026-03-08T04:30")), range)
    }

    @Test fun customWeekdayUsesOnlyFirstCopyOfOverlappedHour() {
        val sunday = date("2026-11-01T01:30")
        val now = ZonedDateTime.parse("2026-11-01T01:10-05:00[America/New_York]")
        val range = ReminderRecurrence.around(sunday, RepeatRule.CUSTOM_WEEKDAYS, null, now, repeatWeekdays = 64)
        assertEquals(SurroundingOccurrences(sunday, sunday.plusWeeks(1)), range)
    }

    @Test fun offsetJumpCannotMoveASelectedDayIntoAnExcludedDay() {
        val friday = date("2011-12-30T09:00")
        val now = ZonedDateTime.parse("2011-12-29T12:00-10:00[Pacific/Apia]")
        val range = ReminderRecurrence.around(friday, RepeatRule.CUSTOM_WEEKDAYS, null, now, repeatWeekdays = 16)
        assertEquals(SurroundingOccurrences(null, friday.plusWeeks(1)), range)
    }
}
