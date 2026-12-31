package dev.mishakov.pockethub.data

import dev.mishakov.pockethub.model.OccurrenceState
import dev.mishakov.pockethub.model.ReminderDates
import dev.mishakov.pockethub.model.ReminderOccurrenceIdentity
import dev.mishakov.pockethub.model.ReminderRecurrence
import dev.mishakov.pockethub.model.ReminderScheduleFilter
import dev.mishakov.pockethub.model.ReminderSnoozeRules
import dev.mishakov.pockethub.model.RepeatRule
import dev.mishakov.pockethub.model.SnoozeIntervals
import dev.mishakov.pockethub.model.SurroundingOccurrences
import java.time.LocalDateTime
import java.time.ZonedDateTime
import java.util.TreeMap

internal fun moveTimeProblem(
    candidate: LocalDateTime, original: LocalDateTime, now: ZonedDateTime
): String? = when {
    candidate.toLocalDate() == now.toLocalDate() && now.toLocalTime() >= java.time.LocalTime.of(23, 59) ->
        "На сегодня больше нет допустимого времени. Выберите другую дату."
    now.zone.rules.getValidOffsets(candidate).isEmpty() -> "Такого местного времени нет. Выберите другое время."
    candidate <= now.toLocalDateTime() || !candidate.atZone(now.zone).isAfter(now) ->
        "Выберите время позже текущего."
    candidate == original -> "Выберите другой срок."
    else -> null
}

internal data class RemainingOccurrence(
    val occurrenceId: String,
    val seriesId: String,
    val originalSlot: LocalDateTime,
    val effectiveLocal: LocalDateTime,
    val planned: Boolean
)

internal data class DeliveryGroup(
    val seriesId: String,
    val effectiveLocal: LocalDateTime,
    val plannedSlot: LocalDateTime?,
    val exceptionIds: List<String>,
    val originalSlots: List<LocalDateTime>,
    val skipHasChoice: Boolean
)

/** A concrete occurrence the list screen may offer actions for. */
data class OccurrenceTarget(
    val seriesId: String,
    val slots: List<String>,
    val expectedEffective: String?,
    val title: String,
    val expectedSeries: ReminderEntity? = null,
    val expectedException: ReminderOccurrenceEntity? = null,
    val expectedEpoch: String? = null
)

@ConsistentCopyVisibility
data class OccurrencePlan internal constructor(
    val target: OccurrenceTarget,
    val series: ReminderEntity,
    val exceptions: List<ReminderOccurrenceEntity>,
    val now: ZonedDateTime,
    val selected: LocalDateTime,
    val slots: Set<LocalDateTime>
) {
    internal val remaining = series.remainingFrom(now, exceptions, selected)
    val canSkipRemaining = remaining.any { it.originalSlot !in slots }

    /** Narrow the verified coincidence snapshot without re-reading or silently
     * substituting a newer occurrence. The write still checks its original
     * series/exception snapshot, epoch, and effective time under the lock. */
    internal fun selectOriginal(slot: LocalDateTime): OccurrencePlan {
        require(slot in slots)
        return copy(target = target.copy(slots = listOf(ReminderDates.formatStorage(slot))),
            slots = setOf(slot))
    }
    fun choices(intervals: Iterable<Int>) = SnoozeIntervals.normalize(intervals).mapNotNull { minutes ->
        series.snoozeTarget(now, exceptions, slots, minutes)?.let { minutes to it }
    }.toMap()

    fun warnings(targetTime: LocalDateTime): List<String> = buildList {
        if (series.isQuietTime(targetTime)) add("Вы выбрали тихие часы.")
        val start = maxOf(minOf(selected, targetTime), now.toLocalDate().atStartOfDay())
        val end = maxOf(selected, targetTime)
        val crossed = series.nextOpen((if (selected < targetTime) start else start.minusNanos(1)).atZone(now.zone), exceptions, slots)
        if (crossed != null && crossed <= end) {
            add("Другой срок серии — " + ReminderDates.formatDisplay(ReminderDates.formatStorage(crossed)) +
                ". Оба срабатывания сохранятся.")
        }
    }
}

internal data class PlannedTarget(val slot: LocalDateTime, val effectiveLocal: LocalDateTime)

private const val MAX_STEPS = 512

