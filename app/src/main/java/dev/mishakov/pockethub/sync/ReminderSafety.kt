package dev.mishakov.pockethub.sync

// Local journal entries only. Neither a wire envelope nor a manual backup
// can grant permission to send an old deletion.
internal fun SyncOutboxEntity.deletionOrigin() = SyncRecordEntity(
    ReminderSyncCollections.LOCAL_DELETE_ORIGIN, "$counter:$deviceId",
    counter, deviceId, "$collection:$recordId", schemaVersion
)

internal suspend fun SyncDao.holdRestoredReminder(id: String) {
    saveRecord(SyncRecordEntity(ReminderSyncCollections.LOCAL_RESTORE_HOLD, id, 0, "restore", null, 1))
}

internal data class DeletionReview(
    val series: Set<String> = emptySet(),
    val actions: Set<String> = emptySet(),
    val parents: Map<String, String> = emptyMap()
) {
    fun childrenOf(id: String) = parents.filterValues { it == id }.keys
}

// All known payloads are useful for mapping a queued child tombstone back
// to its series. A tombstone alone contains only the occurrence ID.
internal suspend fun SyncDao.reviewDeletions(
    inventory: Map<SyncRevision, SyncEnvelope>,
    pending: List<SyncOutboxEntity>
): DeletionReview {
    val deletes = pending.filter { it.payload == null }
    if (deletes.isEmpty()) return DeletionReview()
    val series = mutableSetOf<String>()
    val actions = mutableSetOf<String>()
    val parents = mutableMapOf<String, String>()
    val closed = mutableSetOf<String>()
    for ((id, events) in inventory.values.filter { it.collection == ReminderSyncCollections.OCCURRENCES }
        .groupBy { it.change.recordId }) {
        val latest = events.winningEnvelope().change
        val payload = latest.payload ?: events.firstNotNullOfOrNull { it.change.payload } ?: continue
        val child = ReminderOccurrenceCodec.decode(id, payload)
        parents[id] = child.seriesId
        if (latest.payload != null && child.stateValue()?.isDeliverable == false) closed.add(id)
    }
    for (row in pending) {
        if (row.collection == ReminderSyncCollections.OCCURRENCES && row.payload != null) {
            parents[row.recordId] = ReminderOccurrenceCodec.decode(row.recordId, row.payload).seriesId
        }
    }
    val protectedSeries = closed.mapNotNullTo(mutableSetOf()) { parents[it] }
    val latestLive = inventory.values.filter {
        it.collection == ReminderSyncCollections.REMINDERS && !it.change.isDeletion
    }.groupBy { it.change.recordId }.mapValues { (_, values) -> values.maxOf { it.revision.counter } }
    for (row in deletes) {
        val envelope = row.toEnvelope()
        if (inventory[envelope.revision] == envelope) continue
        val proof = row.deletionOrigin()
        val unverified = record(proof.collection, proof.recordId) != proof
        when (row.collection) {
            ReminderSyncCollections.REMINDERS ->
                if (unverified || row.recordId in protectedSeries ||
                    (latestLive[row.recordId] ?: 0L) >= row.counter
                ) series.add(row.recordId)
            ReminderSyncCollections.OCCURRENCES ->
                if (unverified || row.recordId in closed) actions.add(row.recordId)
        }
    }
    return DeletionReview(series, actions, parents)
}
