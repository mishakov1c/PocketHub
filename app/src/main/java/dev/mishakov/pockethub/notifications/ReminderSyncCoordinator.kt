package dev.mishakov.pockethub.notifications

import android.content.Context
import java.time.Clock
import dev.mishakov.pockethub.data.ReminderDatabase
import dev.mishakov.pockethub.sync.ChangeRelation
import dev.mishakov.pockethub.sync.ReminderSyncStore
import dev.mishakov.pockethub.sync.SyncChange
import dev.mishakov.pockethub.sync.ReminderSyncEngine
import dev.mishakov.pockethub.sync.SyncTransport

/**
 * Entry point for a future cloud transport. Applies a remote change through the
 * existing journal, cancels obsolete visible notifications, and re-arms the
 * alarm. Remote changes are never echoed back into the outbox.
 */
internal class ReminderSyncCoordinator(
    private val context: Context,
    private val database: ReminderDatabase,
    private val clock: Clock = Clock.systemUTC()
) {
    /** Prepared for the future confirmed-account UI; no automatic opt-in. */
    fun engine(transport: SyncTransport): ReminderSyncEngine =
        ReminderSyncEngine(database, transport, onCommitted = { batch ->
            ReminderScheduler(
                context, database.reminderDao(), database.occurrenceDao(), clock
            ).reconcile("sync-batch")
        })

    suspend fun applyRemote(change: SyncChange, occurrenceCollection: Boolean = false): ChangeRelation {
        val store = ReminderSyncStore(database)
        val relation = if (occurrenceCollection) {
            store.applyOccurrenceRemote(change)
        } else {
            store.applyRemote(change)
        }
        if (relation == ChangeRelation.NEWER) {
            ReminderScheduler(
                context, database.reminderDao(), database.occurrenceDao(), clock
            ).reconcile("sync-remote")
        }
        return relation
    }
}