private fun ReminderEntity.recurrenceRange(
    now: ZonedDateTime,
    lastHandled: LocalDateTime? = null
): SurroundingOccurrences {
    if (!isScheduled) return SurroundingOccurrences(null, null)
    val anchor = ReminderDates.parseStorage(dueLocal) ?: return SurroundingOccurrences(null, null)
    return ReminderRecurrence.around(
        anchor,
        RepeatRule.fromKey(repeat),
        hourInterval,
        now,
        repeatWeekdays,
        quietStartHour,
        quietEndHour,
        lastHandled,
        repeatDay, repeatMonth
    )
}

/** Calendar projection follows original local slots, separately from the
 * scheduler's DST-adjusted alarm instant. A gap must not consume the next
 * distinct wall-clock slot and an overlap must not create a second identity. */
private fun ReminderEntity.calendarRange(local: LocalDateTime): SurroundingOccurrences {
    if (!isScheduled) return SurroundingOccurrences(null, null)
    val anchor = ReminderDates.parseStorage(dueLocal) ?: return SurroundingOccurrences(null, null)
    return ReminderRecurrence.around(anchor, RepeatRule.fromKey(repeat), hourInterval, local,
        repeatWeekdays, quietStartHour, quietEndHour, repeatDay, repeatMonth)
}

private fun ReminderEntity.isQuietTime(time: LocalDateTime): Boolean {
    if (RepeatRule.fromKey(repeat) != RepeatRule.HOURLY) return false
    val start = quietStartHour ?: return false
    val end = quietEndHour ?: return false
    return ReminderScheduleFilter.validQuietHours(start, end) &&
        ReminderScheduleFilter.isQuiet(time.hour, start, end)
}

private fun List<ReminderOccurrenceEntity>.excludedSlots(): Set<LocalDateTime> =
    mapNotNullTo(HashSet()) { it.originalDateTime() }

/**
 * Only the most recent scheduled occurrence can be delivered: a run of missed
 * repeats produces one alert. If that occurrence is excluded, nothing older is
 * resurrected; a skipped occurrence never releases an even older one.
 */
internal fun ReminderEntity.latestUnseenScheduled(
    now: ZonedDateTime,
    exceptions: List<ReminderOccurrenceEntity>
): LocalDateTime? {
    val latest = recurrenceRange(now).latestDue ?: return null
    if (latest in exceptions.filter { it.scheduleEpoch == scheduleEpoch }.excludedSlots()) return null
    // After compaction, changing the schedule must not revive an older
    // slot whose individual terminal marker has already been discarded.
    if (repeat != "once" && latest.toLocalDate() < now.toLocalDate() && exceptions.any { row ->
            row.scheduleEpoch == scheduleEpoch && row.stateValue()?.isDeliverable == false &&
                row.originalDateTime()?.let { it >= latest && it.toLocalDate() < now.toLocalDate() } == true
        }) return null
    if (!ReminderRecurrence.isUnseen(lastHandledLocal, latest)) return null
    return latest
}

/**
 * First scheduled occurrence strictly after [now] that is neither handled nor
 * excluded by an occurrence exception.
 */
internal fun ReminderEntity.nextScheduledUnseen(
    now: ZonedDateTime,
    exceptions: List<ReminderOccurrenceEntity>,
    extraExcluded: Set<LocalDateTime> = emptySet()
): LocalDateTime? {
    val excluded = exceptions.filter { it.scheduleEpoch == scheduleEpoch }.excludedSlots() + extraExcluded
    val lastHandled = lastHandledLocal?.let(ReminderDates::parseStorage)
    var candidate = recurrenceRange(now, lastHandled).nextDue
    var steps = 0
    while (candidate != null && steps++ < MAX_STEPS) {
        if (candidate !in excluded && ReminderRecurrence.isUnseen(lastHandledLocal, candidate)) {
            return candidate
        }
        candidate = recurrenceRange(candidate.atZone(now.zone), lastHandled).nextDue
    }
    return null
}

/**
 * Due deliveries of one series, grouped by effective local time. A planned
 * occurrence and any moves/snoozes that land on the same time form one group:
 * the user sees one notification for one series at one time.
 */
