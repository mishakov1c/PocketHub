// SPDX-License-Identifier: GPL-3.0-only
package dev.mishakov.pockethub.workout

import android.util.JsonReader
import android.util.JsonToken
import org.json.JSONArray
import org.json.JSONObject
import java.io.StringReader

internal enum class StandardExercise(val wireKey: String, val id: String) {
    PUSH_UP("push-up", "2028951a-b3f1-5a68-b17c-a7762225e800"),
    PULL_UP("pull-up", "121e94bf-13ca-5c63-b619-5ed125d7d9fa"),
    SQUAT("squat", "1a3aaf70-fae9-58f8-897c-f7a6daf69ff8");
    companion object {
        val ids = entries.mapTo(hashSetOf()) { it.id }
    }
}

internal const val EXERCISE_ALIAS_DIRECTORY = "workout-exercise-alias-v1"
internal const val MAX_ALIAS_FILE = 4096
internal const val MAX_ALIAS_FILES = 4096
internal const val MAX_ALIAS_BYTES = 16 * 1024 * 1024
internal const val MAX_ALIAS_HEADS = 64
private const val NIL_ID = "00000000-0000-0000-0000-000000000000"
private val idSyntax = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
internal fun validExerciseAliasId(value: String) = value != NIL_ID && idSyntax.matches(value)
internal fun exerciseAliasName(event: String) = "pha1-" + event + ".json"
internal fun isExerciseAliasFile(name: String): Boolean =
    name.startsWith("pha1-") && name.endsWith(".json") &&
        validExerciseAliasId(name.removePrefix("pha1-").removeSuffix(".json"))

internal data class ExerciseAliasEvent(
    val space: String, val id: String, val source: String, val parents: List<String>, val target: String?
) {
    init {
        require(validExerciseAliasId(space) && validExerciseAliasId(id) && validExerciseAliasId(source))
        require(source !in StandardExercise.ids && source != target)
        require(target == null || validExerciseAliasId(target))
        require(parents.size <= MAX_ALIAS_HEADS && (target != null || parents.isNotEmpty()))
        require(parents.all { it != id && validExerciseAliasId(it) })
        require(parents.zipWithNext().all { (a, b) -> a < b })
    }

    fun encode(): String = JSONObject().put("schemaVersion", 1)
        .put("spaceId", space).put("eventId", id).put("legacyExerciseId", source)
        .put("parents", JSONArray(parents))
        .put("targetExerciseId", target ?: JSONObject.NULL).toString()

    companion object {
        fun decode(space: String, name: String, raw: String): ExerciseAliasEvent {
            require(isExerciseAliasFile(name) && raw.isNotEmpty())
            require(raw.encodeToByteArray(throwOnInvalidSequence = true).size <= MAX_ALIAS_FILE)
            JsonReader(StringReader(raw)).use { reader ->
                val seen = hashSetOf<String>()
                var actualSpace = ""; var id = ""; var source = ""; var target: String? = null
                val parents = mutableListOf<String>()
                fun strictString(): String {
                    require(reader.peek() == JsonToken.STRING)
                    return reader.nextString()
                }
                reader.beginObject()
                while (reader.hasNext()) {
                    val key = reader.nextName()
                    require(seen.add(key))
                    when (key) {
                        "schemaVersion" -> {
                            require(reader.peek() == JsonToken.NUMBER && reader.nextString() == "1")
                        }
                        "spaceId" -> actualSpace = strictString()
                        "eventId" -> id = strictString()
                        "legacyExerciseId" -> source = strictString()
                        "parents" -> {
                            reader.beginArray()
                            while (reader.hasNext()) {
                                require(parents.size < MAX_ALIAS_HEADS)
                                parents += strictString()
                            }
                            reader.endArray()
                        }
                        "targetExerciseId" -> if (reader.peek() == JsonToken.NULL) reader.nextNull()
                            else target = strictString()
                        else -> error("Unknown alias field")
                    }
                }
                reader.endObject()
                require(seen.size == 6 && reader.peek() == JsonToken.END_DOCUMENT)
                require(actualSpace == space && exerciseAliasName(id) == name)
                return ExerciseAliasEvent(actualSpace, id, source, parents.toList(), target)
            }
        }
    }
}

internal enum class AliasResolution { SEPARATE, LINKED, CONFLICT, CYCLE, UNKNOWN_TARGET }
internal data class EffectiveExercise(val id: String, val reason: AliasResolution)

internal class ExerciseAliasGraph(space: String, inventory: Iterable<Pair<String, String>>) {
    private val heads: Map<String, List<ExerciseAliasEvent>>
    init {
        require(validExerciseAliasId(space))
        val records = linkedMapOf<String, Pair<String, ExerciseAliasEvent>>()
        var count = 0
        var totalBytes = 0L
        for ((name, body) in inventory) {
            require(++count <= MAX_ALIAS_FILES)
            totalBytes += body.encodeToByteArray(throwOnInvalidSequence = true).size
            require(totalBytes <= MAX_ALIAS_BYTES)
            val decoded = ExerciseAliasEvent.decode(space, name, body)
            val previous = records.putIfAbsent(decoded.id, body to decoded)
            require(previous == null || previous.first == body)
        }
        val next = hashMapOf<String, MutableList<String>>()
        val incoming = hashMapOf<String, Int>()
        val pending = ArrayDeque<String>()
        val superseded = hashSetOf<String>()
        for ((_, item) in records.values) {
            incoming[item.id] = item.parents.size
            if (item.parents.isEmpty()) pending.addLast(item.id)
            for (parent in item.parents) {
                require(records[parent]?.second?.source == item.source)
                superseded += parent
                next.getOrPut(parent) { mutableListOf() }.add(item.id)
            }
        }
        var visited = 0
        while (pending.isNotEmpty()) {
            visited++
            for (child in next[pending.removeFirst()].orEmpty()) {
                val left = incoming.getValue(child) - 1
                incoming[child] = left
                if (left == 0) pending.addLast(child)
            }
        }
        require(visited == records.size)
        heads = records.values.map { it.second }.filter { it.id !in superseded }
            .groupBy { it.source }.mapValues { (_, candidates) ->
                require(candidates.size <= MAX_ALIAS_HEADS)
                candidates.sortedBy { it.id }
            }
    }

    fun heads(source: String): List<ExerciseAliasEvent> = heads[source].orEmpty()
    fun resolve(source: String, known: Set<String>): EffectiveExercise {
        val visited = hashSetOf<String>()
        var cursor = source
        while (true) {
            val group = heads(cursor)
            if (group.isEmpty()) break
            if (!visited.add(cursor)) return EffectiveExercise(source, AliasResolution.CYCLE)
            val target = group.first().target
            if (group.any { it.target != target }) return EffectiveExercise(source, AliasResolution.CONFLICT)
            if (target == null) break
            if (target !in StandardExercise.ids && target !in known)
                return EffectiveExercise(source, AliasResolution.UNKNOWN_TARGET)
            cursor = target
        }
        return EffectiveExercise(cursor, if (cursor == source) AliasResolution.SEPARATE else AliasResolution.LINKED)
    }
}
