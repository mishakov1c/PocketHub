package dev.mishakov.pockethub.data

import dev.mishakov.pockethub.sync.SyncDao
import dev.mishakov.pockethub.sync.SyncJournal
import dev.mishakov.pockethub.sync.ReminderSyncCodec
import dev.mishakov.pockethub.sync.ReminderSyncCollections
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class ReminderRepository private constructor(
    val dao: ReminderDao,
    private val journal: SyncJournal?,
    private val occurrences: ReminderOccurrenceDao?,
    private val syncDao: SyncDao? = null
) {
    constructor(dao: ReminderDao) : this(dao, null, null)
    constructor(database: ReminderDatabase) : this(
        database.reminderDao(), SyncJournal(database), database.occurrenceDao(), database.syncDao()
    )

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

    internal suspend fun saveEdit(item: ReminderEntity, activeChanged: Boolean) = mutationLock.withLock {
        val current = dao.getById(item.id) ?: throw ReminderChangeBlocked("Напоминание уже удалено.")
        if (activeChanged || !current.hasSameSchedule(item)) {
            if (current.hasCompletedSlot(occurrences?.getForSeries(item.id).orEmpty())) {
                throw ReminderChangeBlocked(COMPLETED_PROTECTION)
            }
            if (!current.hasSameSchedule(item) && (current.lastHandledLocal != null ||
                occurrences?.getForSeries(item.id)?.any { it.deliveredLocal != null } == true)
            ) throw ReminderChangeBlocked("Чтобы сохранить отметку доставки, создайте напоминание с новым расписанием.")
            if (syncDao?.hasReminderConflict(item.id) == true) throw ReminderChangeBlocked(CONFLICT_PROTECTION)
        }
        saveLocked(item, activeChanged)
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
        mutate(item.id, allowCreate = true) {
            dao.save(saved)
            if (scheduleChanged) deleteOccurrenceRows(item.id, keepValidFor = saved)
        }
    }

    suspend fun setFavorite(id: String, favorite: Boolean) = mutationLock.withLock {
        val current = dao.getById(id) ?: return@withLock
        if (current.favorite != favorite) mutate(id) { dao.save(current.copy(favorite = favorite)) }
    }

    suspend fun setActive(id: String, active: Boolean) = mutationLock.withLock {
        val rows = occurrences?.getForSeries(id).orEmpty()
        if (active && dao.getById(id)?.hasCompletedSlot(rows) == true) {
            throw ReminderChangeBlocked(COMPLETED_PROTECTION)
        }
        if (active && syncDao?.hasReminderConflict(id) == true) throw ReminderChangeBlocked(CONFLICT_PROTECTION)
        val hasPendingOccurrence = rows.any { it.stateValue()?.isDeliverable == true }
        mutate(id) {
            dao.setActive(id, active)
            if (active && hasPendingOccurrence) dao.reopenOnce(id)
        }
    }

    // The preview is advisory. Repeat these checks under the same lock used by
    // sync, occurrence actions and the scheduler when committing the deletion.
    internal suspend fun deletionBlockReason(id: String): String? {
        val current = dao.getById(id) ?: return "Напоминание уже удалено."
        if (syncDao?.hasReminderConflict(id) == true) return CONFLICT_PROTECTION
        if (hasReminderHistory(current, occurrences?.getForSeries(id).orEmpty())) {
            return HISTORY_PROTECTION
        }
        return null
    }

    internal suspend fun deleteConfirmed(id: String) = mutationLock.withLock {
        deletionBlockReason(id)?.let { throw ReminderChangeBlocked(it) }
        deleteLocked(id)
    }

    suspend fun delete(id: String) = mutationLock.withLock { deleteLocked(id) }

    private suspend fun deleteLocked(id: String) {
        mutate(id) {
            deleteOccurrenceRows(id)
            dao.delete(id)
        }
    }
}
