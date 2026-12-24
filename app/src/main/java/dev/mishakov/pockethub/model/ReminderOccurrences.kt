package dev.mishakov.pockethub.model

import java.security.MessageDigest
import java.time.Duration
import java.time.LocalDateTime

/**
 * A user action applied to one concrete occurrence without changing the series.
 * Skipped occurrences keep their original slot and have no delivery time.
 */
enum class OccurrenceState(val key: String) {
    SNOOZED("snoozed"),
    MOVED("moved"),
    SKIPPED("skipped"),
    COMPLETED("completed");

    val isDeliverable: Boolean get() = this == SNOOZED || this == MOVED

    companion object {
        fun fromKey(key: String): OccurrenceState? = entries.firstOrNull { it.key == key }
    }
}

/**
 * Stable identity of a series occurrence. The same series and original slot
 * produce the same id on every device, before and after an exception row exists.
 */
object ReminderOccurrenceIdentity {
    private const val HEX = "0123456789abcdef"

    @JvmOverloads
    fun id(seriesId: String, slot: LocalDateTime, epoch: String? = null): String {
        val source = if (epoch != null) "inbox-occurrence-v1\n$seriesId\n$epoch\n${ReminderDates.formatStorage(slot)}" else seriesId.length.toString() + ":" + seriesId + ":" + ReminderDates.formatStorage(slot)
        val hash = MessageDigest.getInstance("SHA-256").digest(source.toByteArray(Charsets.UTF_8))
        return buildString(4 + hash.size * 2) {
            append("occ-")
            hash.forEach { value ->
                append(HEX[(value.toInt() shr 4) and 0x0f])
                append(HEX[value.toInt() and 0x0f])
            }
        }
    }
}

/** Device-local snooze intervals. The same list is intentionally not synchronized. */
object SnoozeIntervals {
    val DEFAULTS = listOf(5, 10, 15, 30, 60)
    const val MIN_MINUTES = 1
    const val MAX_MINUTES = 24 * 60

    fun isAcceptable(minutes: Int): Boolean = minutes in MIN_MINUTES..MAX_MINUTES

    fun normalize(values: Iterable<Int>): List<Int> =
        values.filter(::isAcceptable).distinct().sorted()
}

/**
 * Fixed snooze rules from the agreed contract: a snoozed delivery must keep at
 * least 30 minutes before the next planned occurrence, stay inside the current
 * calendar day, and leave quiet hours by shifting whole hours (AppShelf semantics).
 */
object ReminderSnoozeRules {
    const val MINUTES_BEFORE_NEXT_OCCURRENCE = 30L
    const val MINUTES_BEFORE_DAY_END = 30L
    private const val MAX_QUIET_SHIFT_HOURS = 24

    fun snoozeTime(
        now: LocalDateTime,
        minutes: Int,
        endOfDay: LocalDateTime,
        nextPlanned: LocalDateTime?,
        isQuiet: (LocalDateTime) -> Boolean
    ): LocalDateTime? {
        if (!SnoozeIntervals.isAcceptable(minutes)) return null
        // Less than 30 minutes left today: snoozing is unavailable for every type.
        if (now.plusMinutes(MINUTES_BEFORE_DAY_END).isAfter(endOfDay)) return null
        var candidate = now.plusMinutes(minutes.toLong()).withSecond(0).withNano(0)
        if (!candidate.isAfter(now)) return null
        if (candidate.toLocalDate() != now.toLocalDate()) return null
        var shifted = 0
        while (shifted++ < MAX_QUIET_SHIFT_HOURS && isQuiet(candidate)) {
            candidate = candidate.plusHours(1)
            if (candidate.toLocalDate() != now.toLocalDate()) return null
        }
        if (isQuiet(candidate) || candidate.toLocalDate() != now.toLocalDate()) return null
        if (nextPlanned != null &&
            Duration.between(candidate, nextPlanned).toMinutes() < MINUTES_BEFORE_NEXT_OCCURRENCE
        ) return null
        return candidate
    }
}
