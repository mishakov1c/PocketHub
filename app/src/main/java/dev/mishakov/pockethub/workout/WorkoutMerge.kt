package dev.mishakov.pockethub.workout

import org.json.JSONArray
import org.json.JSONObject

/** All private state lives in the same atomic document as the records. Never serialize it to a provider. */
internal const val SYNC_STATE = "_workoutCloud"
internal data class WorkoutBinding(val space: String, val profile: String, val generation: String) {
    // Reconnecting to an account with a copied marker must not replay a different outbox.
    val scope = digest(listOf(space, profile, generation).joinToString("") { it.length.toString() + ":" + it })
}
internal data class WorkoutConflict(val variants: List<WorkoutEvent>, val local: List<String>) {
    val key: String get() = variants.first().key
}
internal data class WorkoutChoice(val conflict: WorkoutConflict, val eventId: String)
internal data class WorkoutSyncStatus(val enabled: Boolean, val conflicts: Int = 0, val pending: Int = 0)
internal class IncompleteWorkoutHistory : IllegalStateException()

private fun JSONObject.ids(key: String): List<String> {
    if (!has(key)) return emptyList()
    val array = getJSONArray(key)
    return List(array.length()) { array.get(it) as String }
}

private fun JSONObject.metadata(): JSONObject? {
    if (!has(SYNC_STATE)) return null
    return getJSONObject(SYNC_STATE).also {
        if (it.get("schemaVersion") != 1) throw UnsupportedJournal()
    }
}

internal fun JSONObject.syncStatus(binding: WorkoutBinding?): WorkoutSyncStatus {
    val cloud = metadata()
    if (binding == null || cloud == null || cloud.optString("active") != binding.scope ||
        cloud.optString("generation") != binding.generation) return WorkoutSyncStatus(false)
    val profile = cloud.getJSONObject("spaces").getJSONObject(binding.scope)
    require(profile.get("spaceId") == binding.space)
    return WorkoutSyncStatus(true, profile.getInt("conflicts"), profile.getJSONArray("pending").length())
}

internal fun JSONObject.disableWorkoutSync() {
    metadata()?.apply { remove("active"); remove("generation") }
}

/** A missing row is not a deletion. Only the user's confirmed local operation makes this event. */
internal fun recordWorkoutDeletion(root: JSONObject, key: String, generation: String?) {
    val cloud = root.metadata() ?: return
    if (!cloud.has("active") || (generation != null && generation != cloud.getString("generation"))) return
    val profile = cloud.getJSONObject("spaces").getJSONObject(cloud.getString("active"))
    val visible = profile.getJSONObject("visible")
    val parents = visible.ids(key)
    if (parents.isEmpty()) return // new, never shared
    val deletion = WorkoutEvent.create(profile.getString("spaceId"), key, parents, null)
    profile.getJSONArray("pending").put(deletion.json())
    visible.put(key, JSONArray(listOf(deletion.id)))
}

private fun WorkoutEvent.content(): String? = payload?.let { normalized(JSONObject(it)) }

private fun normalized(item: JSONObject): String {
    val copy = JSONObject(item.toString())
    if (copy.isNull("restSeconds")) copy.remove("restSeconds")
    val entries = copy.getJSONArray("entries")
    for (i in 0 until entries.length()) {
        val sets = entries.getJSONObject(i).getJSONArray("sets")
        for (j in 0 until sets.length()) {
            val set = sets.getJSONObject(j)
            if (set.isNull("weightGrams")) set.remove("weightGrams")
        }
    }
    return canonical(copy)
}

private fun JSONObject.registerExercises(item: JSONObject, catalogIds: MutableSet<String>) {
    val entries = item.getJSONArray("entries")
    val catalog = getJSONArray("exercises")
    for (i in 0 until entries.length()) {
        val row = entries.getJSONObject(i)
        val id = row.getString("exerciseId")
        if (catalogIds.add(id)) catalog.put(JSONObject().put("id", id).put("name", row.getString("nameAtTime")))
    }
}

/**
 * A pure plan over one immutable inventory and one local snapshot. Durable outbox IDs are reused after
 * an interrupted PUT. Never advance a conflicting record's local parents to heads the user hasn't seen.
 */
