package dev.mishakov.pockethub.sync

import dev.mishakov.pockethub.data.ReminderDatabase
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal data class SyncPassResult(
    val applied: Int,
    val uploaded: Int,
    val morePending: Boolean
)

/**
 * Provider-independent exchange, with no network operations inside a Room
 * transaction. The caller owns credential handling, retries and alarm reconciliation.
 */
internal class ReminderSyncEngine(
    private val database: ReminderDatabase,
    private val transport: SyncTransport,
    private val uploadLimit: Int = 100
) {
    private val store = ReminderSyncStore(database)
    private val dao = database.syncDao()

    init {
        require(uploadLimit > 0)
    }

    suspend fun synchronize(): SyncPassResult = sessionLock.withLock {
        store.bootstrap()

        // Validate the complete inventory before mutating records. Collapse
        // historical revisions to the latest per record so replay never produces
        // side effects from intermediate schedules.
        val all = transport.readAll()
        val byRevision = mutableMapOf<SyncRevision, SyncEnvelope>()
        for (envelope in all) {
            require(envelope.collection in collections) { "Unsupported sync collection" }
            val previous = byRevision.put(envelope.revision, envelope)
            require(previous == null || previous == envelope) { "Conflicting immutable change" }
        }
        val latest = byRevision.values
            .groupBy { it.collection to it.change.recordId }
            .values.map { changes -> changes.maxBy { it.revision } }

        var applied = 0
        // Every occurrence is evaluated against the latest authoritative series,
        // including its deletion. The order within each collection is stable.
        for (collection in collections) {
            for (envelope in latest.filter { it.collection == collection }.sortedBy { it.revision }) {
                val relation = when (collection) {
                    ReminderSyncCollections.REMINDERS -> store.applyRemote(envelope.change)
                    else -> store.applyOccurrenceRemote(envelope.change, retireInvalidSlot = true)
                }
                if (relation == ChangeRelation.NEWER) applied++
            }
        }

        // Upload a bounded batch; acknowledge individually only after the
        // provider confirms persistence. Cancellation leaves unconfirmed rows.
        val pending = dao.pending(uploadLimit)
        for (row in pending) {
            transport.putImmutable(row.toEnvelope())
            dao.acknowledge(row.deviceId, row.counter)
        }
        SyncPassResult(applied, pending.size, dao.pending(1).isNotEmpty())
    }

    companion object {
        private val sessionLock = Mutex()
        private val collections = listOf(
            ReminderSyncCollections.REMINDERS, ReminderSyncCollections.OCCURRENCES
        )
    }
}
