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
}