internal class WorkoutPlan(
    val before: String,
    val binding: WorkoutBinding,
    remote: List<WorkoutEvent>,
    choice: WorkoutChoice? = null
) {
    val root = JSONObject(before)
    private val profile: JSONObject
    val uploads: List<WorkoutEvent>
    val conflicts: List<WorkoutConflict>
    val localCount = root.getJSONArray("workouts").length()
    val remoteCount: Int
    val received: Int

    init {
        val space = binding.space
        require(remote.all { it.space == space })
        val inventory = WorkoutGraph(remote)
        remoteCount = inventory.heads.values.count { group -> group.any { it.payload != null } }
        val cloud = root.metadata() ?: JSONObject().put("schemaVersion", 1).put("spaces", JSONObject())
            .also { root.put(SYNC_STATE, it) }
        cloud.put("active", binding.scope).put("generation", binding.generation)
        val spaces = cloud.getJSONObject("spaces")
        profile = if (spaces.has(binding.scope)) spaces.getJSONObject(binding.scope)
            else JSONObject().put("spaceId", space).put("known", JSONObject()).put("pending", JSONArray())
                .put("visible", JSONObject()).also { spaces.put(binding.scope, it) }
        require(profile.get("spaceId") == space)
        val known = profile.getJSONObject("known")
        known.keys().forEach { id ->
            if (inventory.byId[id]?.fingerprint() != known.get(id)) throw IncompleteWorkoutHistory()
        }
        inventory.byId.forEach { (id, e) -> known.put(id, e.fingerprint()) }

        val pending = profile.getJSONArray("pending")
        val queued = List(pending.length()) { i ->
            val event = pending.getJSONObject(i)
            WorkoutEvent.decode(space, workoutFileName(event.getString("eventId")), event.toString())
        }
        val base = WorkoutGraph(remote + queued)
        val records = linkedMapOf<String, JSONObject>()
        val workouts = root.getJSONArray("workouts")
        for (i in 0 until workouts.length()) {
            val item = workouts.getJSONObject(i)
            records[item.getString("id")] = item
        }
        val visible = profile.getJSONObject("visible")
        val extra = mutableListOf<WorkoutEvent>()
        for ((key, item) in records) {
            val parents = visible.ids(key)
            val payload = normalized(item)
            val same = if (parents.isEmpty()) {
                // Initial import of an identical UUID and content needs no second root.
                base.heads[key].orEmpty().filter { it.content() == payload }.also { matching ->
                    if (matching.isNotEmpty()) visible.put(key, JSONArray(matching.map { it.id }))
                }.isNotEmpty()
            } else {
                val originals = parents.map { base.byId.getValue(it).also { e -> require(e.key == key) } }
                originals.all { it.content() == payload }
            }
            if (!same) {
                val event = WorkoutEvent.create(space, key, parents, item)
                extra += event
                visible.put(key, JSONArray(listOf(event.id)))
            }
        }
        var graph = if (extra.isEmpty()) base else WorkoutGraph(base.ordered + extra)
        if (choice != null) {
            val heads = graph.heads[choice.conflict.key] ?: throw WorkoutChanged()
            if (heads != choice.conflict.variants || heads.map { it.content() }.distinct().size < 2)
                throw WorkoutChanged()
            val selected = heads.single { it.id == choice.eventId }
            val resolution = WorkoutEvent.create(space, selected.key, heads.map { it.id },
                selected.payload?.let { JSONObject(it) })
            graph = WorkoutGraph(graph.ordered + resolution)
        }
        val catalog = root.getJSONArray("exercises")
        val catalogIds = (0 until catalog.length()).mapTo(hashSetOf()) { catalog.getJSONObject(it).getString("id") }
        val unresolved = mutableListOf<WorkoutConflict>()
        var count = 0
        for ((key, heads) in graph.heads.toSortedMap()) {
            if (heads.map { it.content() }.distinct().size > 1) {
                unresolved += WorkoutConflict(heads, visible.ids(key))
                continue
            }
            val value = heads.first()
            visible.put(key, JSONArray(heads.map { it.id }))
            if (records[key]?.let(::normalized) == value.content()) continue
            if (value.payload == null) records.remove(key) else {
                val item = JSONObject(value.payload)
                root.registerExercises(item, catalogIds)
                records[key] = item
            }
            count++
        }
        root.put("workouts", JSONArray(records.values.toList()))
        received = count
        conflicts = unresolved
        uploads = graph.ordered.filter { it.id !in inventory.byId }
        profile.put("pending", JSONArray(uploads.map { it.json() })).put("conflicts", conflicts.size)
    }

    /** Called only after every immutable write has been read back and matched. */
    fun acknowledge() {
        val known = profile.getJSONObject("known")
        uploads.forEach { known.put(it.id, it.fingerprint()) }
        profile.put("pending", JSONArray())
    }
}
