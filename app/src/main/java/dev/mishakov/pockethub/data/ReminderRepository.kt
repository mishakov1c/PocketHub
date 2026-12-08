package dev.mishakov.pockethub.data

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class ReminderRepository(val dao: ReminderDao) {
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
            current.hourInterval == item.hourInterval
        dao.save(
            if (current == null) item else item.copy(
                active = if (activeChanged) item.active else current.active,
                lastHandledLocal = if (sameSchedule) current.lastHandledLocal else null
            )
        )
    }

    suspend fun setActive(id: String, active: Boolean) = mutationLock.withLock {
        dao.setActive(id, active)
    }

    suspend fun delete(id: String) = mutationLock.withLock {
        dao.delete(id)
    }
}
