package dev.mishakov.pockethub.notifications

import java.time.LocalDateTime

/**
 * One notification worth of due occurrences for a single series at one
 * effective time. A planned slot and any moved/snoozed occurrences that land on
 * the same time are merged; different series are never merged.
 */
data class ReminderDelivery(
    val effectiveLocal: LocalDateTime,
    val originalSlots: List<LocalDateTime>,
    val plannedSlot: LocalDateTime?,
    val exceptionIds: List<String>,
    val skipHasChoice: Boolean,
    val snoozeIntervals: List<Int> = emptyList(),
    val source: String = "unspecified"
)
