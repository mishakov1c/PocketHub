package dev.mishakov.pockethub.data

import androidx.room.withTransaction
import dev.mishakov.pockethub.model.ReminderDates
import dev.mishakov.pockethub.sync.SyncDao
import dev.mishakov.pockethub.sync.SyncJournal
import dev.mishakov.pockethub.sync.ReminderSyncCodec
import dev.mishakov.pockethub.sync.ReminderSyncCollections
import java.security.MessageDigest
import java.time.LocalDateTime
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class ReminderRepository private constructor(
    val dao: ReminderDao,
    private val journal: SyncJournal?,
    private val occurrences: ReminderOccurrenceDao?,
    private val syncDao: SyncDao? = null,
    private val database: ReminderDatabase? = null,
    private val clock: java.time.Clock = java.time.Clock.systemUTC()
) {
    constructor(dao: ReminderDao) : this(dao, null, null)
    constructor(database: ReminderDatabase, clock: java.time.Clock = java.time.Clock.systemUTC()) : this(
        database.reminderDao(), SyncJournal(database), database.occurrenceDao(), database.syncDao(), database, clock
    )

    private fun now() = LocalDateTime.ofInstant(clock.instant(), java.time.ZoneId.systemDefault())

    private suspend fun mutate(id: String, allowCreate: Boolean = false, mutation: suspend () -> Unit) {
        val current = dao.getById(id)
        // A series kept only on this device after rejecting a remote deletion
        // must not re-enter the journal or the outbox.
        if (journal == null || current?.syncLocalOnly == true) mutation()
        else if (current == null && !allowCreate) mutation()
        else journal.recordLocal(ReminderSyncCollections.REMINDERS, id, stampFields = true) {
            mutation()
            dao.getById(id)?.let(ReminderSyncCodec::encode)
        }
    }

    /**
     * Occurrence rows describe slots of the previous schedule. A schedule change
     * removes only exceptions whose original slot no longer exists; the rest stay
     * valid. Deletions are journaled as tombstones so a stale occurrence change
     * from another device cannot resurrect an invalid exception.
     */
    private suspend fun deleteOccurrenceRows(
        seriesId: String,
        keepValidFor: ReminderEntity? = null
    ) {
        val occurrenceDao = occurrences ?: return
        val rows = occurrenceDao.getForSeries(seriesId).filter { row ->
            val slot = row.originalDateTime()
            keepValidFor == null || slot == null ||
                (!keepValidFor.isScheduledSlot(slot) && row.stateValue()?.isDeliverable == true)
        }
        // A series kept only on this device must not create sync tombstones.
        val localOnly = dao.getById(seriesId)?.syncLocalOnly == true
        for (row in rows) {
            val sync = journal
            if (sync == null || localOnly) {
                occurrenceDao.delete(row.id)
            } else {
                sync.recordLocal(ReminderSyncCollections.OCCURRENCES, row.id) {
                    occurrenceDao.delete(row.id)
                    null
                }
            }
        }
    }

    companion object {
        // Receivers and UI mutations share the same process and must not interleave
        // delivery with an edit, toggle or deletion.
        internal val mutationLock = Mutex()
    }

    val reminders = dao.observeAll()

    suspend fun save(item: ReminderEntity, activeChanged: Boolean = false) =
        mutationLock.withLock { saveLocked(item, activeChanged) }

    internal suspend fun saveEdit(
        item: ReminderEntity,
        activeChanged: Boolean,
        expected: ReminderEntity? = null,
        restart: Boolean = false
    ) = mutationLock.withLock {
        val current = dao.getById(item.id) ?: throw ReminderChangeBlocked("Напоминание уже удалено.")
        if (expected != null && (expected.title != current.title || !current.hasSameSchedule(expected) ||
                expected.explicitlyActive != current.explicitlyActive)) {
            throw ReminderChangeBlocked("Напоминание изменилось. Откройте редактор ещё раз.")
        }
        val rows = occurrences?.getForSeries(item.id).orEmpty()
        val closed = current.hasClosedSlot(rows)
        val scheduleChanged = !current.hasSameSchedule(item)
        if (syncDao?.hasReminderConflict(item.id) == true) throw ReminderChangeBlocked(CONFLICT_PROTECTION)
        if (activeChanged && item.active && !current.explicitlyActive && current.repeat == "once" &&
            ReminderDates.parseStorage(item.dueLocal)?.isAfter(now()) != true &&
            !(current.hasSameSchedule(item) && current.hasFutureException(rows, now()))) {
            throw ReminderChangeBlocked(NEW_DEADLINE_REQUIRED)
        }
        if (restart || activeChanged || scheduleChanged) {
            if (restart && !closed) throw ReminderChangeBlocked("Срабатывание изменилось. Откройте редактор ещё раз.")
            if (closed) {
                if (!restart || !item.active || item.dueLocal == current.dueLocal ||
                    ReminderDates.parseStorage(item.dueLocal)?.isAfter(now()) != true) {
                    throw ReminderChangeBlocked(NEW_DEADLINE_REQUIRED)
                }
                restartLocked(current, item)
                return@withLock
            }
        }
        saveLocked(item, activeChanged)
    }

    // Both clients derive the same successor ID when rearming the same closed
    // one-off offline. Late notifications for the old ID cannot affect this run.
    private suspend fun restartLocked(current: ReminderEntity, item: ReminderEntity) {
        val db = requireNotNull(database)
        val nextId = MessageDigest.getInstance("SHA-256")
            .digest("restart:${current.id}".toByteArray(Charsets.UTF_8))
            .take(16).joinToString("") { "%02x".format(it) }
        val next = item.copy(id = nextId, active = true, explicitlyActive = true,
            lastHandledLocal = null, favorite = current.favorite, syncLocalOnly = current.syncLocalOnly)
        require(next.scheduleIssue() == null)
        db.withTransaction {
            if (dao.getById(next.id) != null ||
                syncDao?.record(ReminderSyncCollections.REMINDERS, next.id) != null) {
                throw ReminderChangeBlocked("Новый запуск уже существует. Обновите список.")
            }
            deleteLocked(current.id)
            if (current.syncLocalOnly) dao.save(next) else saveLocked(next, activeChanged = true)
        }
    }

    private suspend fun saveLocked(item: ReminderEntity, activeChanged: Boolean) {
        require(item.scheduleIssue() == null) { "Invalid reminder schedule" }
        val current = dao.getById(item.id)
        val saved = if (current == null) item else {
            val sameSchedule = current.hasSameSchedule(item)
            val explicitlyActive = if (activeChanged) item.active else current.explicitlyActive
            val handled = current.lastHandledLocal.takeIf { sameSchedule }
            val hasPendingOccurrence = occurrences?.getForSeries(item.id)
                ?.any { it.stateValue()?.isDeliverable == true } == true
            item.copy(
                favorite = current.favorite,
                explicitlyActive = explicitlyActive,
                // A series kept only on this device must stay local-only after
                // editing; the editor builds a fresh entity without the flag.
                syncLocalOnly = current.syncLocalOnly,
                active = if (sameSchedule && !activeChanged) current.active
                    else explicitlyActive &&
                        !(item.repeat == "once" && handled != null && !hasPendingOccurrence),
                lastHandledLocal = handled
            )
        }
        // Occurrence exceptions describe slots of the previous schedule. Keep an
        // exception only while its original slot still exists in the new schedule.
        val scheduleChanged = current != null && !current.hasSameSchedule(item)
        suspend fun saveSeries() {
            mutate(item.id, allowCreate = true) {
                dao.save(saved)
                if (scheduleChanged) deleteOccurrenceRows(item.id, keepValidFor = saved)
                if (database != null && current?.explicitlyActive == false && saved.explicitlyActive) {
                    ReminderOccurrenceRepository(database, clock).closeExpiredOnEnable(saved)
                }
            }
        }
        if (database != null) database.withTransaction { saveSeries() } else saveSeries()
    }

    private suspend fun verify(id: String, expected: ReminderEntity?, plan: OccurrencePlan?) {
        if (syncDao?.hasReminderConflict(id) == true) throw ReminderChangeBlocked(CONFLICT_PROTECTION)
        if (expected != null && dao.getById(id) != expected ||
            plan != null && (plan.series.id != id || occurrences?.getForSeries(id) != plan.exceptions)) {
            throw ReminderChangeBlocked("Срабатывание уже изменилось. Обновите список.")
        }
    }

    suspend fun setFavorite(id: String, favorite: Boolean, expected: ReminderEntity? = null,
        plan: OccurrencePlan? = null) = mutationLock.withLock {
        verify(id, expected, plan)
        val current = dao.getById(id) ?: return@withLock
        if (current.favorite != favorite) mutate(id) { dao.save(current.copy(favorite = favorite)) }
    }

    suspend fun setActive(id: String, active: Boolean, checkDeadline: Boolean = false,
        expected: ReminderEntity? = null, plan: OccurrencePlan? = null) = mutationLock.withLock {
        verify(id, expected, plan)
        val rows = occurrences?.getForSeries(id).orEmpty()
        if (active && checkDeadline) {
            val current = dao.getById(id) ?: throw ReminderChangeBlocked("Напоминание уже удалено.")
            if (!current.explicitlyActive && current.repeat == "once" &&
                ReminderDates.parseStorage(current.dueLocal)?.isAfter(now()) != true &&
                !current.hasFutureException(rows, now())) {
                throw ReminderChangeBlocked(NEW_DEADLINE_REQUIRED)
            }
        }
        if (active && dao.getById(id)?.hasClosedSlot(rows) == true) {
            throw ReminderChangeBlocked(NEW_DEADLINE_REQUIRED)
        }
        val current = dao.getById(id)
        suspend fun toggle() {
            mutate(id) {
                dao.setActive(id, active)
                if (active && current?.hasFutureException(rows, now()) == true) dao.reopenOnce(id)
                if (database != null && active && current?.explicitlyActive == false) {
                    ReminderOccurrenceRepository(database, clock).closeExpiredOnEnable(current)
                }
            }
        }
        if (database != null) database.withTransaction { toggle() } else toggle()
    }

    internal suspend fun deleteConfirmed(expected: ReminderEntity, plan: OccurrencePlan? = null) = mutationLock.withLock {
        if (plan != null) verify(expected.id, expected, plan)
        val current = dao.getById(expected.id) ?: throw ReminderChangeBlocked("Напоминание уже удалено.")
        if (current != expected) throw ReminderChangeBlocked("Напоминание изменилось. Подтвердите удаление заново.")
        if (syncDao?.hasReminderConflict(expected.id) == true) throw ReminderChangeBlocked(CONFLICT_PROTECTION)
        deleteLocked(expected.id)
    }

    suspend fun delete(id: String) = mutationLock.withLock { deleteLocked(id) }

    private suspend fun deleteLocked(id: String) {
        suspend fun remove() {
            mutate(id) {
                deleteOccurrenceRows(id)
                dao.delete(id)
            }
        }
        // Local-only series bypass SyncJournal, but must still delete atomically.
        if (database != null) database.withTransaction { remove() } else remove()
    }
}
