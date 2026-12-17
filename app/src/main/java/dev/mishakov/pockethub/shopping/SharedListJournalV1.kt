package dev.mishakov.pockethub.shopping

import android.util.AtomicFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.util.Base64
import java.util.UUID

/** Dedicated per-profile storage. Supply an app-owned, non-backed-up profile directory. */
internal class SharedListJournalV1(
    profileDirectory: File,
    private val pin: SharedListBindingV1,
    private val activeCredentialGeneration: () -> String?
) : SharedExchangeJournalV1 {
    private val directory = File(profileDirectory.canonicalFile, "SharedLists-v1")
    private val storage = AtomicFile(File(directory, "journal.json"))
    private val gate = File(directory, "journal.lock")

    private class State(
        var revision: Long = 1,
        var revoked: Boolean = false,
        var baseline: Boolean = false,
        val trusted: MutableMap<String, SharedVerifiedRecordV1> = linkedMapOf(),
        val pending: MutableMap<String, ShoppingOperation> = linkedMapOf(),
        val arrivedAt: MutableMap<String, Long> = linkedMapOf()
    )

    /** A whole verified commit, not a raw op arrival, for calculating actually visible deltas. */
    internal data class NoticeBatch(
        val revision: Long,
        val before: ShoppingReplica,
        val after: ShoppingReplica,
        val records: List<SharedVerifiedRecordV1>
    )

    private val room get() = pin.expectedManifest.room
    private fun live() = activeCredentialGeneration() == pin.credentialGeneration
    private fun requireLive() { check(live()) { "Shared credential generation changed" } }
    private fun current(): State {
        requireLive()
        val s = load()
        check(!s.revoked) { "Shared journal revoked" }
        requireLive()
        return s
    }

    fun initialize(proof: SharedMountProofV1): Long = locked(create = true) {
        requireLive()
        check(pin.permits(proof.manifest, SharedListAction.READ, proof.observation)) { "Shared binding unverified" }
        check(!storage.baseFile.exists() && !File(storage.baseFile.path + ".bak").exists() &&
            !File(storage.baseFile.path + ".new").exists()) { "Shared journal already exists or needs recovery" }
        requireLive()
        save(State())
        1L
    }

    override suspend fun snapshot(): SharedExchangeSnapshotV1 = locked {
        val s = current()
        SharedExchangeSnapshotV1(pin, s.revision, s.trusted.values.toList(), s.pending.values.toList())
    }

    override suspend fun isCurrent(binding: SharedListBindingV1, revision: Long): Boolean = locked {
        if (pin != binding || !live()) return@locked false
        val s = load()
        !s.revoked && s.revision == revision && live()
    }

    fun queue(expectedRevision: Long, operation: ShoppingOperation): Long = locked {
        val s = current()
        check(s.revision == expectedRevision) { "Shared journal revision changed" }
        // Defensive round trip: caller may retain a reference to an op's otherwise mutable collection.
        val raw = operation.json().encodeToByteArray(throwOnInvalidSequence = true)
        check(raw.size.toLong() <= SHOPPING_V2_BYTES)
        val next = SharedVerifiedRecordV1(operation.filename, pin.actor, raw)
        val op = next.decode(room)
        s.trusted[op.filename]?.let {
            check(it.matches(next)) { "Shared operation identity conflict" }
            return@locked s.revision
        }
        s.pending[op.filename]?.let {
            check(it.json() == op.json()) { "Shared operation identity conflict" }
            return@locked s.revision
        }
        s.pending[op.filename] = op
        validate(s)
        s.revision = Math.incrementExact(s.revision)
        requireLive()
        save(s)
        s.revision
    }

    override suspend fun commit(receipt: SharedDurableReceiptV1): Boolean = locked {
        if (pin != receipt.binding || !live()) return@locked false
        val s = load()
        if (s.revoked || s.revision != receipt.expectedRevision) return@locked false
        val incoming = receipt.verified.associateBy { it.name }
        check(incoming.size == receipt.verified.size && incoming.size <= SHOPPING_V2_LIMIT)
        check(s.trusted.all { (name, old) -> incoming[name]?.matches(old) == true }) {
            "Shared receipt lost or changed anchored history"
        }
        for (id in receipt.acknowledgedIds) {
            val name = "phs2-$id.json"
            val pending = checkNotNull(s.pending[name]) { "Unknown pending acknowledgement" }
            val expected = SharedVerifiedRecordV1(name, pin.actor, pending.json().encodeToByteArray(throwOnInvalidSequence = true))
            check(incoming[name]?.matches(expected) == true) { "Shared acknowledgement is not exact" }
        }
        val new = incoming.filterKeys { it !in s.trusted }
        if (s.baseline && new.isEmpty() && receipt.acknowledgedIds.isEmpty()) return@locked live()
        s.revision = Math.incrementExact(s.revision)
        new.forEach { (name, record) ->
            s.trusted[name] = record
            s.arrivedAt[name] = if (s.baseline) s.revision else 0
        }
        s.pending.values.removeAll { it.id in receipt.acknowledgedIds }
        s.baseline = true
        validate(s)
        if (!live()) return@locked false
        save(s)
        true
    }

    fun noticeBatchesAfter(since: Long): List<NoticeBatch> = locked {
        val s = current()
        require(since in 0..s.revision)
        fun through(revision: Long) = ShoppingReplica(room.toString(),
            s.trusted.values.filter { s.arrivedAt.getValue(it.name) <= revision }.map { it.decode(room) })
        s.arrivedAt.entries.filter { it.value > since }.groupBy { it.value }.toSortedMap().map { (rev, names) ->
            NoticeBatch(rev, through(rev - 1), through(rev), names.map { s.trusted.getValue(it.key) })
        }
    }

    /** Stop all new snapshots/commits; keep verified records and pending edits on disk. */
    fun revoke() = locked {
        val s = load()
        if (!s.revoked) {
            s.revoked = true
            s.revision = Math.incrementExact(s.revision)
            save(s, requireActive = false)
        }
    }

    private fun validate(s: State) {
        check(s.trusted.size <= SHOPPING_V2_LIMIT && s.pending.size <= SHOPPING_V2_LIMIT)
        check(s.trusted.keys == s.arrivedAt.keys && s.arrivedAt.values.all { it in 0..s.revision })
        check(s.trusted.values.all { it.author != UUID(0L, 0L) })
        val known = s.trusted.values.map { it.decode(room) }
        ShoppingReplica(room.toString(), known)
        ShoppingReplica(room.toString(), known + s.pending.values)
    }

    private fun pinJson() = JSONObject().put("authority", pin.authority).put("folder", pin.folderIdentity)
        .put("account", pin.authenticatedAccountIdentity).put("generation", pin.credentialGeneration)
        .put("actor", pin.actor.toString()).put("room", room.toString())
        .put("epoch", pin.expectedManifest.epoch).put("owner", pin.expectedManifest.owner.toString())

    private fun load(): State {
        val obj = storage.openRead().use { stream ->
            check(stream.channel.size() in 1..MAX_BYTES) { "Oversized or empty shared journal" }
            JSONObject(stream.readBytes().decodeToString(throwOnInvalidSequence = true))
        }
        check(obj.getInt("v") == 1) { "Unsupported shared journal" }
        val expected = pinJson()
        val actual = obj.getJSONObject("pin")
        check(expected.keys().asSequence().all { actual.get(it) == expected.get(it) }) { "Shared binding changed" }
        val revision = obj.getLong("revision")
        check(revision > 0)
        val s = State(revision, obj.getBoolean("revoked"), obj.getBoolean("baseline"))
        val trusted = obj.getJSONArray("trusted")
        val pending = obj.getJSONArray("pending")
        check(trusted.length() <= SHOPPING_V2_LIMIT && pending.length() <= SHOPPING_V2_LIMIT)
        for (i in 0 until trusted.length()) {
            val row = trusted.getJSONObject(i)
            val name = row.getString("name")
            val text = row.getString("author")
            val author = UUID.fromString(text)
            check(author.toString() == text)
            check(s.trusted.put(name, SharedVerifiedRecordV1(name, author, bytes(row))) == null)
            s.arrivedAt[name] = row.getLong("at")
        }
        for (i in 0 until pending.length()) {
            val row = pending.getJSONObject(i)
            val name = row.getString("name")
            val op = SharedVerifiedRecordV1(name, pin.actor, bytes(row)).decode(room)
            check(s.pending.put(name, op) == null)
        }
        validate(s)
        return s
    }

    private fun bytes(row: JSONObject): ByteArray {
        val raw = Base64.getDecoder().decode(row.getString("bytes"))
        check(raw.size.toLong() in 1..SHOPPING_V2_BYTES)
        return raw
    }

    private fun save(s: State, requireActive: Boolean = true) {
        fun encoded(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)
        val body = JSONObject().put("v", 1).put("pin", pinJson()).put("revision", s.revision)
            .put("revoked", s.revoked).put("baseline", s.baseline)
            .put("trusted", JSONArray(s.trusted.values.map {
                JSONObject().put("name", it.name).put("author", it.author.toString())
                    .put("bytes", encoded(it.bytes())).put("at", s.arrivedAt.getValue(it.name))
            })).put("pending", JSONArray(s.pending.values.map {
                JSONObject().put("name", it.filename)
                    .put("bytes", encoded(it.json().encodeToByteArray(throwOnInvalidSequence = true)))
            })).toString().encodeToByteArray(throwOnInvalidSequence = true)
        check(body.size.toLong() <= MAX_BYTES) { "Shared journal limit reached" }
        val out = storage.startWrite()
        try {
            out.write(body)
            out.fd.sync()
            if (requireActive) requireLive()
        } catch (failure: Exception) {
            storage.failWrite(out)
            throw failure
        }
        storage.finishWrite(out)
        // AtomicFile can report some platform rename failures only in logcat. Fail before reporting success.
        check(storage.openRead().use { it.channel.size() == body.size.toLong() && it.readBytes().contentEquals(body) }) {
            "Shared journal write not confirmed"
        }
    }

    private fun <T> locked(create: Boolean = false, action: () -> T): T = synchronized(processGate) {
        if (create && !directory.isDirectory && !directory.mkdirs()) throw IOException("Cannot create shared journal directory")
        check(directory.isDirectory) { "Shared journal not initialized" }
        RandomAccessFile(gate, "rw").use { f ->
            val fileLock = f.channel.lock()
            try { action() } finally { fileLock.release() }
        }
    }

    private companion object {
        val processGate = Any()
        const val MAX_BYTES = 3 * SHOPPING_V2_BYTES + 2L * 1024 * 1024
    }
}
