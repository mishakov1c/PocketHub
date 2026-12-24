package dev.mishakov.pockethub.data

import dev.mishakov.pockethub.model.OccurrenceState
import dev.mishakov.pockethub.model.ReminderOccurrenceIdentity
import java.time.LocalDateTime
import java.time.ZonedDateTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ReminderOccurrencePlannerTest {
    private val now = ZonedDateTime.parse("2026-12-11T08:00:00Z")

    private fun series(
        id: String = "s1",
        due: String = "2026-12-10T09:00:00",
        repeat: String = "daily",
        hourInterval: Int? = null,
        quietStart: Int? = null,
        quietEnd: Int? = null,
        lastHandled: String? = null
    ) = ReminderEntity(
        id = id, title = "Test", dueLocal = due, repeat = repeat, active = true,
        repeatDay = null, repeatMonth = null, hourInterval = hourInterval,
        lastHandledLocal = lastHandled, quietStartHour = quietStart, quietEndHour = quietEnd
    )

    private fun occurrence(
        series: ReminderEntity,
        slot: LocalDateTime,
        state: OccurrenceState,
        effective: LocalDateTime? = null,
        delivered: LocalDateTime? = null
    ) = ReminderOccurrenceEntity(
        id = ReminderOccurrenceIdentity.id(series.id, slot),
        seriesId = series.id,
        originalSlot = dev.mishakov.pockethub.model.ReminderDates.formatStorage(slot),
        state = state.key,
        effectiveLocal = effective?.let(dev.mishakov.pockethub.model.ReminderDates::formatStorage),
        deliveredLocal = delivered?.let(dev.mishakov.pockethub.model.ReminderDates::formatStorage)
    )

    @Test fun listSortsByActualNextSlotInsteadOfSeriesAnchor() {
        val daily = series(id = "daily", lastHandled = "2026-12-10T09:00:00")
        val early = series(id = "early", due = "2026-12-11T08:30:00")
        val disabled = series(id = "off").copy(active = false)
        val later = series(id = "later", due = "2026-12-11T12:00:00")
        val rows = listOf(disabled, daily, later, early)
        val entries = reminderListEntries(rows, emptyMap(), now)
        assertEquals(listOf("early", "daily", "later", "off"), entries.map { it.item.id })
        val slot = LocalDateTime.parse("2026-12-11T09:00:00")
        val skip = occurrence(daily, slot, OccurrenceState.SKIPPED)
        val skipped = reminderListEntries(rows, mapOf(daily.id to listOf(skip)), now)
        assertEquals(listOf("early", "later", "daily", "off"), skipped.map { it.item.id })
        assertEquals(slot.plusDays(1), skipped[2].shownTime)
    }

    @Test fun listRespectsSnoozeMoveDeliveryAndStableTieBreaks() {
        val a = series(id = "a", due = "2026-12-11T09:00:00")
        val b = a.copy(id = "b")
        val slot = LocalDateTime.parse(a.dueLocal!!)
        val snoozed = occurrence(a, slot, OccurrenceState.SNOOZED, slot.plusMinutes(20))
        val moved = occurrence(b, slot, OccurrenceState.MOVED, slot.plusDays(2))
        val rows = listOf(b, a)
        val entries = reminderListEntries(rows, mapOf("a" to listOf(snoozed), "b" to listOf(moved)), now)
        assertEquals(snoozed, entries.first().exception)
        assertEquals(slot.plusMinutes(20), entries.first().shownTime)
        assertNull(entries.last().exception)
        assertEquals(slot.plusDays(1), entries.last().shownTime)
        val delivered = snoozed.copy(deliveredLocal = "2026-12-11T09:20:00")
        val next = reminderListEntries(rows, mapOf("a" to listOf(delivered), "b" to listOf(moved)), now.plusHours(2))
        assertEquals(listOf("a", "b"), next.map { it.item.id })
        assertEquals(slot.plusMinutes(20), next.first().shownTime)
        assertEquals(delivered, next.first().exception)
        assertEquals(slot.plusDays(1), next.last().shownTime)
        assertNull(next.last().exception)
        assertTrue(a.deliveryGroups(now.plusHours(2), listOf(delivered)).isEmpty())
    }

    @Test fun attentionOrderDoesNotChangeTargetsOrResurrectSkippedSlots() {
        val once = series(id = "once", repeat = "once", lastHandled = "2026-12-10T09:00:00")
            .copy(active = false, explicitlyActive = true, favorite = true)
        val snooze = series(id = "snooze", due = "2026-12-11T06:00:00")
        val moved = series(id = "moved", due = "2026-12-11T06:00:00")
        val upA = series(id = "a", due = "2026-12-11T10:00:00")
        val upB = upA.copy(id = "b", favorite = true)
        val done = once.copy(id = "done", favorite = false)
        val slot = LocalDateTime.parse(snooze.dueLocal!!)
        val deferred = occurrence(snooze, slot, OccurrenceState.SNOOZED, slot.plusHours(1), slot.plusHours(1))
        val future = occurrence(moved, slot, OccurrenceState.MOVED, slot.plusHours(5))
        val completed = occurrence(done, LocalDateTime.parse(done.dueLocal!!), OccurrenceState.COMPLETED)
        val actions = mapOf(snooze.id to listOf(deferred), moved.id to listOf(future), done.id to listOf(completed))
        val rows = listOf(done, upB, moved, snooze, once, upA)
        val ordered = reminderListEntries(rows, actions, now)
        assertEquals(listOf("once", "snooze", "a", "b", "moved", "done"), ordered.map { it.item.id })
        assertEquals(slot.plusHours(1), ordered[1].shownTime)
        assertEquals(deferred, ordered[1].exception)
        val skip = occurrence(snooze, slot, OccurrenceState.SKIPPED)
        assertEquals(listOf("once", "a", "b", "moved", "snooze", "done"),
            reminderListEntries(rows.reversed(), actions + (snooze.id to listOf(skip)), now).map { it.item.id })
        assertEquals(slot.plusDays(1),
            reminderListEntries(rows, actions, now.plusDays(1)).first { it.item.id == "snooze" }.attentionTime)
    }

    @Test fun onlyTheMostRecentMissedOccurrenceIsDelivered() {
        val item = series()
        assertEquals(LocalDateTime.parse("2026-12-10T09:00:00"), item.latestUnseenScheduled(now, emptyList()))
        assertEquals(
            LocalDateTime.parse("2026-12-11T09:00:00"),
            item.nextScheduledUnseen(now, emptyList())
        )
        val handled = item.copy(lastHandledLocal = "2026-12-10T09:00:00")
        assertNull(handled.latestUnseenScheduled(now, emptyList()))
        assertEquals(
            LocalDateTime.parse("2026-12-11T09:00:00"),
            handled.nextScheduledUnseen(now, emptyList())
        )
    }

    @Test fun skippedSlotIsNotDeliveredAndDoesNotReleaseAnOlderOne() {
        val item = series(lastHandled = "2026-12-10T09:00:00")
        val skip = occurrence(item, LocalDateTime.parse("2026-12-11T09:00:00"), OccurrenceState.SKIPPED)
        assertEquals(
            LocalDateTime.parse("2026-12-12T09:00:00"),
            item.nextScheduledUnseen(now, listOf(skip))
        )
        // The latest due scheduled slot is not skipped here: 2026-12-10 was handled.
        assertNull(item.latestUnseenScheduled(now, listOf(skip)))

        val due = series(lastHandled = "2026-12-09T09:00:00")
        val skippedLatest = occurrence(
            due, LocalDateTime.parse("2026-12-10T09:00:00"), OccurrenceState.SKIPPED
        )
        assertNull(due.latestUnseenScheduled(now, listOf(skippedLatest)))
    }

    @Test fun sameTimeOccurrencesOfOneSeriesFormOneDeliveryGroup() {
        val item = series(
            due = "2026-12-11T09:00:00", repeat = "hourly", hourInterval = 1,
            lastHandled = "2026-12-11T09:00:00"
        )
        val moved = occurrence(
            item, LocalDateTime.parse("2026-12-11T09:00:00"), OccurrenceState.MOVED,
            effective = LocalDateTime.parse("2026-12-11T10:00:00")
        )
        val groups = item.deliveryGroups(
            ZonedDateTime.parse("2026-12-11T10:00:00Z"), listOf(moved)
        )
        assertEquals(1, groups.size)
        val group = groups.single()
        assertEquals(LocalDateTime.parse("2026-12-11T10:00:00"), group.effectiveLocal)
        assertEquals(LocalDateTime.parse("2026-12-11T10:00:00"), group.plannedSlot)
        assertEquals(listOf(moved.id), group.exceptionIds)
        assertEquals(
            listOf(
                LocalDateTime.parse("2026-12-11T09:00:00"),
                LocalDateTime.parse("2026-12-11T10:00:00")
            ),
            group.originalSlots
        )
        assertTrue(group.skipHasChoice)
    }

    @Test fun deliveredOccurrenceIsNotReturnedAgain() {
        val item = series(
            due = "2026-12-11T09:00:00", repeat = "hourly", hourInterval = 1,
            lastHandled = "2026-12-11T10:00:00"
        )
        val delivered = occurrence(
            item, LocalDateTime.parse("2026-12-11T09:00:00"), OccurrenceState.SNOOZED,
            effective = LocalDateTime.parse("2026-12-11T10:00:00"),
            delivered = LocalDateTime.parse("2026-12-11T10:00:00")
        )
        assertTrue(
            item.deliveryGroups(ZonedDateTime.parse("2026-12-11T10:05:00Z"), listOf(delivered)).isEmpty()
        )
    }

    @Test fun remainingTodayKeepsFutureDaysAndOtherSeriesOut() {
        val item = series(lastHandled = "2026-12-11T09:00:00")
        val movedTomorrow = occurrence(
            item, LocalDateTime.parse("2026-12-11T09:00:00"), OccurrenceState.MOVED,
            effective = LocalDateTime.parse("2026-12-12T10:00:00")
        )
        val remaining = item.remainingToday(now, listOf(movedTomorrow))
        assertTrue(remaining.isEmpty())
        val tomorrow = item.nextScheduledUnseen(now, listOf(movedTomorrow))
        assertEquals(LocalDateTime.parse("2026-12-12T09:00:00"), tomorrow)
    }

    @Test fun remainingTodayIncludesSnoozedAndMovedOccurrences() {
        val item = series(
            due = "2026-12-11T09:00:00", repeat = "hourly", hourInterval = 2,
            lastHandled = "2026-12-11T09:00:00"
        )
        val snoozed = occurrence(
            item, LocalDateTime.parse("2026-12-11T11:00:00"), OccurrenceState.SNOOZED,
            effective = LocalDateTime.parse("2026-12-11T11:20:00")
        )
        val moved = occurrence(
            item, LocalDateTime.parse("2026-12-11T13:00:00"), OccurrenceState.MOVED,
            effective = LocalDateTime.parse("2026-12-11T18:00:00")
        )
        val remaining = item.remainingToday(now, listOf(snoozed, moved))
        assertTrue(remaining.any { it.occurrenceId == snoozed.id })
        assertTrue(remaining.any { it.occurrenceId == moved.id })
        assertTrue(remaining.any { it.planned })
        assertFalse(remaining.any { it.effectiveLocal.toLocalDate() != now.toLocalDate() })
    }

    @Test fun scheduledSlotValidationUsesTheOriginalSeries() {
        val daily = series()
        assertTrue(daily.isScheduledSlot(LocalDateTime.parse("2026-12-11T09:00:00")))
        assertFalse(daily.isScheduledSlot(LocalDateTime.parse("2026-12-11T10:00:00")))
        val quiet = series(
            due = "2026-12-11T17:15:00", repeat = "hourly", hourInterval = 5,
            quietStart = 22, quietEnd = 8
        )
        assertTrue(quiet.isScheduledSlot(LocalDateTime.parse("2026-12-11T17:15:00")))
        assertFalse(quiet.isScheduledSlot(LocalDateTime.parse("2026-12-11T22:15:00")))
    }

    @Test fun onceOnlySnoozeIgnoresTheNextPlan() {
        val once = series(due = "2026-12-11T20:00:00", repeat = "once")
        assertEquals(
            listOf(5, 10, 15, 30, 60),
            once.allowedSnoozeMinutes(
                ZonedDateTime.parse("2026-12-11T15:00:00Z"), emptyList(), emptySet(),
                dev.mishakov.pockethub.model.SnoozeIntervals.DEFAULTS
            )
        )
    }

    @Test fun nextManageableTargetPrefersTheEarliestPendingOccurrence() {
        val item = series(
            due = "2026-12-11T18:00:00", repeat = "hourly", hourInterval = 2,
            lastHandled = "2026-12-11T18:00:00"
        )
        val later = occurrence(
            item, LocalDateTime.parse("2026-12-11T22:00:00"), OccurrenceState.MOVED,
            effective = LocalDateTime.parse("2026-12-12T09:00:00")
        )
        val target = item.nextManageableTarget(now, listOf(later))
        assertEquals(LocalDateTime.parse("2026-12-11T20:00:00"), target?.slot)
    }
}
