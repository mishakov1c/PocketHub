package dev.mishakov.pockethub.shopping

import java.util.UUID

/** The adapter must prove author association independently of bytes in the writable shared folder. */
internal class SharedVerifiedRecordV1(val name: String, val author: UUID, bytes: ByteArray) {
    private val content = bytes.copyOf()
    val size: Int get() = content.size
    fun bytes(): ByteArray = content.copyOf()
    fun matches(other: SharedVerifiedRecordV1): Boolean =
        name == other.name && author == other.author && content.contentEquals(other.content)
    fun decode(room: UUID): ShoppingOperation =
        readShoppingOperation(name, content.decodeToString(throwOnInvalidSequence = true), room.toString())
}

internal data class SharedCompleteInventoryV1(val names: List<String>, val complete: Boolean)
internal data class SharedMountProofV1(val manifest: ByteArray, val observation: SharedListProviderObservationV1)
internal enum class SharedCreateResultV1 { CREATED, EXISTS, UNKNOWN }

internal interface SharedListTransportV1 {
    suspend fun proveMount(): SharedMountProofV1?
    suspend fun inventory(): SharedCompleteInventoryV1
    suspend fun read(name: String, byteLimit: Int): SharedVerifiedRecordV1
    suspend fun createOnly(name: String, bytes: ByteArray): SharedCreateResultV1
}

/**
 * Both collections and revision belong to this one persisted shared scope (never the personal journal).
 * The store must atomically compare revision, account/credential epoch and append the verified receipt
 * with trusted records/outbox acknowledgements. It must not rewrite an old return value after revocation.
 */
internal data class SharedExchangeSnapshotV1(
    val binding: SharedListBindingV1,
    val revision: Long,
    val trusted: List<SharedVerifiedRecordV1>,
    val pending: List<ShoppingOperation>
)
internal data class SharedDurableReceiptV1(
    val binding: SharedListBindingV1,
    val expectedRevision: Long,
    val verified: List<SharedVerifiedRecordV1>,
    val appliedRemote: List<SharedVerifiedRecordV1>,
    val acknowledgedIds: Set<String>
)
internal interface SharedExchangeJournalV1 {
    suspend fun snapshot(): SharedExchangeSnapshotV1
    suspend fun isCurrent(binding: SharedListBindingV1, revision: Long): Boolean
    suspend fun commit(receipt: SharedDurableReceiptV1): Boolean
}

/** A conservative exchange with no overwrite, no delete, and no implicit admission or rebind. */
internal class SharedListExchangeV1(
    private val journal: SharedExchangeJournalV1,
    private val transport: SharedListTransportV1
) {
    private suspend fun guard(s: SharedExchangeSnapshotV1, action: SharedListAction) {
        check(journal.isCurrent(s.binding, s.revision)) { "Shared journal changed or was detached" }
        val proof = checkNotNull(transport.proveMount()) { "Shared provider proof unavailable" }
        check(s.binding.permits(proof.manifest, action, proof.observation)) { "Shared mount rejected" }
        check(journal.isCurrent(s.binding, s.revision)) { "Shared journal changed during proof" }
    }

    private suspend fun inventory(s: SharedExchangeSnapshotV1): Set<String> {
        guard(s, SharedListAction.READ)
        val listing = transport.inventory()
        check(listing.complete && listing.names.size <= SHOPPING_V2_LIMIT &&
            listing.names.all(::shoppingV2File) && listing.names.toSet().size == listing.names.size) {
            "Incomplete, oversized or invalid shared inventory"
        }
        return listing.names.toSet()
    }

    private suspend fun exactRead(s: SharedExchangeSnapshotV1, name: String, limit: Int): SharedVerifiedRecordV1 {
        guard(s, SharedListAction.READ)
        val record = transport.read(name, limit)
        check(record.name == name && record.size in 1..limit && record.author != UUID(0, 0)) {
            "Unverifiable shared record"
        }
        return record
    }

    suspend fun exchange(): SharedDurableReceiptV1 {
        val current = journal.snapshot()
        val required = if (current.pending.isEmpty()) SharedListAction.READ else SharedListAction.APPEND
        guard(current, required)
        val room = current.binding.expectedManifest.room
        val expected = inventory(current)
        val trusted = current.trusted.associateBy { it.name }
        check(trusted.size == current.trusted.size && expected.containsAll(trusted.keys)) { "Trusted shared history missing" }
        val found = linkedMapOf<String, SharedVerifiedRecordV1>()
        var remaining = SHOPPING_V2_BYTES
        for (name in expected.sorted()) {
            val record = exactRead(current, name, remaining.toInt())
            check(trusted[name]?.matches(record) != false) { "Trusted shared record mutated" }
            found[name] = record
            remaining -= record.size
        }
        val pending = current.pending.associateBy { it.filename }
        check(pending.size == current.pending.size && pending.size <= SHOPPING_V2_LIMIT)
        val wanted = pending.mapValues { (name, op) ->
            check(op.spaceId == room.toString()) { "Pending operation belongs to another room" }
            SharedVerifiedRecordV1(name, current.binding.actor, op.json().encodeToByteArray(throwOnInvalidSequence = true))
        }
        for ((name, record) in wanted) {
            val existing = found[name]
            if (existing != null) check(record.matches(existing)) { "Shared operation identity collision" }
            else remaining -= record.size
        }
        check(remaining >= 0 && (expected + wanted.keys).size <= SHOPPING_V2_LIMIT) { "Shared history limit reached" }
        // Validate the complete causal union before any remote side effect; pending parents must publish first.
        val accepted = ShoppingReplica(room.toString(), found.values.map { it.decode(room) })
        val combined = accepted.ordered + pending.values
        val replica = ShoppingReplica(room.toString(), combined)
        check(inventory(current) == expected) { "Shared inventory changed before writes" }
        for (op in replica.ordered) {
            val next = wanted[op.filename] ?: continue
            if (op.filename in found) continue
            guard(current, SharedListAction.APPEND)
            when (transport.createOnly(op.filename, next.bytes())) {
                SharedCreateResultV1.CREATED, SharedCreateResultV1.EXISTS, SharedCreateResultV1.UNKNOWN -> {
                    guard(current, SharedListAction.APPEND)
                    val received = exactRead(current, op.filename, next.size)
                    check(next.matches(received)) { "Shared publication not confirmed" }
                    found[op.filename] = received
                }
            }
        }
        // A complete re-inventory plus exact byte/author comparison brackets the accepted snapshot.
        check(inventory(current) == found.keys) { "Shared inventory changed during exchange" }
        for ((name, record) in found)
            check(record.matches(exactRead(current, name, record.size))) { "Shared object changed during exchange" }
        check(inventory(current) == found.keys) { "Shared inventory changed during verification" }
        guard(current, required)
        val receipt = SharedDurableReceiptV1(current.binding, current.revision, found.values.toList(),
            replica.ordered.mapNotNull { op -> found[op.filename]?.takeIf {
                it.author != current.binding.actor && it.name !in trusted
            } }, pending.values.mapTo(linkedSetOf()) { it.id })
        check(journal.commit(receipt)) { "Shared receipt compare-and-set rejected" }
        return receipt
    }
}
