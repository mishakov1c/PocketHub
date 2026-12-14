package dev.mishakov.pockethub.workout

import android.content.Context
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.StandardCopyOption
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener

internal class WorkoutChanged : IllegalStateException()
internal class UnsupportedJournal : IllegalStateException()
internal class JournalFull : IOException()

/** Private, single-process store. No access to reminder storage, jobs, credentials or backup. */
internal class WorkoutStore(private val file: File) {
    constructor(context: Context) : this(File(context.noBackupFilesDir, "workouts-v1.json"))

    companion object {
        private val lock = Any()
        private const val MAX_BYTES = 4L * 1024 * 1024
    }

    suspend fun load(): List<Workout> = transaction()

    suspend fun save(draft: WorkoutDraft): List<Workout> = transaction { root, records ->
        require(draft.valid)
        val index = records.indexOfFirst { it.id == draft.id }
        val old = records.getOrNull(index)
        if (old?.updatedAtUtc != draft.originalStamp) throw WorkoutChanged()
        val timestamp = Instant.now().let { now ->
            if (old != null && now <= old.updatedAtUtc) old.updatedAtUtc.plusMillis(1) else now
        }
        val workouts = root.getJSONArray("workouts")
        val item = if (old == null) JSONObject() else workouts.getJSONObject(index)
        val previous = item.optJSONArray("entries")
        val catalog = root.getJSONArray("exercises")
        val entries = JSONArray()
        for (row in draft.rows) {
            val name = row.name.trim()
            val source = row.originalIndex?.let { previous?.getJSONObject(it) }
            val exerciseId = if (source != null && source.getString("nameAtTime").equals(name, true)) {
                source.getString("exerciseId")
            } else {
                catalog.exerciseId(name)
            }
            // Preserve additive v1 fields on edited objects, including individual sets.
            val same = source?.takeIf { it.getString("exerciseId") == exerciseId }
            val entry = if (same == null) JSONObject() else JSONObject(same.toString())
            val before = same?.getJSONArray("sets")
            val sets = JSONArray()
            val grams = loadGrams(row.weight)
            row.repetitions.forEachIndexed { offset, input ->
                val set = before?.optJSONObject(row.firstSet + offset) ?: JSONObject()
                sets.put(set.put("reps", requireNotNull(repCount(input)))
                    .put("weightGrams", grams ?: JSONObject.NULL))
            }
            entries.put(entry.put("exerciseId", exerciseId).put("nameAtTime", name).put("sets", sets))
        }
        item.put("id", draft.id.toString()).put("localDate", draft.localDate.toString())
            .put("updatedAtUtc", timestamp.toString()).put("entries", entries)
        if (old == null) workouts.put(item)
    }

    suspend fun delete(workout: Workout): List<Workout> = transaction { root, records ->
        val index = records.indexOfFirst { it.id == workout.id }
        if (records.getOrNull(index)?.updatedAtUtc != workout.updatedAtUtc) throw WorkoutChanged()
        root.getJSONArray("workouts").remove(index)
    }

    private suspend fun transaction(
        change: ((JSONObject, List<Workout>) -> Unit)? = null
    ): List<Workout> = withContext(Dispatchers.IO) {
        synchronized(lock) {
            val root = read()
            val records = root.records()
            val result = if (change == null) records else {
                change(root, records)
                val updated = root.records()
                replace(root)
                updated
            }
            // Stable ordering on the same day. Editing an older workout does not make it the latest.
            result.asReversed().sortedByDescending { it.localDate }
        }
    }

    private fun read(): JSONObject {
        val path = file.toPath()
        val size = try { Files.size(path) } catch (_: NoSuchFileException) {
            return JSONObject().put("schemaVersion", 1).put("exercises", JSONArray()).put("workouts", JSONArray())
        }
        if (size > MAX_BYTES) throw JournalFull()
        val parser = JSONTokener(Files.readAllBytes(path).decodeToString(throwOnInvalidSequence = true))
        val root = parser.nextValue() as JSONObject
        require(parser.nextClean() == '\u0000')
        if (root.get("schemaVersion") != 1) throw UnsupportedJournal()
        return root
    }

    private fun replace(root: JSONObject) {
        val bytes = root.toString().encodeToByteArray()
        if (bytes.size > MAX_BYTES) throw JournalFull()
        val temp = File.createTempFile("workout-", ".tmp", requireNotNull(file.parentFile))
        try {
            FileOutputStream(temp).use { it.write(bytes); it.fd.sync() }
            Files.move(temp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            temp.delete()
        }
    }
}

private fun JSONArray.exerciseId(name: String): String {
    repeat(length()) { i ->
        val exercise = getJSONObject(i)
        if (exercise.getString("name").equals(name, ignoreCase = true)) return exercise.getString("id")
    }
    val id = UUID.randomUUID().toString()
    put(JSONObject().put("id", id).put("name", name))
    return id
}

private fun JSONObject.uuid(key: String): UUID {
    val raw = get(key) as String
    return UUID.fromString(raw).also { require(it.toString().equals(raw, ignoreCase = true)) }
}

private inline fun <T> JSONObject.rows(key: String, read: (JSONObject) -> T): List<T> {
    val array = getJSONArray(key)
    return List(array.length()) { read(array.getJSONObject(it)) }
}

private fun JSONObject.records(): List<Workout> {
    val exercises = rows("exercises") { exercise ->
        require(validExerciseName(exercise.get("name") as String))
        exercise.uuid("id")
    }
    val ids = exercises.toSet()
    require(ids.size == exercises.size)
    val seen = hashSetOf<UUID>()
    return rows("workouts") { item ->
        val id = item.uuid("id")
        require(seen.add(id))
        val entries = item.rows("entries") { entry ->
            val exerciseId = entry.uuid("exerciseId")
            require(exerciseId in ids)
            val sets = entry.rows("sets") { set ->
                val weight = if (set.isNull("weightGrams")) null else set.get("weightGrams") as Int
                WorkoutSet(set.get("reps") as Int, weight)
            }
            WorkoutEntry(exerciseId, entry.get("nameAtTime") as String, sets)
        }
        Workout(id, LocalDate.parse(item.getString("localDate")), Instant.parse(item.getString("updatedAtUtc")), entries)
    }
}