internal fun ReminderEntity.deliveryGroups(
    now: ZonedDateTime,
    exceptions: List<ReminderOccurrenceEntity>
): List<DeliveryGroup> {
    if (!isScheduled) return emptyList()
    class MutableGroup(val effectiveLocal: LocalDateTime) {
        var plannedSlot: LocalDateTime? = null
        val exceptionIds = mutableListOf<String>()
        val originalSlots = mutableListOf<LocalDateTime>()
    }

    val groups = TreeMap<LocalDateTime, MutableGroup>()
    fun groupAt(slot: LocalDateTime) = groups.getOrPut(slot) { MutableGroup(slot) }

    latestUnseenScheduled(now, exceptions)?.let { slot ->
        groupAt(slot).apply {
            plannedSlot = slot
            originalSlots += slot
        }
    }

    val instant = now.toInstant()
    for (exception in exceptions) {
        if (exception.scheduleEpoch != scheduleEpoch) continue
        val state = exception.stateValue() ?: continue
        if (!state.isDeliverable || exception.deliveredLocal != null) continue
        val effective = exception.effectiveDateTime() ?: continue
        if (effective.atZone(now.zone).toInstant().isAfter(instant)) continue
        val group = groupAt(effective)
        group.exceptionIds += exception.id
        exception.originalDateTime()?.let(group.originalSlots::add)
    }

    return groups.values.map { group ->
        val targetIds = buildSet {
            group.plannedSlot?.let { add(ReminderOccurrenceIdentity.id(id, it, scheduleEpoch)) }
            addAll(group.exceptionIds)
        }
        DeliveryGroup(
            seriesId = id,
            effectiveLocal = group.effectiveLocal,
            plannedSlot = group.plannedSlot,
            exceptionIds = group.exceptionIds.distinct(),
            originalSlots = group.originalSlots.distinct().sorted(),
            skipHasChoice = remainingFrom(now, exceptions, group.effectiveLocal).any { it.occurrenceId !in targetIds }
        )
    }.sortedBy { it.effectiveLocal }
}

/**
 * Occurrences that still count as "today" for the skip choice. This includes
 * future scheduled slots, pending/delivered snoozes or moves whose effective
 * time is today, and the latest due scheduled slot. Other days are untouched.
 */
internal fun ReminderEntity.remainingToday(
    now: ZonedDateTime,
    exceptions: List<ReminderOccurrenceEntity>,
    includeDelivered: Boolean = false,
    allScheduledToday: Boolean = false
): List<RemainingOccurrence> {
    if (!isScheduled) return emptyList()
    val today = now.toLocalDate()
    val excluded = exceptions.filter { it.scheduleEpoch == scheduleEpoch }.excludedSlots()
    val seriesId = id
    val result = LinkedHashMap<String, RemainingOccurrence>()

    fun addPlanned(slot: LocalDateTime) {
        val occurrenceId = ReminderOccurrenceIdentity.id(seriesId, slot, scheduleEpoch)
        result.putIfAbsent(
            occurrenceId,
            RemainingOccurrence(occurrenceId, seriesId, slot, slot, planned = true)
        )
    }

    if (allScheduledToday && RepeatRule.fromKey(repeat) != RepeatRule.ONCE) {
        // Presentation of open tasks is independent of delivery's latestDue
        // coalescing and lastHandledLocal (a delivery marker, not completion).
        // Walk only today's schedule, respecting its anchor and quiet hours.
        var candidate = calendarRange(today.atStartOfDay().minusNanos(1)).nextDue
        var count = 0
        while (candidate != null && candidate.toLocalDate() == today && count++ < 24) {
            if (candidate !in excluded) addPlanned(candidate)
            candidate = calendarRange(candidate).nextDue
        }
    } else {
        recurrenceRange(now).latestDue?.let { latest ->
            if (latest.toLocalDate() == today && latest !in excluded &&
                ReminderRecurrence.isUnseen(lastHandledLocal, latest)
            ) addPlanned(latest)
        }

        var next = nextScheduledUnseen(now, exceptions)
        var steps = 0
        while (next != null && next.toLocalDate() == today && steps++ < 24) {
            addPlanned(next)
            next = nextScheduledUnseen(next.atZone(now.zone), exceptions)
        }
    }

    for (exception in exceptions) {
        if (exception.scheduleEpoch != scheduleEpoch) continue
        val state = exception.stateValue() ?: continue
        if (!state.isDeliverable) continue
        if (!includeDelivered && exception.deliveredLocal != null) continue
        val effective = exception.effectiveDateTime() ?: continue
        if (effective.toLocalDate() != today) continue
        val original = exception.originalDateTime() ?: continue
        result.putIfAbsent(
            exception.id,
            RemainingOccurrence(exception.id, seriesId, original, effective, planned = false)
        )
    }
    return result.values.toList()
}

