package dev.mishakov.pockethub.sync

import dev.mishakov.pockethub.data.ReminderDatabase
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.withLock

internal data class SyncPassResult(
    val applied: Int,
    val uploaded: Int,
    val morePending: Boolean,
    val conflicts: Int = 0
)

internal data class ConflictResolutionResult(
    val outcome: ConflictOutcome,
    val pass: SyncPassResult?
)

/**
 * Provider-independent exchange, with no network operations inside a Room
 * transaction. The caller owns credential handling, retries and alarm reconciliation.
 */
internal class ReminderSyncEngine(
    private val database: ReminderDatabase,
    private val transport: SyncTransport,
    private val uploadLimit: Int = 100,
    private val onCommitted: suspend (SyncAppliedBatch) -> Unit = {}
) {
    private val store = ReminderSyncStore(database)
    private val dao = database.syncDao()

    init {
        require(uploadLimit > 0)
    }

    private val firstSyncIdentity = Any()

    /** No local or remote writes occur before explicit confirmation. */
    suspend fun prepareFirstSync(): FirstSyncPreview = sessionLock.withLock {
        val inventory = readInventory()
        val local = store.firstSyncState()
        FirstSyncPreview.create(firstSyncIdentity, local, inventory)
    }

    suspend fun confirmFirstSync(preview: FirstSyncPreview, spaceId: String? = null): SyncPassResult = sessionLock.withLock {
        require(preview.owner === firstSyncIdentity && preview.conflicts.isEmpty()) {
            "First sync requires an unambiguous preview for this connection"
        }
        val inventory = readInventory()
        require(inventory == preview.inventory) { "Remote data changed; preview again" }
        exchange(inventory, preview.local, spaceId)
    }

    suspend fun synchronize(spaceId: String? = null): SyncPassResult = sessionLock.withLock {
        exchange(readInventory(), spaceId = spaceId)
    }

    /**
     * Applies one explicit user decision. The remote revision must still match
     * the one shown in the conflict; otherwise the actual state is re-read and
     * the decision is refused so the UI can show the new conflict.
     */
    suspend fun resolveConflict(
        recordId: String,
        keepLocal: Boolean,
        expected: SyncConflictExpectation,
        spaceId: String? = null
    ): ConflictResolutionResult = sessionLock.withLock {
        val inventory = readInventory()
        val outcome = store.resolveOccurrenceConflict(inventory, recordId, keepLocal, expected)
        if (outcome == ConflictOutcome.RESOLVED) {
            ConflictResolutionResult(outcome, exchange(inventory, spaceId = spaceId))
        } else {
            // Refresh the persisted conflict list and unrelated changes without
            // applying the refused decision.
            val refreshed = runCatching { exchange(inventory, spaceId = spaceId) }
            ConflictResolutionResult(outcome, refreshed.getOrNull())
        }
    }

    suspend fun resolveSeriesConflict(
        recordId: String,
        keepLocal: Boolean,
        expected: SeriesConflictSnapshot,
        spaceId: String? = null
    ): ConflictResolutionResult = sessionLock.withLock {
        val inventory = readInventory()
        val outcome = store.resolveSeriesConflict(inventory, recordId, keepLocal, expected)
        if (outcome == ConflictOutcome.RESOLVED) {
            ConflictResolutionResult(outcome, exchange(inventory, spaceId = spaceId))
        } else {
            val refreshed = runCatching { exchange(inventory, spaceId = spaceId) }
            ConflictResolutionResult(outcome, refreshed.getOrNull())
        }
    }

    private suspend fun readInventory(): Map<SyncRevision, SyncEnvelope> {
        // Validate the complete inventory before mutating records. Collapse
        // historical revisions to the latest per record so replay never produces
        // side effects from intermediate schedules.
        val all = transport.readAll()
        val byRevision = mutableMapOf<SyncRevision, SyncEnvelope>()
        for (envelope in all) {
            require(envelope.collection in collections) { "Unsupported sync collection" }
            envelope.change.payload?.let { payload ->
                when (envelope.collection) {
                    ReminderSyncCollections.REMINDERS -> {
                        ReminderSyncCodec.decode(envelope.change.recordId, payload)
                        SeriesFieldMerge.revisions(envelope.change)
                    }
                    else -> ReminderOccurrenceCodec.decode(envelope.change.recordId, payload)
                }
            }
            val previous = byRevision.put(envelope.revision, envelope)
            require(previous == null || previous == envelope) { "Conflicting immutable change" }
        }
        return byRevision
    }

    private suspend fun exchange(
        inventory: Map<SyncRevision, SyncEnvelope>,
        expectedFirstSyncState: FirstSyncState? = null,
        spaceId: String? = null
    ): SyncPassResult {
        val latest = inventory.values
            .groupBy { it.collection to it.change.recordId }
            .values.map { changes -> changes.winningEnvelope() }

        // A malformed or inconsistent later change must not leave earlier
        // changes (including derived tombstones and bootstrap) committed.
        val series = inventory.values.filter { it.collection == ReminderSyncCollections.REMINDERS }
            .sortedBy { it.revision }.map { it.change }
        val occurrences = latest.filter { it.collection == ReminderSyncCollections.OCCURRENCES }
            .sortedBy { it.revision }.map { it.change }

        // A stopped job must not leave a committed deletion with its old alarm,
        // or a new reminder without an alarm. Only local work is shielded; all
        // network operations (including the outbox below) remain cancellable.
        currentCoroutineContext().ensureActive()
        val applied = withContext(NonCancellable) {
            val batch = store.applyBatch(series, occurrences, expectedFirstSyncState, inventory, spaceId)
            onCommitted(batch) // also re-arms after an idempotent replay
            batch
        }
        currentCoroutineContext().ensureActive()

        // Upload a bounded batch; acknowledge individually only after the
        // provider confirms persistence. Cancellation leaves unconfirmed rows.
        fun blocked(row: SyncOutboxEntity) = row.recordId in applied.conflicts &&
            (row.collection == ReminderSyncCollections.OCCURRENCES ||
                row.collection == ReminderSyncCollections.REMINDERS)
        val pending = if (applied.conflicts.isEmpty()) dao.pending(uploadLimit)
            else dao.pending(Int.MAX_VALUE).filterNot(::blocked).take(uploadLimit)
        for (row in pending) {
            transport.putImmutable(row.toEnvelope())
            dao.acknowledge(row.deviceId, row.counter)
        }
        val more = if (applied.conflicts.isEmpty()) dao.pending(1).isNotEmpty()
            else dao.pending(Int.MAX_VALUE).any { !blocked(it) }
        return SyncPassResult(applied.count, pending.size, more, applied.conflicts.size)
    }

    companion object {
        private val sessionLock = Mutex()
        private val collections = listOf(
            ReminderSyncCollections.REMINDERS, ReminderSyncCollections.OCCURRENCES
        )
    }
}
