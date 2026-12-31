package dev.mishakov.pockethub.data

import androidx.room.withTransaction
import dev.mishakov.pockethub.model.OccurrenceState
import dev.mishakov.pockethub.model.ReminderDates
import dev.mishakov.pockethub.model.ReminderOccurrenceIdentity
import dev.mishakov.pockethub.model.SnoozeIntervals
import dev.mishakov.pockethub.sync.ReminderOccurrenceCodec
import dev.mishakov.pockethub.sync.ReminderSyncCollections
import dev.mishakov.pockethub.sync.SyncJournal
import java.time.Clock
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZonedDateTime
import kotlinx.coroutines.sync.withLock

data class OccurrenceActionResult(
    val applied: Boolean,
    /** The notification action no longer refers to the current occurrence state. */
    val stale: Boolean = false,
    val message: String? = null
) {
    companion object {
        val Applied = OccurrenceActionResult(applied = true)
        fun rejected(message: String) = OccurrenceActionResult(applied = false, message = message)
        fun stale() = OccurrenceActionResult(
            applied = false,
            stale = true,
            message = "Срабатывание уже изменилось. Обновите список."
        )
    }
}

/**
 * Applies explicit user actions to single occurrences without touching the
 * series schedule. Every action and its sync journal entry are committed in
 * one Room transaction. Delivery markers stay device-local.
 */
