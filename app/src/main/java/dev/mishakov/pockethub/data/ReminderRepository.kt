package dev.mishakov.pockethub.data

import dev.mishakov.pockethub.sync.SyncJournal
import dev.mishakov.pockethub.sync.ReminderSyncCodec
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class ReminderRepository private constructor(val dao: ReminderDao, private val journal: SyncJournal?) {
    constructor(dao: ReminderDao) : this(dao, null)
    constructor(database: ReminderDatabase) : this(database.reminderDao(), SyncJournal(database))

    private suspend fun mutate(id: String, allowCreate: Boolean = false, mutation: suspend () -> Unit) {
        if (journal == null) mutation() else if (dao.getById(id) == null && !allowCreate) {
            mutation()
        } else journal.recordLocal("reminders", id) {
            mutation()
            dao.getById(id)?.let(ReminderSyncCodec::encode)
        }
    }
    companion object {
        // Receivers and UI mutations share the same process and must not interleave
        // delivery with an edit, toggle or deletion.
        internal val mutationLock = Mutex()
    }

    val reminders = dao.observeAll()
    suspend fun save(item: ReminderEntity, activeChanged: Boolean = false) = mutationLock.withLock {
        val current = dao.getById(item.id)
        val sameSchedule = current != null &&
            current.dueLocal == item.dueLocal && current.repeat == item.repeat &&
            current.hourInterval == item.hourInterval &&
            current.repeatDay == item.repeatDay && current.repeatMonth == item.repeatMonth
        mutate(item.id, allowCreate = true) { dao.save(
            if (current == null) item else item.copy(
                explicitlyActive = if (activeChanged) item.active else current.explicitlyActive,
                active = if (activeChanged) item.active else if (sameSchedule) current.active else current.explicitlyActive,
                lastHandledLocal = if (sameSchedule && !(activeChanged && item.active && item.repeat == "once")) current.lastHandledLocal else null
            )
        ) }
    }

    suspend fun setActive(id: String, active: Boolean) = mutationLock.withLock {
        mutate(id) { dao.setActive(id, active) }
    }

    suspend fun delete(id: String) = mutationLock.withLock {
        mutate(id) { dao.delete(id) }
    }
}
