package dev.mishakov.pockethub.sync.transport

import android.util.JsonReader
import android.util.JsonToken
import java.io.StringReader
import dev.mishakov.pockethub.sync.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate

internal interface ReminderSnapshotDirectory : ImmutableObjectStore {
    suspend fun listIfPresent(): List<String>?
    suspend fun createFolder()
    suspend fun retire(name: String)
}

internal data class SnapshotKey(val owner: String, val seq: Long, val hash: String) {
    val name get() = "ph2-$owner-$seq-$hash.json"

    companion object {
        private val format = Regex("ph2-([0-9a-f]{64})-([1-9][0-9]{0,18})-([0-9a-f]{64})\\.json")
        fun parse(name: String): SnapshotKey {
            val match = requireNotNull(format.matchEntire(name)) { "Invalid snapshot filename" }
            val (owner, seq, hash) = match.destructured
            return SnapshotKey(owner, seq.toLong(), hash)
        }
        fun allows(name: String) = format.matches(name)
    }
}

internal data class ReminderSnapshot(
    val space: String,
    val writer: String,
    val seq: Long,
    val records: List<SyncEnvelope>,
    val seen: Map<String, Long>,
    val gate: InboxGate? = null
) {
    init {
        SyncSpaceIdentity(space)
        require(writer.isNotBlank() && writer.length <= 256 && seq > 0)
        require(seen.size <= 256 && seen.all { it.key.isNotBlank() && it.value > 0L })
        val reserved = writer.startsWith(InboxGate.CONTROL_PREFIX)
        if (reserved) {
            require(writer == InboxGate.controlWriter(space) && gate != null && records.isEmpty() && seen.isEmpty() &&
                !gate.ready && ((seq == 1L && gate.phase == "prepared") || (seq == 2L && gate.phase == "active")))
        } else if (gate != null) {
            require(gate.proof.isEmpty() && (gate.phase != "active" || !gate.ready))
        }
        val keys = hashSetOf<SyncRevision>()
        records.forEach {
            require(keys.add(it.revision))
            val change = it.change
            require(change.schemaVersion == 1 || gate?.phase == "active")
            when (it.collection) {
                ReminderSyncCollections.REMINDERS -> change.payload?.let { payload ->
                    ReminderSyncCodec.decode(change.recordId, payload, change.schemaVersion)
                    SeriesFieldMerge.revisions(change)
                }
                ReminderSyncCollections.OCCURRENCES -> change.payload?.let { payload ->
                    ReminderOccurrenceCodec.decode(change.recordId, payload, change.schemaVersion)
                }
                else -> throw IllegalArgumentException("Unsupported reminder collection")
            }
        }
    }

    fun encode(): String {
        val values = JSONArray()
        for (record in records) values.put(JSONObject(SyncWire.encode(record)))
        val clocks = JSONArray()
        seen.toSortedMap().forEach { (device, counter) ->
            clocks.put(JSONObject().put("device", device).put("counter", counter))
        }
        return JSONObject().put("v", if (gate == null) 2 else 3).put("space", space).put("writer", writer)
            .put("seq", seq).put("records", values).put("seen", clocks)
            .apply { gate?.let { put("gate", it.json()) } }.toString().also {
                require(it.toByteArray().size <= MAX_BYTES) { "Snapshot too large" }
            }
    }

    fun key(body: String) = SnapshotKey(historyDigest(writer), seq, historyDigest(body))

    companion object {
        const val FOLDER = "reminders-v2"
        private const val MAX_BYTES = 8 * 1024 * 1024
        private fun JSONObject.integer(key: String): Long = when (val value = get(key)) {
            is Int -> value.toLong()
            is Long -> value
            else -> throw IllegalArgumentException("Invalid snapshot counter")
        }

        // JSONObject otherwise discards duplicate fields, including a second
        // payload or revision inside an envelope, before SyncWire sees them.
        private fun verifyStructure(body: String) {
            JsonReader(StringReader(body)).use { reader ->
                fun checkFields(allowed: Set<String>) {
                    reader.beginObject()
                    val keys = mutableSetOf<String>()
                    while (reader.hasNext()) {
                        val key = reader.nextName()
                        require(key in allowed && keys.add(key))
                        reader.skipValue()
                    }
                    reader.endObject()
                    require(keys == allowed)
                }
                val record = setOf("collection", "recordId", "deviceId", "counter", "schemaVersion", "payload")
                val clock = setOf("device", "counter")
                val fields = mutableSetOf<String>()
                reader.beginObject()
                while (reader.hasNext()) {
                    val key = reader.nextName()
                    require(fields.add(key))
                    if (key == "records" || key == "seen") {
                        reader.beginArray()
                        while (reader.hasNext()) checkFields(if (key == "records") record else clock)
                        reader.endArray()
                    } else if (key == "gate") checkFields(setOf("id", "phase", "leader", "ready", "proof"))
                    else reader.skipValue()
                }
                reader.endObject()
                require(reader.peek() == JsonToken.END_DOCUMENT)
            }
        }

        fun decode(space: String, name: String, body: String): ReminderSnapshot {
            val key = SnapshotKey.parse(name)
            require(body.toByteArray().size <= MAX_BYTES && key.hash == historyDigest(body)) {
                "Invalid snapshot checksum"
            }
            verifyStructure(body)
            val json = JSONObject(body)
            val writer = json.get("writer") as String
            val version = json.get("v") as Int
            require(version == 2 || version == 3)
            require(json.keys().asSequence().toSet() == setOf("v", "space", "writer", "seq", "records", "seen") +
                if (version == 3) setOf("gate") else emptySet())
            val gate = if (version == 3) InboxGate.decode(json.getJSONObject("gate")) else null
            require(json.get("space") == space &&
                key.owner == historyDigest(writer) && json.integer("seq") == key.seq) {
                "Snapshot identity mismatch"
            }
            val clocks = json.getJSONArray("seen")
            val seen = mutableMapOf<String, Long>()
            for (i in 0 until clocks.length()) {
                val item = clocks.getJSONObject(i)
                require(item.length() == 2 && seen.put(item.get("device") as String, item.integer("counter")) == null)
            }
            val values = json.getJSONArray("records")
            val records = List(values.length()) { i ->
                val item = values.getJSONObject(i)
                val revision = SyncRevision(item.integer("counter"), item.get("deviceId") as String)
                SyncWire.decode(SyncWire.name(revision), item.toString(), allowSchema2 = gate?.phase == "active")
            }
            return ReminderSnapshot(space, writer, key.seq, records, seen, gate)
        }
    }
}

