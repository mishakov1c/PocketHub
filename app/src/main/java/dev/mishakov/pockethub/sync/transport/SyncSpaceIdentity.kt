package dev.mishakov.pockethub.sync.transport

import dev.mishakov.pockethub.sync.validateWireFields
import java.util.UUID
import org.json.JSONObject

/**
 * Provider-neutral identity for a user-owned cloud folder. The marker is
 * immutable and created only after explicit first-connection confirmation.
 * This helper does not enable sync or persist credentials/account settings.
 */
internal data class SyncSpaceIdentity(val id: String) {
    init {
        require(UUID.fromString(id).toString() == id) { "Invalid sync space identity" }
    }

    fun encode(): String = JSONObject().put("schemaVersion", 1).put("spaceId", id).toString()

    companion object {
        const val OBJECT_NAME = "ph-space-v1.json"

        fun decode(payload: String): SyncSpaceIdentity {
            validateWireFields(payload, setOf("schemaVersion", "spaceId"))
            val value = JSONObject(payload)
            require(value.get("schemaVersion") == 1) { "Unsupported sync space schema" }
            return SyncSpaceIdentity(value.get("spaceId") as String)
        }
    }
}

internal class SyncSpaceIdentityStore(private val store: ImmutableObjectStore) {
    /** Read-only; a failed or partial provider listing is never an empty space. */
    suspend fun inspect(): SyncSpaceIdentity? {
        val names = store.listNames()
        return if (SyncSpaceIdentity.OBJECT_NAME in names) {
            SyncSpaceIdentity.decode(store.read(SyncSpaceIdentity.OBJECT_NAME))
        } else null
    }

    /**
     * First connection confirmation, tied to the marker observed by preview.
     * A concurrent creator must cause a new preview, not silent attachment.
     */
    suspend fun confirm(expected: SyncSpaceIdentity?): SyncSpaceIdentity {
        val current = inspect()
        require(current == expected) { "Cloud space changed; preview again" }
        if (current != null) return current
        val proposed = SyncSpaceIdentity(UUID.randomUUID().toString())
        store.createIfAbsent(SyncSpaceIdentity.OBJECT_NAME, proposed.encode())
        val confirmed = SyncSpaceIdentity.decode(store.read(SyncSpaceIdentity.OBJECT_NAME))
        require(confirmed == proposed) { "Cloud space was connected elsewhere; preview again" }
        return confirmed
    }

    /** A new complete listing can serve both the bound marker check and the inventory. */
    suspend fun listBound(expected: SyncSpaceIdentity): List<String> {
        val names = store.listNames()
        require(SyncSpaceIdentity.OBJECT_NAME in names &&
            SyncSpaceIdentity.decode(store.read(SyncSpaceIdentity.OBJECT_NAME)) == expected) {
            "Cloud space identity changed or is missing"
        }
        return names
    }

    /** Must be called before any regular exchange with a saved connection. */
    suspend fun requireBound(expected: SyncSpaceIdentity) {
        require(inspect() == expected) { "Cloud space identity changed or is missing" }
    }
}
