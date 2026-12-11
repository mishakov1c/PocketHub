package dev.mishakov.pockethub.model

import java.time.LocalDateTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ReminderSnoozeRulesTest {
    private val endOfDay = LocalDateTime.parse("2026-12-12T00:00:00")
    private val noQuiet: (LocalDateTime) -> Boolean = { false }

    private fun allowed(
        at: LocalDateTime,
        next: LocalDateTime?,
        minutes: List<Int> = SnoozeIntervals.DEFAULTS,
        quiet: (LocalDateTime) -> Boolean = noQuiet
    ): List<Int> {
        val midnight = at.toLocalDate().plusDays(1).atStartOfDay()
        return minutes.filter {
            ReminderSnoozeRules.snoozeTime(at, it, midnight, next, quiet) != null
        }
    }

    @Test fun defaultsAreTheAgreedFiveValues() {
        assertEquals(listOf(5, 10, 15, 30, 60), SnoozeIntervals.DEFAULTS)
    }

    @Test fun nextOccurrenceKeepsThirtyMinutesFree() {
        val next = LocalDateTime.parse("2026-12-11T16:00:00")
        assertEquals(listOf(5, 10, 15, 30), allowed(LocalDateTime.parse("2026-12-11T15:00:00"), next))
        assertEquals(listOf(5, 10, 15), allowed(LocalDateTime.parse("2026-12-11T15:15:00"), next))
        assertEquals(listOf(5, 10), allowed(LocalDateTime.parse("2026-12-11T15:20:00"), next))
        assertEquals(listOf(5), allowed(LocalDateTime.parse("2026-12-11T15:25:00"), next))
        assertEquals(emptyList<Int>(), allowed(LocalDateTime.parse("2026-12-11T15:30:00"), next))
    }

    @Test fun onceOnlyReminderHasNoNextOccurrenceLimit() {
        val candidate = ReminderSnoozeRules.snoozeTime(
            LocalDateTime.parse("2026-12-11T15:00:00"), 60, endOfDay, null, noQuiet
        )
        assertEquals(LocalDateTime.parse("2026-12-11T16:00:00"), candidate)
    }

    @Test fun snoozeStopsAtMidnight() {
        val at2330 = LocalDateTime.parse("2026-12-11T23:30:00")
        val midnight = LocalDateTime.parse("2026-12-12T00:00:00")
        assertEquals(
            LocalDateTime.parse("2026-12-11T23:35:00"),
            ReminderSnoozeRules.snoozeTime(at2330, 5, midnight, null, noQuiet)
        )
        assertNull(
            ReminderSnoozeRules.snoozeTime(
                LocalDateTime.parse("2026-12-11T23:31:00"), 5,
                LocalDateTime.parse("2026-12-12T00:00:00"), null, noQuiet
            )
        )
        assertNull(
            ReminderSnoozeRules.snoozeTime(at2330, 30, midnight, null, noQuiet)
        )
    }

    @Test fun snoozeLeavesQuietHoursByWholeHours() {
        val quietStart = 22
        val quietEnd = 8
        val isQuiet: (LocalDateTime) -> Boolean = {
            val hour = it.hour
            hour >= quietStart || hour < quietEnd
        }
        assertEquals(
            LocalDateTime.parse("2026-12-11T21:00:00"),
            ReminderSnoozeRules.snoozeTime(
                LocalDateTime.parse("2026-12-11T20:00:00"), 60,
                LocalDateTime.parse("2026-12-12T00:00:00"), null, isQuiet
            )
        )
        // Shifted into the next day, therefore unavailable for a same-day snooze.
        assertNull(
            ReminderSnoozeRules.snoozeTime(
                LocalDateTime.parse("2026-12-11T20:00:00"), 120,
                LocalDateTime.parse("2026-12-12T00:00:00"), null, isQuiet
            )
        )
    }

    @Test fun quietShiftStillHasToKeepThirtyMinutesBeforeTheNextPlan() {
        val isQuiet: (LocalDateTime) -> Boolean = { it.hour == 12 || it.hour == 13 }
        val shifted = ReminderSnoozeRules.snoozeTime(
            LocalDateTime.parse("2026-12-11T10:00:00"), 120,
            LocalDateTime.parse("2026-12-12T00:00:00"),
            LocalDateTime.parse("2026-12-11T14:45:00"),
            isQuiet
        )
        assertEquals(LocalDateTime.parse("2026-12-11T14:00:00"), shifted)
        assertNull(
            ReminderSnoozeRules.snoozeTime(
                LocalDateTime.parse("2026-12-11T10:00:00"), 120,
                LocalDateTime.parse("2026-12-12T00:00:00"),
                LocalDateTime.parse("2026-12-11T14:20:00"),
                isQuiet
            )
        )
    }

    @Test fun intervalListIsNormalizedAndBounded() {
        assertEquals(listOf(5, 10, 15, 30, 60), SnoozeIntervals.normalize(listOf(60, 5, 10, 15, 30, 5)))
        assertEquals(emptyList<Int>(), SnoozeIntervals.normalize(listOf(0, -5, 1441)))
    }
}
