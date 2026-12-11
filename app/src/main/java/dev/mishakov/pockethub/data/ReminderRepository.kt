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
        require(item.scheduleIssue() == null) { "Invalid reminder schedule" }
        val current = dao.getById(item.id)
        val saved = if (current == null) item else {
            val sameSchedule = current.hasSameSchedule(item)
            val explicitlyActive = if (activeChanged) item.active else current.explicitlyActive
            val handled = current.lastHandledLocal.takeIf { sameSchedule }
            item.copy(
                explicitlyActive = explicitlyActive,
                active = if (sameSchedule && !activeChanged) current.active
                    else explicitlyActive && !(item.repeat == "once" && handled != null),
                lastHandledLocal = handled
            )
        }
        mutate(item.id, allowCreate = true) { dao.save(saved) }
    }

    suspend fun setActive(id: String, active: Boolean) = mutationLock.withLock {
        mutate(id) { dao.setActive(id, active) }
    }

    suspend fun delete(id: String) = mutationLock.withLock {
        mutate(id) { dao.delete(id) }
    }
}
