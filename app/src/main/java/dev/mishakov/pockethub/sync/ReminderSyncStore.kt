package dev.mishakov.pockethub.sync

import androidx.room.withTransaction
import dev.mishakov.pockethub.data.ReminderDatabase
import dev.mishakov.pockethub.data.ReminderRepository
import kotlinx.coroutines.sync.withLock

internal class ReminderSyncStore(private val database: ReminderDatabase) {
    private val journal = SyncJournal(database)
    private val reminders = database.reminderDao()

    suspend fun bootstrap() = ReminderRepository.mutationLock.withLock {
        database.withTransaction {
            for (item in reminders.getAllForBackup()) {
                if (database.syncDao().record("reminders", item.id) == null) {
                    journal.recordLocal("reminders", item.id) {
                        ReminderSyncCodec.encode(item)
                    }
                }
            }
        }
    }

    suspend fun applyRemote(change: SyncChange): ChangeRelation =
        ReminderRepository.mutationLock.withLock {
            journal.applyRemote("reminders", change) { payload ->
                if (payload == null) {
                    reminders.delete(change.recordId)
                } else {
                    val incoming = ReminderSyncCodec.decode(change.recordId, payload)
                    val current = reminders.getById(change.recordId)
                    val sameSchedule = current != null &&
                        current.dueLocal == incoming.dueLocal &&
                        current.repeat == incoming.repeat &&
                        current.hourInterval == incoming.hourInterval &&
                        current.repeatDay == incoming.repeatDay &&
                        current.repeatMonth == incoming.repeatMonth
                    val preserveDelivery = sameSchedule && !(incoming.explicitlyActive && current?.explicitlyActive == false && incoming.repeat == "once")
                    val handled = if (preserveDelivery) current?.lastHandledLocal else null
                    reminders.save(incoming.copy(
                        active = incoming.explicitlyActive && !(incoming.repeat == "once" && handled != null),
                        lastHandledLocal = handled
                    ))
                }
            }
        }
}
