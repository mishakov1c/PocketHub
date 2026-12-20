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
            message = "Это срабатывание уже изменено или закрыто."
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
    ) {
        // An explicit move can legitimately bring a future slot forward.
        // Repeated snoozes must wait for its current time, not its original date.
        fun isDue(now: ZonedDateTime): Boolean {
            val time = if (row == null) slot else row.effectiveDateTime() ?: return false
            return !time.atZone(now.zone).isAfter(now)
        }
    }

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
        if (!series.explicitlyActive) return null
        val expected = if (expectedEffective == null) null
        else ReminderDates.parseStorage(expectedEffective) ?: return null
        val parsed = parsedSlots(slots) ?: return null
        val result = mutableListOf<ResolvedTarget>()
        for (slot in parsed) {
            val occurrenceId = ReminderOccurrenceIdentity.id(series.id, slot)
            val row = occurrences.getById(occurrenceId)
            if (row != null) {
                if (row.seriesId != series.id || row.occurrenceIssue() != null) return null
                val state = row.stateValue() ?: return null
                if (!state.isDeliverable) return null
                if (expected != null && row.effectiveDateTime() != expected) return null
            } else {
                if (expected != null && expected != slot) return null
                if (!series.isScheduledSlot(slot)) return null
            }
            result += ResolvedTarget(slot, row)
        }
        return result
    }

    private suspend fun persist(
        rows: List<ReminderOccurrenceEntity>,
        closeOnce: Pair<String, String>? = null,
        reopenOnce: String? = null,
        explicitTimingEdit: Boolean = false
    ) {
        if (rows.isEmpty() && closeOnce == null && reopenOnce == null) return
        val db = database
        val journal = journal
        val changed = ReminderDates.formatStorage(now().toLocalDateTime())
        suspend fun auditFor(row: ReminderOccurrenceEntity): String? {
            val previous = occurrences.getById(row.id)
            if (explicitTimingEdit) return OccurrenceTimingAudit.append(row, previous, changed)
            val audit = previous?.let(OccurrenceTimingAudit::read)
            // Neither closing nor reopening a slot is an explicit move.
            val retained = when (row.stateValue()) {
                OccurrenceState.SKIPPED -> audit ?: OccurrenceTimingAudit(
                    emptyList(), earlierUnknown = previous != null, observed = previous?.effectiveLocal ?: row.originalSlot
                )
                OccurrenceState.COMPLETED -> audit
                OccurrenceState.MOVED -> audit?.copy(reopened = true)
                else -> null
            }
            return retained?.encodeLocal()?.takeIf { OccurrenceTimingAudit.read(row.copy(localAudit = it)) != null }
        }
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
                        localAudit = auditFor(row)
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
                    localAudit = auditFor(row)
                ))
            }
            closeOnce?.let { (id, slot) -> reminders.closeOnce(id, slot) }
            reopenOnce?.let { reminders.reopenOnce(it) }
        }
    }

    suspend fun pending(seriesId: String): List<ReminderOccurrenceEntity> =
        ReminderRepository.mutationLock.withLock { occurrences.getForSeries(seriesId) }

    fun observeAll() = occurrences.observeAll()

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
        if (targets.any { !it.isDue(now) }) return@withLock emptyList()
        val exceptions = occurrences.getForSeries(seriesId)
        series.allowedSnoozeMinutes(now, exceptions, targets.mapTo(HashSet()) { it.slot }, intervals)
    }

    /** True when another occurrence of this series still counts as today. */
    suspend fun hasOtherRemainingToday(
        seriesId: String,
        slots: List<String>,
        expectedEffective: String?
    ): Boolean = ReminderRepository.mutationLock.withLock {
        val series = reminders.getById(seriesId) ?: return@withLock false
        val targets = resolveTargets(series, slots, expectedEffective) ?: return@withLock false
        val exceptions = occurrences.getForSeries(seriesId)
        val targetIds = targets.mapTo(HashSet()) {
            ReminderOccurrenceIdentity.id(series.id, it.slot)
        }
        series.remainingToday(now(), exceptions).any { it.occurrenceId !in targetIds }
    }

    /** Next occurrence the list should offer for snooze, move or skip. */
    suspend fun nextTarget(seriesId: String): OccurrenceTarget? =
        ReminderRepository.mutationLock.withLock {
            val series = reminders.getById(seriesId) ?: return@withLock null
            if (!series.explicitlyActive) return@withLock null
            val target = series.nextManageableTarget(
                now(), occurrences.getForSeries(seriesId)
            ) ?: return@withLock null
            OccurrenceTarget(
                seriesId = series.id,
                slots = listOf(ReminderDates.formatStorage(target.slot)),
                expectedEffective = ReminderDates.formatStorage(target.effectiveLocal),
                title = series.title
            )
        }

    suspend fun snooze(
        seriesId: String,
        slots: List<String>,
        expectedEffective: String?,
        minutes: Int
    ): OccurrenceActionResult = ReminderRepository.mutationLock.withLock {
        if (!SnoozeIntervals.isAcceptable(minutes)) {
            return@withLock OccurrenceActionResult.rejected("Недопустимый интервал откладывания.")
        }
        val series = reminders.getById(seriesId) ?: return@withLock OccurrenceActionResult.stale()
        val targets = resolveTargets(series, slots, expectedEffective)
            ?: return@withLock OccurrenceActionResult.stale()
        val now = now()
        if (targets.any { !it.isDue(now) }) return@withLock OccurrenceActionResult.rejected(
            "Время срабатывания ещё не наступило. Чтобы изменить его заранее, выберите «Перенести»."
        )
        val exceptions = occurrences.getForSeries(seriesId)
        val targetSlots = targets.mapTo(HashSet()) { it.slot }
        val next = series.snoozeTarget(now, exceptions, targetSlots, minutes)
            ?: return@withLock OccurrenceActionResult.rejected(
                "Этот интервал сейчас недоступен: до следующего срабатывания или до конца дня осталось меньше 30 минут."
            )
        val effective = ReminderDates.formatStorage(next)
        val rows = targets.map { target ->
            val existing = target.row
            if (existing == null) {
                ReminderOccurrenceEntity(
                    id = ReminderOccurrenceIdentity.id(series.id, target.slot),
                    seriesId = series.id,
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
        persist(rows, reopenOnce = series.id.takeIf { series.repeat == "once" }, explicitTimingEdit = true)
        OccurrenceActionResult.Applied
    }

    suspend fun move(
        seriesId: String,
        slots: List<String>,
        expectedEffective: String?,
        targetLocal: LocalDateTime
    ): OccurrenceActionResult = ReminderRepository.mutationLock.withLock {
        val series = reminders.getById(seriesId) ?: return@withLock OccurrenceActionResult.stale()
        val targets = resolveTargets(series, slots, expectedEffective)
            ?: return@withLock OccurrenceActionResult.stale()
        val now = now()
        if (!targetLocal.isAfter(now.toLocalDateTime())) {
            return@withLock OccurrenceActionResult.rejected("Выберите время позже текущего.")
        }
        val effective = ReminderDates.formatStorage(targetLocal)
        val rows = targets.map { target ->
            val existing = target.row
            if (existing == null) {
                ReminderOccurrenceEntity(
                    id = ReminderOccurrenceIdentity.id(series.id, target.slot),
                    seriesId = series.id,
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
        persist(rows, reopenOnce = series.id.takeIf { series.repeat == "once" }, explicitTimingEdit = true)
        OccurrenceActionResult.Applied
    }

    /** Reopen exactly the closed slot shown to the user, never the entire series. */
    suspend fun restore(expected: ReminderOccurrenceEntity): OccurrenceActionResult =
        ReminderRepository.mutationLock.withLock {
            val series = reminders.getById(expected.seriesId)
                ?: return@withLock OccurrenceActionResult.stale()
            val slot = expected.originalDateTime() ?: return@withLock OccurrenceActionResult.stale()
            val time = now().toLocalDateTime()
            val due = expected.knownDueTime() ?: return@withLock OccurrenceActionResult.stale()
            if (occurrences.getById(expected.id) != expected || expected.occurrenceIssue() != null ||
                expected.stateValue()?.isDeliverable != false || !series.explicitlyActive ||
                !series.isScheduledSlot(slot) || due.toLocalDate() != time.toLocalDate()
            ) return@withLock OccurrenceActionResult.stale()
            val reopened = expected.copy(
                state = OccurrenceState.MOVED.key,
                effectiveLocal = ReminderDates.formatStorage(due),
                deliveredLocal = if (due > time) null else ReminderDates.formatStorage(due)
            )
            persist(listOf(reopened), reopenOnce = series.id.takeIf { series.repeat == "once" })
            OccurrenceActionResult.Applied
        }

    suspend fun complete(
        seriesId: String,
        slots: List<String>,
        expectedEffective: String
    ): OccurrenceActionResult = ReminderRepository.mutationLock.withLock {
        val series = reminders.getById(seriesId) ?: return@withLock OccurrenceActionResult.stale()
        val targets = resolveTargets(series, slots, expectedEffective)
            ?: return@withLock OccurrenceActionResult.stale()
        val today = now().toLocalDate()
        if (ReminderDates.parseStorage(expectedEffective)?.toLocalDate() != today) {
            return@withLock OccurrenceActionResult.stale()
        }
        val rows = targets.map {
            ReminderOccurrenceEntity(
                ReminderOccurrenceIdentity.id(seriesId, it.slot), seriesId,
                ReminderDates.formatStorage(it.slot), OccurrenceState.COMPLETED.key,
                effectiveLocal = expectedEffective
            )
        }
        persist(rows, closeOnce = closeOnce(series, rows))
        OccurrenceActionResult.Applied
    }

    suspend fun skip(
        seriesId: String,
        slots: List<String>,
        expectedEffective: String?
    ): OccurrenceActionResult = ReminderRepository.mutationLock.withLock {
        val series = reminders.getById(seriesId) ?: return@withLock OccurrenceActionResult.stale()
        val targets = resolveTargets(series, slots, expectedEffective)
            ?: return@withLock OccurrenceActionResult.stale()
        val rows = targets.map { target ->
            (target.row ?: ReminderOccurrenceEntity(
                id = ReminderOccurrenceIdentity.id(series.id, target.slot),
                seriesId = series.id,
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
     * Skips every remaining occurrence of one series today, including previously
     * snoozed or moved ones that land today. Other series, future days and the
     * series schedule are untouched.
     */
    suspend fun skipRemainingToday(
        seriesId: String,
        slots: List<String>,
        expectedEffective: String?
    ): OccurrenceActionResult = ReminderRepository.mutationLock.withLock {
        val series = reminders.getById(seriesId) ?: return@withLock OccurrenceActionResult.stale()
        val targets = resolveTargets(series, slots, expectedEffective)
            ?: return@withLock OccurrenceActionResult.stale()
        val now = now()
        val exceptions = occurrences.getForSeries(seriesId)
        val remaining = series.remainingToday(now, exceptions, includeDelivered = true)
        val rows = LinkedHashMap<String, ReminderOccurrenceEntity>()

        fun addSkipped(slot: LocalDateTime, existing: ReminderOccurrenceEntity?) {
            val id = ReminderOccurrenceIdentity.id(series.id, slot)
            rows[id] = (existing ?: ReminderOccurrenceEntity(
                id = id,
                seriesId = series.id,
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
