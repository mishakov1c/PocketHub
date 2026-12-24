package dev.mishakov.pockethub.sync

/** Transport-independent change envelope. A null payload is a durable tombstone. */
internal data class SyncChange(
    val recordId: String,
    val revision: SyncRevision,
    val payload: String?,
    val schemaVersion: Int = 1
) {
    init {
        require(recordId.isNotBlank())
        require(schemaVersion in 1..2)
        require(payload == null || payload.isNotBlank())
    }

    val isDeletion: Boolean get() = payload == null
}

/** Classifies delivery without silently resolving concurrent user edits. */
internal enum class ChangeRelation { OLDER, IDENTICAL, NEWER, INCONSISTENT }

internal fun SyncChange.relationTo(current: SyncChange): ChangeRelation {
    require(recordId == current.recordId)
    return when {
        revision < current.revision -> ChangeRelation.OLDER
        revision > current.revision -> ChangeRelation.NEWER
        this == current -> ChangeRelation.IDENTICAL
        else -> ChangeRelation.INCONSISTENT
    }
}

/** Durable series deletion takes precedence over logical revision, not for reusable occurrence slots. */
internal fun SyncChange.seriesRelationTo(current: SyncChange): ChangeRelation {
    val relation = relationTo(current)
    if (relation == ChangeRelation.INCONSISTENT || revision == current.revision) return relation
    if (isDeletion != current.isDeletion) return if (isDeletion) ChangeRelation.NEWER else ChangeRelation.OLDER
    return relation
}

internal fun List<SyncEnvelope>.winningEnvelope(): SyncEnvelope =
    if (first().collection == ReminderSyncCollections.REMINDERS)
        maxWith(compareBy<SyncEnvelope> { it.change.isDeletion }.thenBy { it.revision })
    else maxBy { it.revision }
