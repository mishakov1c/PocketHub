package dev.mishakov.pockethub.sync

import dev.mishakov.pockethub.data.ReminderDatabase
import dev.mishakov.pockethub.notifications.DeliveryStage
import androidx.room.withTransaction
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
) {
    val complete: Boolean get() = !morePending && conflicts == 0
}

internal data class ConflictResolutionResult(
    val outcome: ConflictOutcome,
    val pass: SyncPassResult? = null,
    val deliveries: List<String> = emptyList(),
    val alarmsReconciled: Boolean = true,
    val jobQueued: Boolean = true
)

/**
 * Provider-independent exchange, with no network operations inside a Room
 * transaction. The caller owns credential handling, retries and alarm reconciliation.
 */
internal class ReminderSyncEngine(
    private val database: ReminderDatabase,
    private val transport: SyncTransport,
    private val uploadLimit: Int = 100,
    private val snapshots: SnapshotSession? = null,
    private val onCommitted: suspend (SyncAppliedBatch) -> Unit = {}
) {
    private val store = ReminderSyncStore(database, snapshots)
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
        spaceId: String? = null,
        delivery: ConflictDeliveryScope? = null,
        phase: (ConflictProgress) -> Unit = {},
        handoff: (List<String>) -> Boolean = { true }
    ): ConflictResolutionResult = resolve(spaceId, delivery, phase, handoff) { inventory ->
        store.resolveOccurrenceConflict(inventory, recordId, keepLocal, expected, delivery)
    }

    suspend fun resolveSeriesConflict(
        recordId: String,
        keepLocal: Boolean,
        expected: SeriesConflictSnapshot,
        spaceId: String? = null,
        delivery: ConflictDeliveryScope? = null,
        phase: (ConflictProgress) -> Unit = {},
        handoff: (List<String>) -> Boolean = { true }
    ): ConflictResolutionResult = resolve(spaceId, delivery, phase, handoff) { inventory ->
        store.resolveSeriesConflict(inventory, recordId, keepLocal, expected, delivery)
    }

    private suspend fun resolve(
        spaceId: String?,
        delivery: ConflictDeliveryScope?,
        phase: (ConflictProgress) -> Unit,
        handoff: (List<String>) -> Boolean,
        decide: suspend (Map<SyncRevision, SyncEnvelope>) -> LocalConflictCommit
    ): ConflictResolutionResult = sessionLock.withLock {
        if (snapshots != null && spaceId != null && SnapshotSession.unfinished(dao,spaceId)) throw SnapshotPending()
        val inventory = readInventory()
        verifyPendingReceipts(inventory)
        snapshots?.verifyManualResolutionInventory()
        currentCoroutineContext().ensureActive()
        phase(ConflictProgress.APPLYING)
        if (delivery == null) {
            // Unbound engine fixtures retain the original explicit complete pass.
            val outcome = decide(inventory).outcome
            val pass = if (outcome == ConflictOutcome.RESOLVED) exchange(inventory, spaceId = spaceId)
            else try {
                exchange(inventory, spaceId = spaceId)
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            }
            return@withLock ConflictResolutionResult(outcome, pass)
        }
        require(spaceId == delivery.space)
        // Do not let activity exit interrupt alarms or the scheduler handoff
        // after the local decision committed. No network inside this boundary.
        withContext(NonCancellable) {
            val committed = decide(inventory)
            if (committed.alarms == null) {
                // A stale choice was not applied. Refresh the picker from the
                // validated inventory without uploading unrelated work.
                if (committed.outcome == ConflictOutcome.STALE) applyInventory(inventory, spaceId = spaceId)
                ConflictResolutionResult(committed.outcome)
            } else {
                val alarms = try {
                    onCommitted(committed.alarms)
                    true
                } catch (_: Exception) {
                    // The existing alarm reconciler arms a retry before it can
                    // fail. The already committed choice must not be called lost.
                    false
                }
                val queued = if (committed.deliveries.isEmpty()) true else {
                    try { handoff(committed.deliveries) } catch (_: Exception) { false }
                }
                ConflictResolutionResult(
                    committed.outcome, deliveries = committed.deliveries,
                    alarmsReconciled = alarms, jobQueued = queued
                )
            }
        }
    }

    /** Finish only the immutable revisions authorized by explicit choices. */
    suspend fun deliver(spaceId: String, revisions: Set<SyncRevision>): SyncPassResult = sessionLock.withLock {
        require(revisions.isNotEmpty())
        exchange(readInventory(), spaceId = spaceId, authorized = revisions)
    }

    private suspend fun readInventory(): Map<SyncRevision, SyncEnvelope> = withContext(kotlinx.coroutines.Dispatchers.Default) {
        // Validate the complete inventory before mutating records. Collapse
        // historical revisions to the latest per record so replay never produces
        // side effects from intermediate schedules.
        currentCoroutineContext()[ExchangeProgress]?.stage = DeliveryStage.DOWNLOAD
        val all = transport.readAll()
        val byRevision = mutableMapOf<SyncRevision, SyncEnvelope>()
        for (envelope in all) {
            require(envelope.collection in collections) { "Unsupported sync collection" }
            require(snapshots != null || envelope.change.schemaVersion == 1) { "Inbox requires verified activation" }
            envelope.change.payload?.let { payload ->
                when (envelope.collection) {
                    ReminderSyncCollections.REMINDERS -> {
                        ReminderSyncCodec.decode(envelope.change.recordId, payload, envelope.change.schemaVersion)
                        SeriesFieldMerge.revisions(envelope.change)
                    }
                    else -> ReminderOccurrenceCodec.decode(envelope.change.recordId, payload, envelope.change.schemaVersion)
                }
            }
            val previous = byRevision.put(envelope.revision, envelope)
            require(previous == null || previous == envelope) { "Conflicting immutable change" }
        }
        byRevision
    }

    private suspend fun applyInventory(
        inventory: Map<SyncRevision, SyncEnvelope>,
        expectedFirstSyncState: FirstSyncState? = null,
        spaceId: String? = null
    ): ReviewedBatch {
        currentCoroutineContext()[ExchangeProgress]?.stage = DeliveryStage.MERGE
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
        return withContext(NonCancellable) {
            val batch = store.applyBatch(series, occurrences, expectedFirstSyncState, inventory, spaceId)
            currentCoroutineContext()[ExchangeProgress]?.apply {
                applied += batch.applied.count
                conflicts = batch.applied.conflicts.size
                stage = DeliveryStage.NOTIFICATION
            }
            onCommitted(batch.applied) // also re-arms after an idempotent replay
            batch
        }
    }

    private suspend fun exchange(
        inventory: Map<SyncRevision, SyncEnvelope>,
        expectedFirstSyncState: FirstSyncState? = null,
        spaceId: String? = null,
        authorized: Set<SyncRevision>? = null
    ): SyncPassResult {
        verifyPendingReceipts(inventory)
        val progress = currentCoroutineContext()[ExchangeProgress]
        var sent = 0
        suspend fun acknowledge(row: SyncOutboxEntity) {
            dao.acknowledge(row.deviceId, row.counter)
            if (row.payload == null) {
                dao.deleteRecord(ReminderSyncCollections.LOCAL_DELETE_ORIGIN, row.deletionOrigin().recordId)
            }
            dao.record(ReminderSyncCollections.LOCAL_OCCURRENCE_BASE, row.deliveryKey())?.let {
                dao.setDeliveryState(it, ConflictDeliveryState.SENT)
            }
            sent++
        }
        if (snapshots != null && expectedFirstSyncState == null && snapshots.recover(authorized, ::acknowledge)) {
            progress?.let { it.sent += sent }
            val fresh = exchange(readInventory(), spaceId = spaceId, authorized = authorized)
            return fresh.copy(uploaded = sent + fresh.uploaded)
        }
        if (expectedFirstSyncState == null && authorized == null) snapshots?.verifyLegacyRetirements()
        val (applied, throughCounter) = applyInventory(inventory, expectedFirstSyncState, spaceId)
        progress?.stage = DeliveryStage.QUEUE
        currentCoroutineContext().ensureActive()
        fun mayUpload(row: SyncOutboxEntity) =
            authorized == null || SyncRevision(row.counter, row.deviceId) in authorized

        // Upload a bounded batch; acknowledge individually only after the
        // provider confirms persistence. Cancellation leaves unconfirmed rows.
        fun blocked(row: SyncOutboxEntity): Boolean {
            if (row.recordId in applied.conflicts || row.recordId in applied.heldChildren) return true
            if (row.collection != ReminderSyncCollections.OCCURRENCES || row.payload == null) return false
            return ReminderOccurrenceCodec.decode(row.recordId, row.payload).seriesId in applied.conflicts
        }
        val unfiltered = authorized == null && applied.conflicts.isEmpty()
        // A local edit (including a deletion) may have committed during alarm
        // reconciliation. Leave it for a fresh inventory and deletion review.
        // One complete state per snapshot, even after a long offline period.
        val limit = if (snapshots == null) uploadLimit else Int.MAX_VALUE
        val pendingCandidates = if (unfiltered) dao.pending(limit).takeWhile { it.counter <= throughCounter }
            else dao.pending(Int.MAX_VALUE).asSequence().takeWhile { it.counter <= throughCounter }
                .filter { mayUpload(it) && !blocked(it) }.take(limit).toList()
        if (snapshots == null && pendingCandidates.any { it.schemaVersion == 2 || dao.inboxHeld(it) }) throw InboxTransitionRequired()
        val eligible = if (snapshots == null) pendingCandidates else pendingCandidates.filter { snapshots.mayPublish(it) }
        val deferred = if (snapshots != null && authorized == null)
            eligible.filter { snapshots.deferUnprovenLegacyTerminal(it) || snapshots.deferUnprovenDeletedAction(it) } else emptyList()
        val pending = eligible - deferred.toSet()
        if (snapshots != null) {
            progress?.stage = DeliveryStage.UPLOAD
            // Protect any existing cloud evidence, but do not include the
            // unproved legacy terminal as a new outgoing revision. The still
            // pending row continues to make the pass incomplete.
            snapshots.publish(pending, applied.conflicts + applied.heldChildren +
                deferred.map { it.recordId }, authorized != null, ::acknowledge)
        } else for (row in pending) {
            progress?.stage = DeliveryStage.UPLOAD
            val envelope = row.toEnvelope()
            // An earlier attempt may have persisted the exact immutable change
            // but lost its reply. Inventory, possibly cached, is not a receipt.
            if (inventory[envelope.revision] != envelope) {
                transport.putImmutable(envelope)
            } else {
                transport.verifyExisting(envelope)
            }
            progress?.stage = DeliveryStage.QUEUE
            database.withTransaction { acknowledge(row) }
        }
        progress?.let { it.sent += sent }
        val more = if (unfiltered) dao.pending(Int.MAX_VALUE).any { snapshots?.mayPublish(it) != false }
            else dao.pending(Int.MAX_VALUE).any { mayUpload(it) && !blocked(it) }
        return SyncPassResult(applied.count, sent, more, applied.conflicts.size)
    }

    // Incoming chains may supersede queued local actions. Verify exact retry
    // candidates before trusting inventory for any such local decision.
    private suspend fun verifyPendingReceipts(inventory: Map<SyncRevision, SyncEnvelope>) {
        if (inventory.isEmpty()) return
        val progress = currentCoroutineContext()[ExchangeProgress]
        for (row in dao.pending(Int.MAX_VALUE)) {
            val expected = row.toEnvelope()
            if (inventory[expected.revision] == expected) {
                progress?.stage = DeliveryStage.VERIFY
                transport.verifyExisting(expected)
            }
        }
    }

    companion object {
        private val sessionLock = Mutex()
        private val collections = listOf(
            ReminderSyncCollections.REMINDERS, ReminderSyncCollections.OCCURRENCES
        )
    }
}
