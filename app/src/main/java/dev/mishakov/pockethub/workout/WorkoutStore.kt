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
internal class WorkoutStore(private val file: File, private val generation: (suspend () -> String?)? = null) {
    constructor(context: Context) : this(File(context.noBackupFilesDir, "workouts-v1.json"), {
        workoutGeneration(context)
    })

    companion object {
        private val lock = Any()
        private const val MAX_BYTES = 4L * 1024 * 1024
        // Keep the original user-data budget separate from opt-in bookkeeping/outbox space.
        private const val MAX_FILE_BYTES = MAX_BYTES * 3
    }

    suspend fun load(): List<Workout> = transaction()

    suspend fun save(draft: WorkoutDraft): List<Workout> = transaction { root, records ->
        require(draft.valid)
        val index = records.indexOfFirst { it.id == draft.id }
        val old = records.getOrNull(index)
        if (old?.updatedAtUtc != draft.originalStamp ||
            old?.sourceHash != draft.sourceHash) throw WorkoutChanged()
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
            val exerciseId = if (source == null && row.standard != null) {
                catalog.ensureStandard(row.standard, name)
            } else if (source == null && row.copiedExerciseId != null) {
                // Repeating a custom exercise must not select a namesake with a different ID.
                if (records.none { workout -> workout.entries.any {
                        it.exerciseId == row.copiedExerciseId && it.nameAtTime.trim() == name
                    } }) throw WorkoutChanged()
                row.copiedExerciseId.toString()
            } else if (source != null && source.getString("nameAtTime").equals(name, true)) {
                source.getString("exerciseId")
            } else {
                catalog.exerciseId(name)
            }
            // Preserve additive v1 fields on edited objects, including individual sets.
            val entry = if (source == null) JSONObject() else JSONObject(source.toString())
            val before = entry.optJSONArray("sets")
            val sets = JSONArray()
            row.repetitions.forEachIndexed { offset, input ->
                // The source offset travels with the cell, even after it moves left.
                val grams = loadGrams(row.weightAt(offset))
                val retained = row.setOrigins.getOrNull(offset)?.let { before?.getJSONObject(it) }
                val set = retained?.let { JSONObject(it.toString()) } ?: JSONObject()
                sets.put(set.put("reps", requireNotNull(repCount(input)))
                    .put("weightGrams", grams ?: JSONObject.NULL))
            }
            entries.put(entry.put("exerciseId", exerciseId).put("nameAtTime", name).put("sets", sets))
        }
        item.put("id", draft.id.toString()).put("localDate", draft.localDate.toString())
            .put("updatedAtUtc", timestamp.toString()).put("entries", entries)
        if (old == null) workouts.put(item) else protectJournal(".before-per-set-weight")
    }

    suspend fun delete(workout: Workout): List<Workout> {
        val epoch = when {
            generation == null -> null
            JSONObject(snapshot()).optJSONObject(SYNC_STATE)?.has("active") != true -> ""
            else -> generation.invoke().orEmpty()
        }
        return transaction { root, records ->
            val index = records.indexOfFirst { it.id == workout.id }
            if (records.getOrNull(index)?.sourceHash != workout.sourceHash || index < 0) throw WorkoutChanged()
            if (root.has(SYNC_STATE)) recordWorkoutDeletion(root, workout.id.toString(), epoch)
            root.getJSONArray("workouts").remove(index)
        }
    }

    /** Network calls never hold the journal lock. A changed snapshot invalidates a prepared merge. */
    internal suspend fun snapshot(): String = withContext(Dispatchers.IO) {
        synchronized(lock) { read().also { it.records() }.toString() }
    }

    internal suspend fun commit(expected: String, next: JSONObject, protect: Boolean = false) =
        withContext(Dispatchers.IO) {
            synchronized(lock) {
                val current = read()
                if (current.toString() != expected) throw WorkoutChanged()
                next.records()
                if (protect && current.getJSONArray("workouts").length() > 0) {
                    val backup = File(requireNotNull(file.parentFile), file.name + ".before-sync")
                    if (!backup.exists()) writeAtomic(backup, expected.encodeToByteArray())
                    require(backup.isFile && backup.length() > 0L)
                }
                replace(next)
            }
        }

    /** Protect the journal before the first effective identity change; don't rewrite any workout. */
    internal suspend fun <T> withAliasFiles(
        expectedJournal: String? = null,
        action: (File, JSONObject, (File, ByteArray) -> Unit) -> T
    ): T = withContext(Dispatchers.IO) {
        synchronized(lock) {
            val current = read()
            current.records()
            if (expectedJournal != null && current.toString() != expectedJournal) throw WorkoutChanged()
            action(requireNotNull(file.parentFile), current) { destination, bytes ->
                if (current.getJSONArray("workouts").length() != 0) {
                    protectJournal(".before-aliases")
                }
                writeAtomic(destination, bytes)
            }
        }
    }

    // Called only under the journal lock, before replacing existing user data.
    private fun protectJournal(suffix: String) {
        val backup = File(requireNotNull(file.parentFile), file.name + suffix)
        if (!backup.exists()) {
            val originalBytes = Files.readAllBytes(file.toPath())
            require(originalBytes.isNotEmpty() && originalBytes.size <= MAX_FILE_BYTES)
            writeAtomic(backup, originalBytes)
            require(Files.readAllBytes(backup.toPath()).contentEquals(originalBytes))
        } else {
            require(backup.isFile && backup.length() in 1L..MAX_FILE_BYTES.toLong())
            val original = JSONTokener(Files.readAllBytes(backup.toPath())
                .decodeToString(throwOnInvalidSequence = true))
            val preserved = original.nextValue() as JSONObject
            require(preserved.get("schemaVersion") == 1 && preserved.records().isNotEmpty() &&
                original.nextClean() == '\u0000')
        }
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
        if (size > MAX_FILE_BYTES) throw JournalFull()
        val parser = JSONTokener(Files.readAllBytes(path).decodeToString(throwOnInvalidSequence = true))
        val root = parser.nextValue() as JSONObject
        require(parser.nextClean() == '\u0000')
        if (root.get("schemaVersion") != 1) throw UnsupportedJournal()
        if (size > MAX_BYTES && root.userBytes() > MAX_BYTES) throw JournalFull()
        return root
    }

    private fun JSONObject.userBytes(): Int {
        val user = JSONObject()
        keys().forEach { key -> if (key != SYNC_STATE) user.put(key, get(key)) }
        return user.toString().encodeToByteArray().size
    }

    private fun replace(root: JSONObject) {
        val bytes = root.toString().encodeToByteArray()
        if (bytes.size > MAX_FILE_BYTES || (bytes.size > MAX_BYTES && root.userBytes() > MAX_BYTES)) throw JournalFull()
        writeAtomic(file, bytes)
    }

    private fun writeAtomic(target: File, bytes: ByteArray) {
        val temp = File.createTempFile("workout-", ".tmp", requireNotNull(file.parentFile))
        try {
            FileOutputStream(temp).use { it.write(bytes); it.fd.sync() }
            Files.move(temp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            temp.delete()
        }
    }
}