/** Open tasks use the effective day. Only explicit exceptions and one-offs carry over. */
internal fun ReminderEntity.openForDay(
    now: ZonedDateTime,
    exceptions: List<ReminderOccurrenceEntity>,
    day: java.time.LocalDate = now.toLocalDate(),
    carry: Boolean = true
): List<RemainingOccurrence> {
    if (!isScheduled || !explicitlyActive || hasClosedSlot(exceptions)) return emptyList()
    val result = mutableListOf<RemainingOccurrence>()
    fun matches(time: LocalDateTime) = time.toLocalDate() == day || (carry && time.toLocalDate() < day)
    if (repeat == "once") {
        val slot = ReminderDates.parseStorage(dueLocal)
        if (slot != null && matches(slot) && slot !in exceptions.filter { it.scheduleEpoch == scheduleEpoch }.excludedSlots()) {
            result += RemainingOccurrence(ReminderOccurrenceIdentity.id(id, slot, scheduleEpoch), id, slot, slot, true)
        }
    } else if (day >= now.toLocalDate()) {
        result += remainingToday(day.atStartOfDay(now.zone), exceptions, true, true).filter { it.planned }
    }
    for (row in exceptions) {
        if (row.scheduleEpoch != scheduleEpoch || row.stateValue()?.isDeliverable != true || row.seriesId != id || row.occurrenceIssue() != null) continue
        val time = row.effectiveDateTime() ?: continue
        val slot = row.originalDateTime() ?: continue
        if (matches(time)) result += RemainingOccurrence(row.id, id, slot, time, false)
    }
    return result.sortedWith(compareBy({ it.effectiveLocal }, { it.originalSlot }))
}

internal fun ReminderEntity.remainingFrom(
    now: ZonedDateTime, exceptions: List<ReminderOccurrenceEntity>, selected: LocalDateTime
) = if (repeat == "once") emptyList() else
    openForDay(now, exceptions, selected.toLocalDate(), carry = false).filter { it.effectiveLocal >= selected }

private fun ReminderEntity.nextOpen(
    after: ZonedDateTime,
    exceptions: List<ReminderOccurrenceEntity>,
    targetSlots: Set<LocalDateTime>
): LocalDateTime? {
    if (repeat == "once") return null
    val excluded = exceptions.filter { it.scheduleEpoch == scheduleEpoch }.excludedSlots() + targetSlots
    var scheduled = recurrenceRange(after).nextDue
    var steps = 0
    while (scheduled != null && scheduled in excluded && steps++ < excluded.size) {
        scheduled = recurrenceRange(scheduled.atZone(after.zone)).nextDue
    }
    val explicit = exceptions.asSequence()
        .filter { it.scheduleEpoch == scheduleEpoch && it.stateValue()?.isDeliverable == true && it.originalDateTime() !in targetSlots }
        .mapNotNull { it.effectiveDateTime() }.filter { it > after.toLocalDateTime() }.minOrNull()
    return listOfNotNull(scheduled, explicit).minOrNull()
}

internal fun ReminderEntity.allowedSnoozeMinutes(
    now: ZonedDateTime,
    exceptions: List<ReminderOccurrenceEntity>,
    targetSlots: Set<LocalDateTime>,
    intervals: Iterable<Int>
): List<Int> = SnoozeIntervals.normalize(intervals).filter {
    snoozeTarget(now, exceptions, targetSlots, it) != null
}

internal fun ReminderEntity.snoozeTarget(
    now: ZonedDateTime,
    exceptions: List<ReminderOccurrenceEntity>,
    targetSlots: Set<LocalDateTime>,
    minutes: Int
): LocalDateTime? {
    if (!isScheduled) return null
    val effective = if (targetSlots.isEmpty()) now.toLocalDateTime() else targetSlots.map { slot ->
        exceptions.firstOrNull { it.scheduleEpoch == scheduleEpoch && it.originalDateTime() == slot }?.effectiveDateTime() ?: slot
    }.distinct().singleOrNull() ?: return null
    val base = maxOf(now.toLocalDateTime(), effective).withSecond(0).withNano(0)
    val next = nextOpen(base.atZone(now.zone), exceptions, targetSlots)
    return ReminderSnoozeRules.snoozeTime(base, minutes, base.toLocalDate().plusDays(1).atStartOfDay(), next) {
        isQuietTime(it)
    }?.takeIf { now.zone.rules.getValidOffsets(it).isNotEmpty() }
}

