package dev.mishakov.pockethub.sync

import dev.mishakov.pockethub.data.isScheduledSlot

/** Logical state only: delivery markers remain device-local. */
internal data class FirstSyncState(
    val reminders: Map<String, String>,
    val occurrences: Map<String, String>,
    val records: List<SyncRecordEntity>,
    val pending: List<SyncOutboxEntity>,
    val localOnlySeries: Set<String> = emptySet(),
    val unverifiedDeletes: DeletionReview = DeletionReview()
)

/**
 * First connection never silently replaces or removes an existing record.
 * Same-ID divergent content and live/tombstone collisions require resolution.
 * Names are not identities. The preview is in-memory and bound to its engine.
 */
internal class FirstSyncPreview private constructor(
    internal val owner: Any,
    internal val local: FirstSyncState,
    internal val inventory: Map<SyncRevision, SyncEnvelope>,
    val remindersToDownload: Int,
    val remindersToUpload: Int,
    val occurrencesToDownload: Int,
    val occurrencesToUpload: Int,
    val conflicts: Set<Pair<String, String>>
) {
    val heldDeletionCount: Int get() = local.unverifiedDeletes.series.size + local.unverifiedDeletes.actions.size

    companion object {
        internal fun create(
            owner: Any,
            local: FirstSyncState,
            inventory: Map<SyncRevision, SyncEnvelope>
        ): FirstSyncPreview {
            val remote = inventory.values
                .groupBy { it.collection to it.change.recordId }
                .mapValuesTo(mutableMapOf()) { (key, changes) ->
                    if (key.first == ReminderSyncCollections.REMINDERS)
                        SeriesFieldMerge.merge(changes.map { it.change }).change.payload
                    else changes.winningEnvelope().change.payload
                }
            val localPayloads = mutableMapOf<Pair<String, String>, String?>()
            for (record in local.records) {
                localPayloads[record.collection to record.recordId] = record.payload
            }
            for ((id, payload) in local.reminders) {
                localPayloads[ReminderSyncCollections.REMINDERS to id] = payload
            }
            for ((id, payload) in local.occurrences) {
                localPayloads[ReminderSyncCollections.OCCURRENCES to id] = payload
            }
            // A retained series and its slots are isolated on this device. Match
            // bootstrap/applyBatch, but keep the full inventory for history checks
            // and for detecting changes between preview and confirmation.
            // Old queued deletions are isolated for explicit review after
            // binding. Confirming a preview cannot authorize those writes.
            val isolated = local.localOnlySeries + local.unverifiedDeletes.series
            if (isolated.isNotEmpty() || local.unverifiedDeletes.actions.isNotEmpty()) {
                val excluded = isolated.mapTo(mutableSetOf()) {
                    ReminderSyncCollections.REMINDERS to it
                }
                local.unverifiedDeletes.actions.mapTo(excluded) { ReminderSyncCollections.OCCURRENCES to it }
                for ((key, payload) in localPayloads.asSequence() + remote.asSequence()) {
                    if (key.first == ReminderSyncCollections.OCCURRENCES && payload != null &&
                        ReminderOccurrenceCodec.decode(key.second, payload).seriesId in isolated
                    ) excluded.add(key)
                }
                localPayloads.keys.removeAll(excluded)
                remote.keys.removeAll(excluded)
            }
            fun canonical(key: Pair<String, String>, payload: String?): String? =
                payload?.let {
                    if (key.first == ReminderSyncCollections.REMINDERS)
                        ReminderSyncCodec.encode(ReminderSyncCodec.decode(key.second, it))
                    else ReminderOccurrenceCodec.encode(ReminderOccurrenceCodec.decode(key.second, it))
                }

            val conflicts = mutableSetOf<Pair<String, String>>()
            // A previously acknowledged revision missing from the chosen space
            // may indicate a different account or incomplete cloud history.
            // Do not silently treat that as a fresh upload.
            conflicts.addAll(knownHistoryConflicts(local.records, local.pending, inventory))
            for ((key, payload) in remote) {
                if (localPayloads.containsKey(key) &&
                    canonical(key, localPayloads[key]) != canonical(key, payload)) {
                    conflicts.add(key)
                }
            }
            // Never retire an occurrence as a hidden side effect of first sync.
            val merged = localPayloads + remote
            for ((key, payload) in merged) {
                if (key.first != ReminderSyncCollections.OCCURRENCES || payload == null) continue
                val occurrence = ReminderOccurrenceCodec.decode(key.second, payload)
                val parent = merged[ReminderSyncCollections.REMINDERS to occurrence.seriesId]
                    ?.let { ReminderSyncCodec.decode(occurrence.seriesId, it) }
                if (occurrence.stateValue()?.isDeliverable == false &&
                    merged.containsKey(ReminderSyncCollections.REMINDERS to occurrence.seriesId)
                ) continue
                if (parent != null && parent.scheduleEpoch != occurrence.scheduleEpoch) continue
                if (parent == null || parent.kind != "scheduled" || !parent.isScheduledSlot(requireNotNull(
                        occurrence.originalDateTime()))) {
                    conflicts.add(key)
                }
            }
            fun additions(
                source: Map<Pair<String, String>, String?>,
                target: Map<Pair<String, String>, String?>,
                collection: String
            ) = source.count { (key, payload) ->
                key.first == collection && payload != null && !target.containsKey(key)
            }
            return FirstSyncPreview(owner, local, inventory.toMap(),
                additions(remote, localPayloads, ReminderSyncCollections.REMINDERS),
                additions(localPayloads, remote, ReminderSyncCollections.REMINDERS),
                additions(remote, localPayloads, ReminderSyncCollections.OCCURRENCES),
                additions(localPayloads, remote, ReminderSyncCollections.OCCURRENCES),
                conflicts.toSet())
        }
    }
}

/**
 * A different account or truncated immutable inventory must not be accepted
 * once a known revision was acknowledged. Compare exact envelopes, not just
 * IDs, including earlier pending changes superseded by later local edits.
 * This is an additional guard, not a replacement for durable account binding.
 */
internal fun knownHistoryConflicts(
    records: List<SyncRecordEntity>,
    pending: List<SyncOutboxEntity>,
    inventory: Map<SyncRevision, SyncEnvelope>,
    snapshots: SnapshotSession? = null,
    blockedHistory: HistoryProtection = HistoryProtection()
): Set<Pair<String, String>> {
    val conflicts = mutableSetOf<Pair<String, String>>()
    val pendingRevisions = pending.associateBy { SyncRevision(it.counter, it.deviceId) }
    val protection = blockedHistory.includingPending(pending)
    for (row in pending) {
        val expected = row.toEnvelope()
        val found = inventory[expected.revision]
        if (found != null && found != expected) conflicts.add(row.collection to row.recordId)
    }
    for (record in records) {
        val revision = SyncRevision(record.counter, record.deviceId)
        val expected = SyncEnvelope(record.collection,
            SyncChange(record.recordId, revision, record.payload, record.schemaVersion))
        val found = inventory[revision]
        if ((found == null && revision !in pendingRevisions &&
                snapshots?.covers(record, inventory.values, protection) != true) ||
            (found != null && found != expected)) {
            conflicts.add(record.collection to record.recordId)
        }
    }
    return conflicts
}
