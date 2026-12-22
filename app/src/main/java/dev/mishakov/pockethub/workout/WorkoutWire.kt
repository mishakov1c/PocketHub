package dev.mishakov.pockethub.workout

import android.util.JsonReader
import android.util.JsonToken
import java.io.StringReader
import java.math.BigDecimal
import java.security.MessageDigest
import java.time.OffsetDateTime
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

/**
 * Append-only, opt-in journal stream. The UUID of an event is unrelated to the
 * reminder Lamport clock. Never let a timestamp or a filename order choose a winner.
 */
internal const val EVENT_LIMIT = 4096
internal const val BYTE_LIMIT = 16 * 1024 * 1024
internal const val OBJECT_LIMIT = 1024 * 1024
private const val HEAD_LIMIT = 64
private val uuid = Regex("(?!00000000-0000-0000-0000-000000000000)[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
private val timestamp = Regex("""\d{4}-\d\d-\d\dT\d\d:\d\d:\d\d(?:\.\d{1,9})?Z""")
private val eventKeys = setOf("schemaVersion", "spaceId", "eventId", "workoutId", "parents", "workout")

internal fun workoutFileName(id: String): String {
    require(uuid.matches(id))
    return "phw1-$id.json"
}

internal fun isWorkoutFile(name: String): Boolean =
    name.length == 46 && name.startsWith("phw1-") && name.endsWith(".json") && uuid.matches(name.substring(5, 41))

internal fun digest(value: String): String {
    val bytes = MessageDigest.getInstance("SHA-256").digest(value.encodeToByteArray())
    return bytes.joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
}

private fun checkJson(reader: JsonReader, depth: Int) {
    require(depth <= 32)
    when (reader.peek()) {
        JsonToken.BEGIN_OBJECT -> {
            reader.beginObject()
            val keys = hashSetOf<String>()
            while (reader.hasNext()) {
                val key = reader.nextName()
                key.encodeToByteArray(throwOnInvalidSequence = true)
                require(key != "__type" && keys.add(key))
                checkJson(reader, depth + 1)
            }
            reader.endObject()
        }
        JsonToken.BEGIN_ARRAY -> {
            reader.beginArray()
            while (reader.hasNext()) checkJson(reader, depth + 1)
            reader.endArray()
        }
        JsonToken.NUMBER -> {
            // JSONObject may silently round unknown extension fields. Refuse lossy projections.
            val raw = reader.nextString()
            require(raw.length <= 64)
            if (raw.toLongOrNull() == null) {
                val parsed = raw.toDouble()
                require(parsed.isFinite() && BigDecimal(raw).compareTo(BigDecimal.valueOf(parsed)) == 0)
                require(JSONObject.numberToString(parsed) == raw)
            }
        }
        JsonToken.STRING -> reader.nextString().encodeToByteArray(throwOnInvalidSequence = true)
        JsonToken.BOOLEAN -> reader.nextBoolean()
        JsonToken.NULL -> reader.nextNull()
        else -> throw IllegalArgumentException("Invalid workout JSON")
    }
}

// Compare object keys structurally. Array order, unknown fields and per-set loads are significant.
internal fun canonical(value: Any): String = when (value) {
    is JSONObject -> value.keys().asSequence().toList().sorted().joinToString(",", "{", "}") {
        JSONObject.quote(it) + ":" + canonical(value.get(it))
    }
    is JSONArray -> (0 until value.length()).joinToString(",", "[", "]") { canonical(value.get(it)) }
    is String -> JSONObject.quote(value)
    is Number -> JSONObject.numberToString(value)
    is Boolean -> value.toString()
    else -> { require(value === JSONObject.NULL); "null" }
}

internal data class WorkoutEvent(
    val space: String, val id: String, val key: String, val parents: List<String>, val payload: String?
) {
    init {
        require(uuid.matches(space) && uuid.matches(id) && uuid.matches(key))
        require(parents.size <= HEAD_LIMIT && parents == parents.distinct().sorted())
        require(id !in parents && parents.all { uuid.matches(it) })
        require(payload != null || parents.isNotEmpty())
    }

    val name get() = workoutFileName(id)

    fun json(): JSONObject = JSONObject().put("schemaVersion", 1).put("spaceId", space)
        .put("eventId", id).put("workoutId", key).put("parents", JSONArray(parents))
        .put("workout", payload?.let { JSONObject(it) } ?: JSONObject.NULL)

    fun fingerprint() = digest(json().toString())

    companion object {
        fun create(space: String, key: String, parents: List<String>, value: JSONObject?): WorkoutEvent =
            WorkoutEvent(space, UUID.randomUUID().toString(), key, parents.sorted(), value?.let(::canonical)).also {
                // Outgoing records must satisfy exactly the same contract as incoming ones.
                require(decode(space, it.name, it.json().toString()) == it)
            }

        fun decode(space: String, name: String, body: String): WorkoutEvent {
            require(body.encodeToByteArray(throwOnInvalidSequence = true).size <= OBJECT_LIMIT)
            JsonReader(StringReader(body)).use { reader ->
                checkJson(reader, 0)
                require(reader.peek() == JsonToken.END_DOCUMENT)
            }
            val obj = JSONObject(body)
            require(obj.keys().asSequence().toSet() == eventKeys)
            require(obj.get("schemaVersion") == 1 && obj.get("spaceId") == space)
            val key = obj.get("workoutId") as String
            val id = obj.get("eventId") as String
            require(workoutFileName(id) == name)
            val raw = obj.getJSONArray("parents")
            val parents = List(raw.length()) { raw.get(it) as String }
            val payload = if (obj.isNull("workout")) null else obj.getJSONObject("workout").also { item ->
                require(item.get("id") == key && timestamp.matches(item.get("updatedAtUtc") as String))
                require(OffsetDateTime.parse(item.getString("updatedAtUtc")).year in 1..9999)
                require(item.get("localDate") is String)
                if (!item.isNull("restSeconds")) require((item.get("restSeconds") as Int) in 0..5999)
                val record = item.workoutRecord()
                require(record.localDate.year in 1..9999 && record.entries.size in 1..MAX_WORKOUT_ROWS)
                val rows = item.getJSONArray("entries")
                record.entries.forEachIndexed { index, row ->
                    require(uuid.matches(row.exerciseId.toString()))
                    require(rows.getJSONObject(index).get("exerciseId") == row.exerciseId.toString())
                    require(row.sets.size in 1..MAX_WORKOUT_SETS)
                }
            }
            return WorkoutEvent(space, id, key, parents, payload?.let(::canonical))
        }
    }
}

/** Validates the complete graph, not just its tips. No recursive traversal of untrusted data. */
internal class WorkoutGraph(events: List<WorkoutEvent>) {
    val byId = linkedMapOf<String, WorkoutEvent>()
    val heads: Map<String, List<WorkoutEvent>>
    val ordered: List<WorkoutEvent>

    init {
        var bytes = 0L
        for (event in events) {
            val existing = byId[event.id]
            if (existing != null) {
                require(existing == event)
                continue
            }
            val size = event.json().toString().encodeToByteArray().size
            bytes += size
            require(size <= OBJECT_LIMIT && bytes <= BYTE_LIMIT && byId.size < EVENT_LIMIT)
            byId[event.id] = event
        }
        val remaining = byId.mapValues { it.value.parents.size }.toMutableMap()
        val children = mutableMapOf<String, MutableList<String>>()
        for (event in byId.values) for (parent in event.parents) {
            val prior = requireNotNull(byId[parent])
            require(prior.space == event.space && prior.key == event.key)
            children.getOrPut(parent) { mutableListOf() }.add(event.id)
        }
        val queue = java.util.PriorityQueue<String>().apply { addAll(remaining.filterValues { it == 0 }.keys) }
        ordered = buildList {
            while (queue.isNotEmpty()) {
                val id = queue.remove()
                add(byId.getValue(id))
                for (next in children[id].orEmpty()) {
                    val count = remaining.getValue(next) - 1
                    remaining[next] = count
                    if (count == 0) queue.add(next)
                }
            }
        }
        require(ordered.size == byId.size)
        heads = byId.values.filterNot { it.id in children }.sortedBy { it.id }.groupBy { it.key }
        require(heads.values.all { it.size <= HEAD_LIMIT })
    }
}
