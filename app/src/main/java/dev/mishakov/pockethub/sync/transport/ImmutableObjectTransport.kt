package dev.mishakov.pockethub.sync.transport

import dev.mishakov.pockethub.sync.SyncChange
import dev.mishakov.pockethub.sync.SyncEnvelope
import dev.mishakov.pockethub.sync.SyncRevision
import dev.mishakov.pockethub.sync.SyncTransport
import dev.mishakov.pockethub.sync.validateWireFields
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import org.json.JSONObject

/**
 * Provider-specific implementation owns the authenticated folder and its
 * conditional-write primitive. No provider may silently replace an object.
 */
internal interface ImmutableObjectStore {
    suspend fun listNames(): List<String>
    suspend fun read(name: String): String
    suspend fun readForVerification(name: String): String = read(name)
    /** Return after a create-only attempt, whether newly created or already present. */
    suspend fun createIfAbsent(name: String, content: String)
}

/** Stable wire format shared by both WebDAV and REST providers. */
internal object SyncWire {
    private val format = Regex("ph1-[0-9a-f]{64}-[1-9][0-9]*\\.json")
    fun isChangeName(name: String): Boolean = format.matches(name)

    fun name(revision: SyncRevision): String {
        val hash = MessageDigest.getInstance("SHA-256")
            .digest(revision.deviceId.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 255) }
        return "ph1-$hash-${revision.counter}.json"
    }

    fun encode(envelope: SyncEnvelope): String = JSONObject()
        .put("collection", envelope.collection)
        .put("recordId", envelope.change.recordId)
        .put("deviceId", envelope.revision.deviceId)
        .put("counter", envelope.revision.counter)
        .put("schemaVersion", envelope.change.schemaVersion)
        .put("payload", envelope.change.payload ?: JSONObject.NULL)
        .toString()

    fun decode(name: String, content: String): SyncEnvelope {
        validateWireFields(content, setOf("collection", "recordId", "deviceId", "counter", "schemaVersion", "payload"))
        val json = JSONObject(content)
        val counter = when (val value = json.get("counter")) {
            is Int -> value.toLong()
            is Long -> value
            else -> throw IllegalArgumentException("Invalid revision counter")
        }
        val envelope = SyncEnvelope(
            json.get("collection") as String,
            SyncChange(
                json.get("recordId") as String,
                SyncRevision(counter, json.get("deviceId") as String),
                json.get("payload").takeUnless { it == JSONObject.NULL } as String?,
                json.get("schemaVersion") as Int
            )
        )
        require(SyncWire.name(envelope.revision) == name) { "Object name does not match revision" }
        return envelope
    }
}

/** A successful upload requires exact read-back, even after an existing-object response. */
internal class ImmutableObjectTransport(private val store: ImmutableObjectStore, private val cacheDirectory: java.io.File? = null) : SyncTransport {
    override suspend fun readAll(): List<SyncEnvelope> = readListed(store.listNames())

    /** [listing] must be a freshly fetched, complete inventory from this store. */
    suspend fun readListed(listing: List<String>, spaceId: String? = null, migration: Boolean = false): List<SyncEnvelope> = coroutineScope {
        val names = listing.filter { it.startsWith("ph1-") }
        require(names.toSet().size == names.size) { "Duplicate immutable object name" }
        transferCount("found", names.size)
        require(names.all(SyncWire::isChangeName)) { "Invalid sync object name" }

        // Bound active requests, not just the thread count. Overlap independent
        // reads in a short execution window without skipping history, trusting
        // stale data or opening a coroutine per item in an unbounded inventory.
        val cache = if (store is ValidatedInventoryStore && cacheDirectory != null && spaceId != null)
            withContext(Dispatchers.IO) { ReminderHistoryCache(cacheDirectory, spaceId, store) } else null
        cache?.checkInventory(names.toSet())
        val result = ArrayList<SyncEnvelope>(names.size)
        try {
            for (batch in names.chunked(3)) {
                // Wait for cancelled siblings before saving any verified partial progress.
                result += coroutineScope {
                    batch.map { name ->
                        async {
                            suspend fun readOne(): SyncEnvelope = cache?.read(name) ?: run {
                                val body = store.read(name)
                                transferCount("downloaded")
                                SyncWire.decode(name, body)
                            }
                            // One-time migration can read hundreds of legacy files with no
                            // validators. Retry the failed object, never replay the successful
                            // prefix. Do not retry malformed bodies or changed strong validators.
                            var attempt = 1
                            while (true) {
                                try { return@async readOne() }
                                catch (error: java.io.IOException) {
                                    val transient = error is java.net.SocketTimeoutException ||
                                        error.message == "Cloud request failed" ||
                                        error is SyncHttpStatusException &&
                                            (error.status == 408 || error.status == 429 || error.status in 500..599)
                                    if (!migration || !transient || attempt >= 3) throw error
                                    delay(500L * attempt++)
                                }
                            }
                            @Suppress("UNREACHABLE_CODE")
                            error("Unreachable retry state")
                        }
                    }.awaitAll()
                }
            }
            result
        } finally {
            if (cache != null) withContext(NonCancellable + Dispatchers.IO) { cache.flush() }
        }
    }

    override suspend fun putImmutable(envelope: SyncEnvelope) {
        val name = SyncWire.name(envelope.revision)
        store.createIfAbsent(name, SyncWire.encode(envelope))
        verifyExisting(envelope)
    }

    override suspend fun verifyExisting(envelope: SyncEnvelope) {
        val name = SyncWire.name(envelope.revision)
        transferCount("verify", 0)
        require(SyncWire.decode(name, store.readForVerification(name)) == envelope) {
            "Conflicting immutable object"
        }
    }
}