// Preserve the latest field-bearing version of each author. Independent field
// stamps may live on different devices. Tombstones are never inferred from absence.
internal fun compactReminderRecords(
    records: Collection<SyncEnvelope>,
    today: LocalDate,
    held: Set<String> = emptySet()
): List<SyncEnvelope> {
    val unique = linkedMapOf<SyncRevision, SyncEnvelope>()
    for (row in records) {
        val previous = unique.put(row.revision, row)
        require(previous == null || previous == row) { "Conflicting snapshot revision" }
    }
    val series = unique.values.filter { it.collection == ReminderSyncCollections.REMINDERS }
        .groupBy { it.change.recordId }
    val result = mutableListOf<SyncEnvelope>()
    val removed = hashSetOf<String>()
    val repeats = hashSetOf<String>()
    val legacyRepeats = hashSetOf<String>()
    for ((id, rows) in series) {
        val latest = rows.winningEnvelope()
        if (latest.change.isDeletion) {
            result.add(latest)
            removed.add(id)
        } else {
            val root=ReminderSyncCodec.decode(id, requireNotNull(latest.change.payload))
            if (root.repeat != "once") {
                repeats.add(id)
                if (root.scheduleEpoch == null) legacyRepeats.add(id)
            }
            result += rows.groupBy { it.revision.deviceId }.values.map { it.maxBy { row -> row.revision } }
        }
    }
    val lastClosed = mutableMapOf<String, Pair<String, List<SyncEnvelope>>>()
    val latestClosedSlot = mutableMapOf<String,String>()
    val occurrences = unique.values.filter { it.collection == ReminderSyncCollections.OCCURRENCES }
        .groupBy { it.change.recordId }
    for ((id, rows) in occurrences) {
        val latest = rows.winningEnvelope()
        val payload = latest.change.payload ?: rows.firstNotNullOfOrNull { it.change.payload }
        val slot = payload?.let { ReminderOccurrenceCodec.decode(id, it) }
        if (slot?.seriesId in removed) {
            rows.filter { it.change.isDeletion }.maxByOrNull { it.revision }?.let(result::add)
            continue
        }
        val perAuthor = currentOccurrenceVariants(rows)
        val proofRows = occurrenceProofWitnesses(rows)
        // A specific explicitly confirmed legacy closed slot carries its
        // observed terminal parent and a strictly newer same-terminal
        // witness. Retain this bounded proof even after a later slot
        // closes; otherwise a sparse old head can reopen the review.
        // A root deletion or an explicit different epoch retires the
        // old slot through the unchanged generation logic.
        val confirmed = if (slot?.seriesId in legacyRepeats)
            perAuthor.flatMap { confirmedLegacyTerminalHistory(it,rows).orEmpty() }.toSet()
        else emptySet()
        if (confirmed.isNotEmpty()) {
            result += (proofRows + confirmed)
            continue
        }
        val unresolvedTerminal = terminalOccurrence(latest) && perAuthor.any { !terminalBranchCovered(it,latest,rows) }
        if (slot != null && slot.seriesId in repeats && !latest.change.isDeletion &&
            slot.scheduleEpoch == null && slot.seriesId !in held && id !in held && slot.stateValue()?.isDeliverable == false &&
            slot.originalDateTime()!!.toLocalDate() < today &&
            (slot.effectiveDateTime()?.toLocalDate() ?: LocalDate.MIN) < today &&
            rows.none { row -> occurrenceOf(row)?.stateValue()?.isDeliverable == true }
        ) {
            // Preserve a bounded per-author witness only when the retained
            // latest closed slot cannot prove that the other author's action
            // is equivalent. Earlier whole slots still retire as before.
            val paths = perAuthor.filter(::terminalOccurrence).flatMap { winner ->
                perAuthor.flatMap { rival -> terminalBranchPath(rival,winner,rows).orEmpty() }
            }.toSet()
            val witnesses = (perAuthor.filter { row ->
                row == latest || !equivalentTerminalHistoryCovered(row,perAuthor,today)
            } + paths).distinct()
            val latestSlot=latestClosedSlot[slot.seriesId]
            if (latestSlot == null || latestSlot < slot.originalSlot) latestClosedSlot[slot.seriesId]=slot.originalSlot
            if (unresolvedTerminal) result += witnesses
            else {
                val old = lastClosed[slot.seriesId]
                if (old == null || old.first < slot.originalSlot) lastClosed[slot.seriesId] = slot.originalSlot to witnesses
            }
        } else {
            result += proofRows
        }
    }
    result += lastClosed.filter { (series,entry) -> latestClosedSlot[series] == entry.first }.values.flatMap { it.second }
    return result.sortedBy { it.revision }
}


internal fun snapshotDirectory(config: SyncConfig, http: SyncHttp = OkHttpSyncHttp(strictUtf8 = true)): ReminderSnapshotDirectory =
    when (config.provider) {
        SyncProvider.YANDEX -> YandexDiskObjectStore(
            config.folder + "/" + ReminderSnapshot.FOLDER, config.password, http, snapshots = true
        )
        else -> {
            val url = config.provider.folderUrl(config.folder).toHttpUrl().newBuilder()
                .addPathSegment(ReminderSnapshot.FOLDER).addPathSegment("").build()
            WebDavObjectStore(url.toString(), config.username, config.password, http, snapshots = true)
        }
    }
