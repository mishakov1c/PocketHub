package dev.mishakov.pockethub.sync

internal data class SyncEnvelope(val collection: String, val change: SyncChange) {
    init {
        require(collection.isNotBlank())
    }

    val revision: SyncRevision get() = change.revision
}

internal fun SyncOutboxEntity.toEnvelope() = SyncEnvelope(
    collection, SyncChange(recordId, SyncRevision(counter, deviceId), payload, schemaVersion)
)

/**
 * One user-owned sync space. Providers store changes as immutable objects keyed
 * by revision (device ID and logical counter), not by record or wall clock.
 */
internal interface SyncTransport {
    /**
     * Return a complete inventory of immutable objects visible at the start of
     * the read, including tombstones. Concurrent additions may also be visible.
     * Partial listings or unreadable objects must fail, never look like empty data.
     */
    suspend fun readAll(): List<SyncEnvelope>

    /**
     * Persist the exact envelope if absent, or confirm an identical existing
     * object. A conflicting object at the same revision MUST fail. Return only
     * after persistence is confirmed; ambiguous failures are safe to retry.
     */
    suspend fun putImmutable(envelope: SyncEnvelope)

    /** Confirm current contents of an existing revision without writing or using inventory cache. */
    suspend fun verifyExisting(envelope: SyncEnvelope)
}
