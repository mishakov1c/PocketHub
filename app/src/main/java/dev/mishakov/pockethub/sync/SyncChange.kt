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
        require(schemaVersion == 1)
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
