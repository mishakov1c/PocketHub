package dev.mishakov.pockethub.data

import dev.mishakov.pockethub.sync.SyncJournal
import dev.mishakov.pockethub.sync.ReminderSyncCodec
import dev.mishakov.pockethub.sync.ReminderSyncCollections
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class ReminderRepository private constructor(
    val dao: ReminderDao,
    private val journal: SyncJournal?,
    private val occurrences: ReminderOccurrenceDao?
) {
    constructor(dao: ReminderDao) : this(dao, null, null)
    constructor(database: ReminderDatabase) : this(
        database.reminderDao(), SyncJournal(database), database.occurrenceDao()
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

    suspend fun save(item: ReminderEntity, activeChanged: Boolean = false) = mutationLock.withLock {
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
        val hasPendingOccurrence = occurrences?.getForSeries(id)
            ?.any { it.stateValue()?.isDeliverable == true } == true
        mutate(id) {
            dao.setActive(id, active)
            if (active && hasPendingOccurrence) dao.reopenOnce(id)
        }
    }

    suspend fun delete(id: String) = mutationLock.withLock {
        mutate(id) {
            deleteOccurrenceRows(id)
            dao.delete(id)
        }
    }
}