/** True when [slot] belongs to the current series schedule. */
internal fun ReminderEntity.isScheduledSlot(slot: LocalDateTime): Boolean {
    if (!isScheduled) return false
    val anchor = ReminderDates.parseStorage(dueLocal) ?: return false
    if (slot.isBefore(anchor)) return false
    val range = ReminderRecurrence.around(
        anchor,
        RepeatRule.fromKey(repeat),
        hourInterval,
        slot.minusNanos(1),
        repeatWeekdays,
        quietStartHour,
        quietEndHour,
        repeatDay, repeatMonth
    )
    return range.nextDue == slot
}

// Delivery suppresses another notification, but does not finish the task.
// The home agenda and series menu must keep the same actionable slot.
internal fun ReminderEntity.openHandledToday(
    now: ZonedDateTime, exceptions: List<ReminderOccurrenceEntity>
): LocalDateTime? = lastHandledLocal?.takeIf { isScheduled }?.let(ReminderDates::parseStorage)?.takeIf { slot ->
    slot.toLocalDate() == now.toLocalDate() && !slot.atZone(now.zone).isAfter(now) &&
        exceptions.none { it.scheduleEpoch == scheduleEpoch && it.originalDateTime() == slot }
}

internal fun ReminderEntity.nextManageableTarget(
    now: ZonedDateTime,
    exceptions: List<ReminderOccurrenceEntity>
): PlannedTarget? {
    if (!isScheduled) return null
    val candidates = mutableListOf<PlannedTarget>()
    openHandledToday(now, exceptions)?.let { candidates += PlannedTarget(it, it) }
    exceptions.forEach { row ->
        if (row.scheduleEpoch != scheduleEpoch || row.stateValue()?.isDeliverable != true) return@forEach
        val original = row.originalDateTime() ?: return@forEach
        val effective = row.effectiveDateTime() ?: return@forEach
        if (row.deliveredLocal != null && effective.toLocalDate() != now.toLocalDate()) return@forEach
        candidates += PlannedTarget(original, effective)
    }
    latestUnseenScheduled(now, exceptions)?.let { candidates += PlannedTarget(it, it) }
    nextScheduledUnseen(now, exceptions)?.let { candidates += PlannedTarget(it, it) }
    return candidates.minWithOrNull(compareBy(
        { it.effectiveLocal.atZone(now.zone).toInstant() }, { it.slot }
    ))
}

/** One calculation per row, shared by sorting, labels and the list action target. */
internal data class ReminderListEntry(
    val item: ReminderEntity,
    val shownTime: LocalDateTime?,
    val exception: ReminderOccurrenceEntity?,
    val attentionTime: LocalDateTime? = shownTime,
    val completed: Boolean = false
)

internal fun reminderListEntries(
    rows: List<ReminderEntity>,
    bySeries: Map<String, List<ReminderOccurrenceEntity>>,
    now: ZonedDateTime
): List<ReminderListEntry> = rows.filter { it.isScheduled }.map { item ->
    val exceptions = bySeries[item.id].orEmpty().filter { it.scheduleEpoch == item.scheduleEpoch }
    val target = if (item.active) item.nextManageableTarget(now, exceptions) else null
    val time = if (item.active) target?.effectiveLocal else ReminderDates.parseStorage(item.dueLocal)
    val exception = target?.let { next ->
        exceptions.firstOrNull { it.originalDateTime() == next.slot }
    }
    // Sorting also accounts for delivered one-off reminders.
    val once = RepeatRule.fromKey(item.repeat) == RepeatRule.ONCE
    val completed = item.hasClosedSlot(exceptions)
    val attention = if (!item.explicitlyActive || completed) null else buildList {
        target?.effectiveLocal?.let(::add)
        val handled = item.lastHandledLocal?.let(ReminderDates::parseStorage)
        if (handled != null && (once || handled.toLocalDate() == now.toLocalDate()) &&
            exceptions.none { it.originalDateTime() == handled }) add(handled)
        // Delivered explicit occurrences may still be incomplete; skips and
        // completed occurrences are never attention candidates.
        exceptions.forEach { row ->
            val effective = row.effectiveDateTime()
            if (row.stateValue()?.isDeliverable == true && effective != null &&
                (once || effective.toLocalDate() == now.toLocalDate())) add(effective)
        }
    }.minByOrNull { it.atZone(now.zone).toInstant() }
    ReminderListEntry(item, time, exception, attention, completed)
}.sortedWith(compareBy<ReminderListEntry>(
    { when { it.completed -> 2; it.attentionTime != null -> 0; else -> 1 } },
    { (it.attentionTime ?: it.shownTime)?.atZone(now.zone)?.toInstant() ?: java.time.Instant.MAX },
    { it.item.title.lowercase() },
    { it.item.id }
))
