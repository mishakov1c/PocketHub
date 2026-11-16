package dev.mishakov.pockethub.data

class ReminderRepository(private val dao: ReminderDao) {
    val reminders = dao.observeAll()
    suspend fun save(item: ReminderEntity) = dao.save(item)
    suspend fun setActive(id: String, active: Boolean) = dao.setActive(id, active)
    suspend fun delete(id: String) = dao.delete(id)
}
