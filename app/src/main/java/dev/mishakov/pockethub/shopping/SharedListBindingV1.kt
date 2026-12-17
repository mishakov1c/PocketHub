package dev.mishakov.pockethub.shopping

import java.nio.charset.StandardCharsets
import java.util.UUID

/** Separate shared-room format. Do not use this as a personal journal or normalize untrusted bytes. */
internal data class SharedListManifestV1(val room: UUID, val epoch: Int, val owner: UUID) {
    init {
        require(epoch > 0 && room != NIL && owner != NIL)
    }

    fun encode(): ByteArray = "$HEADER\nroom=$room\nepoch=$epoch\nowner=$owner\n".toByteArray(StandardCharsets.US_ASCII)

    companion object {
        private const val HEADER = "app-shelf-shared-lists-v1"
        private val NIL = UUID(0L, 0L)
        private const val UUID_TEXT = "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"
        private val canonical = Regex("$HEADER\nroom=($UUID_TEXT)\nepoch=([1-9][0-9]{0,9})\nowner=($UUID_TEXT)\n")

        /** Null for malformed, noncanonical, unsupported, or oversized documents. */
        fun decode(document: ByteArray): SharedListManifestV1? {
            if (document.size !in 119..128 || document.any { (it.toInt() and 0xff) > 127 }) return null
            val match = canonical.matchEntire(String(document, StandardCharsets.US_ASCII)) ?: return null
            val (roomText, epochText, ownerText) = match.destructured
            val epoch = epochText.toIntOrNull() ?: return null
            val room = UUID.fromString(roomText)
            val owner = UUID.fromString(ownerText)
            if (room == NIL || owner == NIL) return null
            return SharedListManifestV1(room, epoch, owner)
        }
    }
}

internal enum class SharedListRole { OWNER, EDITOR, VIEWER }
internal enum class SharedListAction { READ, APPEND }

/**
 * The adapter must establish each value by authenticated provider observations. Folder and account
 * identifiers are opaque within an authority, not user names, paths, public links or secrets.
 * A create-only probe is scoped to this same authenticated mount (not a different DAV endpoint).
 * Unimplemented/unsupported adapters return null, never fabricated proof from manifest or config.
 */
internal data class SharedListProviderObservationV1(
    val authority: String,
    val folderIdentity: String,
    val authenticatedAccountIdentity: String,
    val credentialGeneration: String,
    val actor: UUID,
    val verifiedManifestOwner: UUID,
    val role: SharedListRole,
    val mayRead: Boolean,
    val mayCreate: Boolean,
    val atomicCreateVerified: Boolean,
)

/** Load only from trusted local binding state. Epoch and identities are not refreshed implicitly. */
internal data class SharedListBindingV1(
    val expectedManifest: SharedListManifestV1,
    val authority: String,
    val folderIdentity: String,
    val authenticatedAccountIdentity: String,
    val credentialGeneration: String,
    val actor: UUID,
) {
    init {
        require(validIdentity(authority) && validIdentity(folderIdentity) && validIdentity(authenticatedAccountIdentity) && validIdentity(credentialGeneration))
        require(actor != UUID(0L, 0L))
    }

    /**
     * Call with a fresh observation before the operation. Storage still has to enforce authenticated
     * access and atomic create; this gate is not a substitute for server-side ACLs or revocation.
     * There is intentionally no overwrite or delete operation in the binding API.
     */
    fun permits(
        manifestBytes: ByteArray,
        action: SharedListAction,
        observation: SharedListProviderObservationV1? = null,
    ): Boolean {
        if (observation == null || SharedListManifestV1.decode(manifestBytes) != expectedManifest) return false
        if (observation.authority != authority ||
            observation.folderIdentity != folderIdentity ||
            observation.authenticatedAccountIdentity != authenticatedAccountIdentity ||
            observation.credentialGeneration != credentialGeneration ||
            observation.actor != actor ||
            observation.verifiedManifestOwner != expectedManifest.owner ||
            !observation.mayRead
        ) return false
        // Never let an Editor/Viewer stand in for the owner, or let a different actor claim ownership.
        if ((observation.role == SharedListRole.OWNER) != (actor == expectedManifest.owner)) return false
        return when (action) {
            SharedListAction.READ -> true
            SharedListAction.APPEND ->
                observation.role != SharedListRole.VIEWER && observation.mayCreate && observation.atomicCreateVerified
        }
    }

    private companion object {
        fun validIdentity(value: String): Boolean =
            value.isNotBlank() && value.length <= 1024 && value.none(Char::isISOControl)
    }
}
