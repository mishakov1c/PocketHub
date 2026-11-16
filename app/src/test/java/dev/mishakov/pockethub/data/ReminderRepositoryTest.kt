package dev.mishakov.pockethub.data

import java.io.IOException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.fail
import org.junit.Test

// Tests the repository contract, not Room's SQLite implementation.
class ReminderRepositoryTest {
    private val dao = RecordingDao()
    private val repository = ReminderRepository(dao)
    private val reminder = ReminderEntity(
        id = "stable-id",
        title = "Leap day",
        dueLocal = "2028-02-29T09:00:00",
        repeat = "yearly",
        active = false,
        repeatDay = 29,
        repeatMonth = 2
    )

    @Test
    fun observedRemindersComeFromDao() = runBlocking {
        dao.items.value = listOf(reminder)
        assertEquals(listOf(reminder), repository.reminders.first())
    }

    @Test
    fun savePassesIdActiveFlagAndCalendarAnchorsUnchanged() = runBlocking {
        repository.save(reminder)
        assertEquals(reminder, dao.saved)
        val edited = reminder.copy(title = "Edited", dueLocal = "2028-02-29T10:30:00")
        repository.save(edited)
        assertEquals(edited, dao.saved)
        assertEquals("stable-id", dao.saved?.id)
    }

    @Test
    fun togglePassesBothStatesAndTheSameId() = runBlocking {
        repository.setActive(reminder.id, true)
        assertEquals(reminder.id to true, dao.toggled)
        repository.setActive(reminder.id, false)
        assertEquals(reminder.id to false, dao.toggled)
    }

    @Test
    fun deletePassesTheRequestedId() = runBlocking {
        repository.delete(reminder.id)
        assertEquals(reminder.id, dao.deleted)
    }

    @Test
    fun writeFailuresReachTheCaller() = runBlocking {
        val failure = IOException("Storage unavailable")
        dao.failure = failure
        val operations: List<suspend () -> Unit> = listOf(
            { repository.save(reminder) },
            { repository.setActive(reminder.id, true) },
            { repository.delete(reminder.id) }
        )
        operations.forEach { operation ->
            try {
                operation()
                fail("Expected the storage failure to reach the UI caller")
            } catch (actual: IOException) {
                assertSame(failure, actual)
            }
        }
    }

    private class RecordingDao : ReminderDao {
        val items = MutableStateFlow<List<ReminderEntity>>(emptyList())
        var saved: ReminderEntity? = null
        var toggled: Pair<String, Boolean>? = null
        var deleted: String? = null
        var failure: IOException? = null

        override fun observeAll() = items

        override suspend fun save(item: ReminderEntity) {
            failure?.let { throw it }
            saved = item
        }

        override suspend fun setActive(id: String, active: Boolean) {
            failure?.let { throw it }
            toggled = id to active
        }

        override suspend fun delete(id: String) {
            failure?.let { throw it }
            deleted = id
        }
    }
}
