package dev.mishakov.pockethub.sync

import androidx.room.withTransaction
import dev.mishakov.pockethub.data.ReminderDatabase
import dev.mishakov.pockethub.data.ReminderRepository
import dev.mishakov.pockethub.data.hasSameSchedule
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
                    val handled = current?.takeIf { it.hasSameSchedule(incoming) }?.lastHandledLocal
                    reminders.save(incoming.copy(
                        active = incoming.explicitlyActive && !(incoming.repeat == "once" && handled != null),
                        lastHandledLocal = handled
                    ))
                }
            }
        }
}