class ReminderOccurrenceRepository private constructor(
    private val database: ReminderDatabase?,
    private val reminders: ReminderDao,
    private val occurrences: ReminderOccurrenceDao,
    private val journal: SyncJournal?,
    private val clock: Clock
) {
    constructor(database: ReminderDatabase, clock: Clock = Clock.systemUTC()) : this(
        database, database.reminderDao(), database.occurrenceDao(), SyncJournal(database), clock
    )

    constructor(
        reminders: ReminderDao,
        occurrences: ReminderOccurrenceDao,
        clock: Clock = Clock.systemUTC()
    ) : this(null, reminders, occurrences, null, clock)

    private data class ResolvedTarget(
        val slot: LocalDateTime,
        val row: ReminderOccurrenceEntity?
    )

    private fun now(): ZonedDateTime = clock.instant().atZone(ZoneId.systemDefault())

    private fun parsedSlots(slots: List<String>): List<LocalDateTime>? {
        if (slots.isEmpty()) return null
        val parsed = slots.map { ReminderDates.parseStorage(it) ?: return null }
        return parsed.distinct()
    }

    private suspend fun resolveTargets(
        series: ReminderEntity,
        slots: List<String>,
        expectedEffective: String?
    ): List<ResolvedTarget>? {
        if (!series.isScheduled || !series.explicitlyActive || database?.syncDao()?.hasReminderConflict(series.id) == true) return null
        val expected = if (expectedEffective == null) null
        else ReminderDates.parseStorage(expectedEffective) ?: return null
        val parsed = parsedSlots(slots) ?: return null
        val result = mutableListOf<ResolvedTarget>()
        val today = now().toLocalDate()
        for (slot in parsed) {
            val occurrenceId = ReminderOccurrenceIdentity.id(series.id, slot, series.scheduleEpoch)
            val row = occurrences.getById(occurrenceId)
            if (row != null) {
                if (row.seriesId != series.id || row.scheduleEpoch != series.scheduleEpoch || row.occurrenceIssue() != null) return null
                val state = row.stateValue() ?: return null
                if (!state.isDeliverable) return null
                if (expected != null && row.effectiveDateTime() != expected) return null
            } else {
                if (expected != null && expected != slot) return null
                if (!series.isScheduledSlot(slot)) return null
                // An absent older slot may already have been compacted.
                if (series.repeat != "once" && slot.toLocalDate() < today &&
                    occurrences.closedThrough(series.id, ReminderDates.formatStorage(slot), today.toString(), series.scheduleEpoch)
                ) return null
            }
            result += ResolvedTarget(slot, row)
        }
        if (result.map { it.row?.effectiveDateTime() ?: it.slot }.distinct().size != 1) return null
        return result
    }

    private suspend fun persist(
        rows: List<ReminderOccurrenceEntity>,
        closeOnce: Pair<String, String>? = null,
        reopenOnce: String? = null
    ) {
        if (rows.isEmpty() && closeOnce == null && reopenOnce == null) return
        val db = database
        val journal = journal
        val changed = ReminderDates.formatStorage(now().toLocalDateTime())
        if (db != null && journal != null) {
            db.withTransaction {
                val localOnly = mutableMapOf<String, Boolean>()
                for (seriesId in rows.map { it.seriesId }.distinct()) {
                    localOnly[seriesId] = reminders.getById(seriesId)?.syncLocalOnly == true
                }
                rows.forEach { row ->
                    val base = journal.localBase(ReminderSyncCollections.OCCURRENCES, row.id)
                    val prepared = row.copy(
                        baseCounter = base?.counter,
                        baseDevice = base?.deviceId,
                        changedLocal = changed,
                        localAudit = null
                    )
                    // A series kept only on this device must not enqueue actions.
                    if (localOnly[row.seriesId] == true) {
                        occurrences.save(prepared)
                    } else {
                        journal.recordLocal(ReminderSyncCollections.OCCURRENCES, row.id) {
                            occurrences.save(prepared)
                            ReminderOccurrenceCodec.encode(prepared)
                        }
                    }
                }
                closeOnce?.let { (id, slot) -> reminders.closeOnce(id, slot) }
                reopenOnce?.let { reminders.reopenOnce(it) }
            }
        } else {
            rows.forEach { row ->
                occurrences.save(row.copy(
                    changedLocal = changed,
                    localAudit = null
                ))
            }
            closeOnce?.let { (id, slot) -> reminders.closeOnce(id, slot) }
            reopenOnce?.let { reminders.reopenOnce(it) }
        }
    }

    /** Caller holds mutationLock and the series transaction. Preserve future explicit deadlines. */
    internal suspend fun closeExpiredOnEnable(series: ReminderEntity) {
        if (!series.isScheduled || series.repeat == "once") return
        val now = now()
        val rows = occurrences.getForSeries(series.id)
        val expired = series.copy(explicitlyActive = true).openForDay(now, rows).filter {
            it.effectiveLocal <= now.toLocalDateTime()
        }
        persist(expired.map {
            ReminderOccurrenceEntity(it.occurrenceId, series.id, ReminderDates.formatStorage(it.originalSlot),
                OccurrenceState.SKIPPED.key)
        })
        series.latestUnseenScheduled(now, rows)?.let {
            reminders.markHandled(series.id, requireNotNull(series.dueLocal), ReminderDates.formatStorage(it))
        }
    }

    suspend fun pending(seriesId: String): List<ReminderOccurrenceEntity> =
        ReminderRepository.mutationLock.withLock { occurrences.getForSeries(seriesId) }

    fun observeCurrent(day: java.time.LocalDate = now().toLocalDate()) = occurrences.observeCurrent(day.toString())

    internal suspend fun plan(target: OccurrenceTarget): OccurrencePlan? = ReminderRepository.mutationLock.withLock {
        val series = reminders.getById(target.seriesId) ?: return@withLock null
        val targets = resolveTargets(series, target.slots, target.expectedEffective) ?: return@withLock null
        if (series.scheduleEpoch != (target.expectedSeries?.scheduleEpoch ?: target.expectedEpoch)) return@withLock null
        if (target.expectedSeries != null &&
            (target.expectedSeries != series || targets.singleOrNull()?.row != target.expectedException)) return@withLock null
        val time = targets.first().let { it.row?.effectiveDateTime() ?: it.slot }
        // A menu held over midnight must not recreate an ordinary past repeat.
        if (series.repeat != "once" && time.toLocalDate() < now().toLocalDate() &&
            targets.any { it.row == null }) return@withLock null
        OccurrencePlan(target, series, occurrences.getForSeries(series.id), now(), time, targets.mapTo(hashSetOf()) { it.slot })
    }

    private suspend fun unchanged(series: ReminderEntity, expected: OccurrencePlan?): Boolean =
        expected == null || (expected.series == series && expected.exceptions == occurrences.getForSeries(series.id) &&
            expected.now.zone == now().zone &&
            (series.repeat == "once" || expected.selected.toLocalDate() >= now().toLocalDate() ||
                expected.slots.all { slot -> expected.exceptions.any { it.originalDateTime() == slot } }))


    /** Allowed configured intervals, ordered and filtered by the fixed contract. */
    suspend fun allowedSnoozeMinutes(
        seriesId: String,
        slots: List<String>,
        intervals: Iterable<Int>,
        expectedEffective: String? = null
    ): List<Int> = ReminderRepository.mutationLock.withLock {
        val series = reminders.getById(seriesId) ?: return@withLock emptyList()
        val targets = resolveTargets(series, slots, expectedEffective) ?: return@withLock emptyList()
        val now = now()
        val exceptions = occurrences.getForSeries(seriesId).filter { it.scheduleEpoch == series.scheduleEpoch }
        series.allowedSnoozeMinutes(now, exceptions, targets.mapTo(HashSet()) { it.slot }, intervals)
    }

    /** True when another occurrence of this series still counts as today. */
    suspend fun hasOtherRemainingToday(
        seriesId: String,
        slots: List<String>,
        expectedEffective: String?,
        allScheduledToday: Boolean = false
    ): Boolean = ReminderRepository.mutationLock.withLock {
        val series = reminders.getById(seriesId) ?: return@withLock false
        val targets = resolveTargets(series, slots, expectedEffective) ?: return@withLock false
        val exceptions = occurrences.getForSeries(seriesId)
        val selected = targets.first().let { it.row?.effectiveDateTime() ?: it.slot }
        series.remainingFrom(now(), exceptions, selected).any { item -> targets.none { it.slot == item.originalSlot } }
    }

    /** Next occurrence the list should offer for snooze, move or skip. */
    suspend fun nextTarget(seriesId: String): OccurrenceTarget? =
        ReminderRepository.mutationLock.withLock {
            val series = reminders.getById(seriesId) ?: return@withLock null
            if (!series.isScheduled || !series.explicitlyActive) return@withLock null
            val target = series.nextManageableTarget(
                now(), occurrences.getForSeries(seriesId)
            ) ?: return@withLock null
            OccurrenceTarget(
                seriesId = series.id,
                slots = listOf(ReminderDates.formatStorage(target.slot)),
                expectedEffective = ReminderDates.formatStorage(target.effectiveLocal),
                title = series.title, expectedSeries = series,
                expectedException = occurrences.getById(ReminderOccurrenceIdentity.id(series.id, target.slot, series.scheduleEpoch))
            )
        }

    suspend fun snooze(
        seriesId: String,
        slots: List<String>,
        expectedEffective: String?,
        minutes: Int,
        expected: OccurrencePlan? = null,
        preview: LocalDateTime? = null
    ): OccurrenceActionResult = ReminderRepository.mutationLock.withLock {
        if (slots.size != 1) return@withLock OccurrenceActionResult.stale()
        if (!SnoozeIntervals.isAcceptable(minutes)) {
            return@withLock OccurrenceActionResult.rejected("Недопустимый интервал откладывания.")
        }
        val series = reminders.getById(seriesId) ?: return@withLock OccurrenceActionResult.stale()
        if (database != null && !dev.mishakov.pockethub.sync.reminderMutationAllowed(database))
            return@withLock OccurrenceActionResult.rejected("Завершите обновление устройств и синхронизацию.")
        if (series.scheduleEpoch != null && expected == null) return@withLock OccurrenceActionResult.stale()
        if (!unchanged(series, expected)) return@withLock OccurrenceActionResult.stale()
        if (database?.syncDao()?.hasReminderConflict(seriesId) == true) {
            return@withLock OccurrenceActionResult.rejected(CONFLICT_PROTECTION)
        }
        val targets = resolveTargets(series, slots, expectedEffective)
            ?: return@withLock OccurrenceActionResult.stale()
        val now = now()
        val exceptions = occurrences.getForSeries(seriesId)
        val targetSlots = targets.mapTo(HashSet()) { it.slot }
        val next = series.snoozeTarget(now, exceptions, targetSlots, minutes)
            ?: return@withLock OccurrenceActionResult.rejected(
                "Этот интервал сейчас недоступен: до следующего срабатывания или до конца дня осталось меньше 30 минут."
            )
        if (preview != null && preview != next) return@withLock OccurrenceActionResult.stale()
        val effective = ReminderDates.formatStorage(next)
        val rows = targets.map { target ->
            val existing = target.row
            if (existing == null) {
                ReminderOccurrenceEntity(
                    id = ReminderOccurrenceIdentity.id(series.id, target.slot, series.scheduleEpoch),
                    seriesId = series.id,
                    scheduleEpoch = series.scheduleEpoch,
                    originalSlot = ReminderDates.formatStorage(target.slot),
                    state = OccurrenceState.SNOOZED.key,
                    effectiveLocal = effective
                )
            } else {
                existing.copy(
                    state = OccurrenceState.SNOOZED.key,
                    effectiveLocal = effective,
                    // Repeated snooze to the same minute must not replay delivery.
                    deliveredLocal = existing.deliveredLocal.takeIf { existing.effectiveLocal == effective }
                )
            }
        }
        persist(rows, reopenOnce = series.id.takeIf { series.repeat == "once" })
        OccurrenceActionResult.Applied
    }

    suspend fun move(
        seriesId: String,
        slots: List<String>,
        expectedEffective: String?,
        targetLocal: LocalDateTime,
        expected: OccurrencePlan? = null,
        confirmed: Boolean = false
    ): OccurrenceActionResult = ReminderRepository.mutationLock.withLock {
        if (slots.size != 1) return@withLock OccurrenceActionResult.stale()
        val series = reminders.getById(seriesId) ?: return@withLock OccurrenceActionResult.stale()
        if (database != null && !dev.mishakov.pockethub.sync.reminderMutationAllowed(database))
            return@withLock OccurrenceActionResult.rejected("Завершите обновление устройств и синхронизацию.")
        if (series.scheduleEpoch != null && expected == null) return@withLock OccurrenceActionResult.stale()
        if (!unchanged(series, expected)) return@withLock OccurrenceActionResult.stale()
        if (database?.syncDao()?.hasReminderConflict(seriesId) == true) {
            return@withLock OccurrenceActionResult.rejected(CONFLICT_PROTECTION)
        }
        val targets = resolveTargets(series, slots, expectedEffective)
            ?: return@withLock OccurrenceActionResult.stale()
        val now = now()
        val selected = targets.first().let { it.row?.effectiveDateTime() ?: it.slot }
        moveTimeProblem(targetLocal, selected, now)?.let { return@withLock OccurrenceActionResult.rejected(it) }
        val plan = OccurrencePlan(OccurrenceTarget(seriesId, slots, expectedEffective, series.title),
            series, occurrences.getForSeries(series.id), now, selected, targets.mapTo(hashSetOf()) { it.slot })
        val warnings = plan.warnings(targetLocal)
        if (warnings.isNotEmpty() && (!confirmed || expected == null || warnings != expected.warnings(targetLocal))) {
            return@withLock OccurrenceActionResult.rejected(warnings.joinToString(" "))
        }
        val effective = ReminderDates.formatStorage(targetLocal)
        val rows = targets.map { target ->
            val existing = target.row
            if (existing == null) {
                ReminderOccurrenceEntity(
                    id = ReminderOccurrenceIdentity.id(series.id, target.slot, series.scheduleEpoch),
                    seriesId = series.id,
                    scheduleEpoch = series.scheduleEpoch,
                    originalSlot = ReminderDates.formatStorage(target.slot),
                    state = OccurrenceState.MOVED.key,
                    effectiveLocal = effective
                )
            } else {
                existing.copy(
                    state = OccurrenceState.MOVED.key,
                    effectiveLocal = effective,
                    deliveredLocal = existing.deliveredLocal.takeIf { existing.effectiveLocal == effective }
                )
            }
        }
        persist(rows, reopenOnce = series.id.takeIf { series.repeat == "once" })
        OccurrenceActionResult.Applied
    }

    suspend fun complete(
        seriesId: String,
        slots: List<String>,
        expectedEffective: String,
        expected: OccurrencePlan? = null, expectedEpoch: String? = null
    ): OccurrenceActionResult = ReminderRepository.mutationLock.withLock {
        if (slots.size != 1) return@withLock OccurrenceActionResult.stale()
        val series = reminders.getById(seriesId) ?: return@withLock OccurrenceActionResult.stale()
        if (series.scheduleEpoch != (expected?.series?.scheduleEpoch ?: expectedEpoch)) return@withLock OccurrenceActionResult.stale()
        if (database != null && !dev.mishakov.pockethub.sync.reminderMutationAllowed(database))
            return@withLock OccurrenceActionResult.rejected("Завершите обновление устройств и синхронизацию.")
        if (series.scheduleEpoch != null && expected == null) return@withLock OccurrenceActionResult.stale()
        if (!unchanged(series, expected)) return@withLock OccurrenceActionResult.stale()
        if (database?.syncDao()?.hasReminderConflict(seriesId) == true) {
            return@withLock OccurrenceActionResult.rejected(CONFLICT_PROTECTION)
        }
        val targets = resolveTargets(series, slots, expectedEffective)
            ?: return@withLock OccurrenceActionResult.stale()
        val rows = targets.map {
            ReminderOccurrenceEntity(
                ReminderOccurrenceIdentity.id(seriesId, it.slot, series.scheduleEpoch), seriesId,
                ReminderDates.formatStorage(it.slot), OccurrenceState.COMPLETED.key,
                effectiveLocal = expectedEffective, scheduleEpoch = series.scheduleEpoch
            )
        }
        persist(rows, closeOnce = closeOnce(series, rows))
        OccurrenceActionResult.Applied
    }

    suspend fun skip(
        seriesId: String,
        slots: List<String>,
        expectedEffective: String?,
        expected: OccurrencePlan? = null, expectedEpoch: String? = null
    ): OccurrenceActionResult = ReminderRepository.mutationLock.withLock {
        if (slots.size != 1) return@withLock OccurrenceActionResult.stale()
        val series = reminders.getById(seriesId) ?: return@withLock OccurrenceActionResult.stale()
        if (series.scheduleEpoch != (expected?.series?.scheduleEpoch ?: expectedEpoch)) return@withLock OccurrenceActionResult.stale()
        if (database != null && !dev.mishakov.pockethub.sync.reminderMutationAllowed(database))
            return@withLock OccurrenceActionResult.rejected("Завершите обновление устройств и синхронизацию.")
        if (series.scheduleEpoch != null && expected == null && expectedEpoch != series.scheduleEpoch) return@withLock OccurrenceActionResult.stale()
        if (!unchanged(series, expected)) return@withLock OccurrenceActionResult.stale()
        if (database?.syncDao()?.hasReminderConflict(seriesId) == true) {
            return@withLock OccurrenceActionResult.rejected(CONFLICT_PROTECTION)
        }
        val targets = resolveTargets(series, slots, expectedEffective)
            ?: return@withLock OccurrenceActionResult.stale()
        val rows = targets.map { target ->
            (target.row ?: ReminderOccurrenceEntity(
                id = ReminderOccurrenceIdentity.id(series.id, target.slot, series.scheduleEpoch),
                seriesId = series.id,
                scheduleEpoch = series.scheduleEpoch,
                originalSlot = ReminderDates.formatStorage(target.slot),
                state = OccurrenceState.SKIPPED.key
            )).copy(
                state = OccurrenceState.SKIPPED.key,
                effectiveLocal = null,
                deliveredLocal = null
            )
        }
        persist(rows, closeOnce = closeOnce(series, rows))
        OccurrenceActionResult.Applied
    }

    /**
     * Skips from the selected effective time to the end of its day, including previously
     * snoozed or moved ones that land today. Other series, future days and the
     * series schedule are untouched.
     */
    suspend fun skipRemainingToday(
        seriesId: String,
        slots: List<String>,
        expectedEffective: String?,
        allScheduledToday: Boolean = false,
        expected: OccurrencePlan? = null, expectedEpoch: String? = null
    ): OccurrenceActionResult = ReminderRepository.mutationLock.withLock {
        val series = reminders.getById(seriesId) ?: return@withLock OccurrenceActionResult.stale()
        if (series.scheduleEpoch != (expected?.series?.scheduleEpoch ?: expectedEpoch)) return@withLock OccurrenceActionResult.stale()
        if (database != null && !dev.mishakov.pockethub.sync.reminderMutationAllowed(database))
            return@withLock OccurrenceActionResult.rejected("Завершите обновление устройств и синхронизацию.")
        if (series.scheduleEpoch != null && expected == null) return@withLock OccurrenceActionResult.stale()
        if (!unchanged(series, expected)) return@withLock OccurrenceActionResult.stale()
        if (database?.syncDao()?.hasReminderConflict(seriesId) == true) {
            return@withLock OccurrenceActionResult.rejected(CONFLICT_PROTECTION)
        }
        val targets = resolveTargets(series, slots, expectedEffective)
            ?: return@withLock OccurrenceActionResult.stale()
        val now = now()
        val exceptions = occurrences.getForSeries(seriesId)
        val selected = targets.first().let { it.row?.effectiveDateTime() ?: it.slot }
        val remaining = series.remainingFrom(now, exceptions, selected)
        if (remaining.none { item -> targets.none { it.slot == item.originalSlot } } ||
            expected != null && expected.remaining != remaining) return@withLock OccurrenceActionResult.stale()
        val rows = LinkedHashMap<String, ReminderOccurrenceEntity>()

        fun addSkipped(slot: LocalDateTime, existing: ReminderOccurrenceEntity?) {
            val id = ReminderOccurrenceIdentity.id(series.id, slot, series.scheduleEpoch)
            rows[id] = (existing ?: ReminderOccurrenceEntity(
                id = id,
                seriesId = series.id,
                scheduleEpoch = series.scheduleEpoch,
                originalSlot = ReminderDates.formatStorage(slot),
                state = OccurrenceState.SKIPPED.key
            )).copy(
                state = OccurrenceState.SKIPPED.key,
                effectiveLocal = null,
                deliveredLocal = null
            )
        }

        remaining.forEach { item ->
            if (item.planned) {
                addSkipped(item.originalSlot, null)
            } else {
                addSkipped(item.originalSlot, occurrences.getById(item.occurrenceId))
            }
        }
        targets.forEach { target ->
            addSkipped(target.slot, target.row)
        }
        val ordered = rows.values.toList()
        persist(ordered, closeOnce = closeOnce(series, ordered))
        OccurrenceActionResult.Applied
    }

    private fun closeOnce(
        series: ReminderEntity,
        rows: List<ReminderOccurrenceEntity>
    ): Pair<String, String>? {
        if (series.repeat != "once") return null
        val slot = rows.minOfOrNull { it.originalSlot } ?: return null
        return series.id to slot
    }
}
