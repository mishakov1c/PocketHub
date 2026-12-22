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
    pending: List<SyncOutboxEntity>,
    checkBase: Boolean = false
): DeletionReview {
    val deletes = pending.filter { it.payload == null }
    if (deletes.isEmpty()) return DeletionReview()
    val series = mutableSetOf<String>()
    val actions = mutableSetOf<String>()
    val parents = mutableMapOf<String, String>()
    val latestAction = mutableMapOf<String, SyncRevision>()
    for ((id, events) in inventory.values.filter { it.collection == ReminderSyncCollections.OCCURRENCES }
        .groupBy { it.change.recordId }) {
        val latest = events.winningEnvelope().change
        val payload = latest.payload ?: events.firstNotNullOfOrNull { it.change.payload } ?: continue
        val child = ReminderOccurrenceCodec.decode(id, payload)
        parents[id] = child.seriesId
        if (latest.payload != null) latestAction[id] = latest.revision
    }
    for (row in pending) {
        if (row.collection == ReminderSyncCollections.OCCURRENCES && row.payload != null) {
            parents[row.recordId] = ReminderOccurrenceCodec.decode(row.recordId, row.payload).seriesId
        }
    }
    val latestLive = inventory.values.filter {
        it.collection == ReminderSyncCollections.REMINDERS && !it.change.isDeletion
    }.groupBy { it.change.recordId }.mapValues { (_, values) -> values.maxOf { it.revision } }
    suspend fun changed(row: SyncOutboxEntity, collection: String, id: String, latest: SyncRevision?): Boolean {
        if (latest == null) return false
        if (latest.counter >= row.counter) return true
        if (!checkBase || latest.deviceId == row.deviceId) return false
        // A device can advance its Lamport clock on unrelated records. The
        // exact per-key base is required even when this deletion sorts later.
        val base = record(SnapshotSession.LOCAL, snapshotBaseId(collection,id))
        return base?.counter != latest.counter || base.deviceId != latest.deviceId
    }
    for (row in deletes) {
        val envelope = row.toEnvelope()
        if (inventory[envelope.revision] == envelope) continue
        val proof = row.deletionOrigin()
        val unverified = record(proof.collection, proof.recordId) != proof
        when (row.collection) {
            ReminderSyncCollections.REMINDERS ->
                if (unverified || changed(row,row.collection,row.recordId,latestLive[row.recordId]) ||
                    latestAction.any { (id, revision) -> parents[id] == row.recordId &&
                        changed(row, ReminderSyncCollections.OCCURRENCES,id,revision) }
                ) series.add(row.recordId)
            ReminderSyncCollections.OCCURRENCES ->
                if (unverified || changed(row,row.collection,row.recordId,latestAction[row.recordId])) actions.add(row.recordId)
        }
    }
    return DeletionReview(series, actions, parents)
}
