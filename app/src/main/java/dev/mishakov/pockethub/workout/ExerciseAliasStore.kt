// SPDX-License-Identifier: GPL-3.0-only
package dev.mishakov.pockethub.workout

import java.io.File
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener

internal const val LOCAL_ALIAS_SPACE = "00000000-0000-4000-8000-000000000001"
private const val MAX_CACHE_BYTES = MAX_ALIAS_BYTES * 2 + 4 * 1024 * 1024

internal data class AliasScope(val space: String, val key: String) {
    init {
        require(validExerciseAliasId(space) && (key == "local" || key.matches(Regex("[0-9a-f]{64}"))))
    }
    companion object {
        val local = AliasScope(LOCAL_ALIAS_SPACE, "local")
        fun bound(binding: WorkoutBinding): AliasScope = AliasScope(binding.space,
            binding.scope)
    }
}

internal data class NamedExerciseIdentity(val id: String, val label: String)
internal data class AliasProfile(
    val journal: String,
    val entries: List<AliasCacheEntry>,
    val catalog: List<NamedExerciseIdentity>
)

internal data class WorkoutAliasReview(
    val scope: AliasScope,
    val profile: AliasProfile,
    val graph: ExerciseAliasGraph,
    val provider: String?,
    val editable: Boolean
)

internal class ExerciseAliasStore(private val workouts: WorkoutStore, private val scope: AliasScope) {
    private fun file(folder: File) = File(folder, "exercise-aliases-v1-" + scope.key + ".json")
    private fun catalog(root: JSONObject): List<NamedExerciseIdentity> {
        val exercises = root.getJSONArray("exercises")
        return (0 until exercises.length()).map { index ->
            val entry = exercises.getJSONObject(index)
            NamedExerciseIdentity(entry.getString("id").lowercase(java.util.Locale.ROOT), entry.getString("name"))
        }.filter { validExerciseAliasId(it.id) }
    }

    private fun graph(entries: List<AliasCacheEntry>) =
        ExerciseAliasGraph(scope.space, entries.map { it.name to it.body })

    private fun read(folder: File): List<AliasCacheEntry> {
        val path = file(folder).toPath()
        val size = try { Files.size(path) } catch (_: NoSuchFileException) { return emptyList() }
        require(size in 1L..MAX_CACHE_BYTES.toLong())
        val bytes = Files.readAllBytes(path)
        require(bytes.size.toLong() == size)
        val parser = JSONTokener(bytes.decodeToString(throwOnInvalidSequence = true))
        val parsed = parser.nextValue() as JSONObject
        require(parser.nextClean() == '\u0000' && parsed.get("version") == 1 &&
            parsed.getString("spaceId") == scope.space && parsed.getString("binding") == scope.key)
        val rows = parsed.getJSONArray("events")
        require(rows.length() <= MAX_ALIAS_FILES)
        val entries = (0 until rows.length()).map {
            val item = rows.getJSONObject(it)
            AliasCacheEntry(item.get("name") as String, item.get("body") as String, item.get("confirmed") as Boolean)
        }
        require(entries.map { it.name }.toSet().size == entries.size)
        graph(entries)
        return entries
    }

    private fun encode(entries: List<AliasCacheEntry>): ByteArray {
        require(entries.map { it.name }.toSet().size == entries.size)
        graph(entries)
        val rows = JSONArray()
        entries.forEach { item ->
            rows.put(JSONObject().put("name", item.name).put("body", item.body).put("confirmed", item.confirmed))
        }
        return JSONObject().put("version", 1).put("spaceId", scope.space).put("binding", scope.key)
            .put("events", rows).toString().encodeToByteArray().also { require(it.size <= MAX_CACHE_BYTES) }
    }

    suspend fun snapshot(): AliasProfile = workouts.withAliasFiles { folder, journal, _ ->
        AliasProfile(journal.toString(), read(folder), catalog(journal))
    }

    suspend fun applyRemote(expected: AliasProfile, next: List<AliasCacheEntry>) {
        require(scope != AliasScope.local && next.all { it.confirmed })
        workouts.withAliasFiles(expected.journal) { folder, _, save ->
            val saved = read(folder)
            if (saved != expected.entries) throw WorkoutChanged()
            if (next != saved) save(file(folder), encode(next))
        }
    }

    suspend fun recordUserChoice(
        source: String, target: String?, displayedHeads: List<String>, expected: String? = null
    ): Boolean =
        workouts.withAliasFiles(expected) { folder, journal, save ->
            val known = catalog(journal).mapTo(hashSetOf()) { it.id }
            require(source in known && source !in StandardExercise.ids)
            require(target == null || target in StandardExercise.ids || target in known)
            require(source != target)
            val current = read(folder)
            val existing = graph(current).heads(source)
            if (displayedHeads != existing.map { it.id }) throw WorkoutChanged()
            if ((target == null && existing.isEmpty()) || (existing.isNotEmpty() && existing.all { it.target == target }))
                return@withAliasFiles false
            val item = ExerciseAliasEvent(scope.space, UUID.randomUUID().toString(), source, displayedHeads, target)
            val next = current + AliasCacheEntry(exerciseAliasName(item.id), item.encode(), confirmed = false)
            if (target != null) require(graph(next).resolve(source, known).reason == AliasResolution.LINKED)
            save(file(folder), encode(next))
            true
        }

    fun graphOf(snapshot: AliasProfile): ExerciseAliasGraph = graph(snapshot.entries)
}