private fun JSONArray.ensureStandard(standard: StandardExercise, label: String): String {
    repeat(length()) { index ->
        val current = getJSONObject(index).getString("id")
        if (current.equals(standard.id, ignoreCase = true)) return current
    }
    put(JSONObject().put("id", standard.id).put("name", label))
    return standard.id
}

private fun JSONArray.exerciseId(name: String): String {
    repeat(length()) { i ->
        val exercise = getJSONObject(i)
        val id = exercise.getString("id")
        if (id.lowercase(java.util.Locale.ROOT) !in StandardExercise.ids &&
            exercise.getString("name").equals(name, ignoreCase = true)) return id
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
        item.workoutRecord().also { record ->
            require(seen.add(record.id) && record.entries.all { it.exerciseId in ids })
        }
    }
}

internal fun JSONObject.workoutRecord(): Workout {
    val entries = rows("entries") { entry ->
        val sets = entry.rows("sets") { set ->
            val weight = if (set.isNull("weightGrams")) null else set.get("weightGrams") as Int
            WorkoutSet(set.get("reps") as Int, weight)
        }
        WorkoutEntry(entry.uuid("exerciseId"), entry.get("nameAtTime") as String, sets)
    }
    return Workout(uuid("id"), LocalDate.parse(getString("localDate")), Instant.parse(getString("updatedAtUtc")),
        entries, digest(toString()), opt("restSeconds") as? Int)
}
