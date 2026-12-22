package dev.mishakov.pockethub.sync

/** Progress before the durable choice. Upload is intentionally not a modal stage. */
internal enum class ConflictProgress { WAITING, CHECKING, APPLYING }

internal enum class ConflictDeliveryState { QUEUED, RETRY, MANUAL, SENT, REPLACED }

/** The random credential generation prevents a queued decision crossing a repaired/replaced account. */
internal data class ConflictDeliveryScope(val space: String, val credentialRevision: String) {
    fun matches(row: SyncRecordEntity): Boolean = row.payload?.startsWith("$space:$credentialRevision:") == true
    fun payload(state: ConflictDeliveryState) = "$space:$credentialRevision:${state.name}"
    override fun toString() = "Conflict delivery binding"
}

internal val SyncRecordEntity.deliveryState: ConflictDeliveryState?
    get() = ConflictDeliveryState.entries.firstOrNull { it.name == payload?.substringAfterLast(':') }

internal val SyncRecordEntity.deliveryRevision get() = SyncRevision(counter, deviceId)

// Namespace the key in the already excluded local metadata collection.
// Older PocketHub versions ignore it, and real occurrence keys start with occ-.
internal fun SyncOutboxEntity.deliveryKey() = "resolution:$deviceId:$counter"

internal suspend fun SyncDao.armConflictDelivery(scope: ConflictDeliveryScope, before: SyncClockEntity?): List<String> {
    val after = clock() ?: return emptyList()
    val rows = pendingAfter(after.deviceId, before?.counter ?: 0)
    for (row in rows) {
        saveRecord(SyncRecordEntity(
            ReminderSyncCollections.LOCAL_OCCURRENCE_BASE, row.deliveryKey(), row.counter, row.deviceId,
            scope.payload(ConflictDeliveryState.QUEUED), 1
        ))
    }
    pruneConflictDeliveryReceipts()
    return rows.map { it.deliveryKey() }
}

internal suspend fun SyncDao.setDeliveryState(row: SyncRecordEntity, state: ConflictDeliveryState) {
    val binding = requireNotNull(row.payload).substringBeforeLast(':')
    saveRecord(row.copy(payload = "$binding:${state.name}"))
}

internal data class LocalConflictCommit(
    val outcome: ConflictOutcome,
    val alarms: SyncAppliedBatch? = null,
    val deliveries: List<String> = emptyList()
)
