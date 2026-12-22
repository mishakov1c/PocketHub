package dev.mishakov.pockethub.sync

import dev.mishakov.pockethub.data.ReminderEntity
import dev.mishakov.pockethub.data.hasSameSchedule
import org.json.JSONObject
import java.util.Base64

/** Independent logical clocks: title, schedule, activation and optional favorite. */
internal object SeriesFieldMerge {
    private fun encode(revision: SyncRevision): String =
        "${revision.counter}:${Base64.getEncoder().encodeToString(revision.deviceId.toByteArray(Charsets.UTF_8))}"

    private fun decode(stamp: String): SyncRevision {
        val parts = stamp.split(':', limit = 2)
        require(parts.size == 2)
        val revision = SyncRevision(parts[0].toLong(), Charsets.UTF_8.newDecoder()
            .decode(java.nio.ByteBuffer.wrap(Base64.getDecoder().decode(parts[1]))).toString())
        require(encode(revision) == stamp)
        return revision
    }

    fun revisions(change: SyncChange): List<SyncRevision> {
        val json = JSONObject(requireNotNull(change.payload))
        val favorite = json.optBoolean("favorite", false)
        if (!json.has("fieldRevisions")) return List(if (favorite) 4 else 3) { change.revision }
        return (json.get("fieldRevisions") as String).split(';').map(::decode).also {
            require((it.size == 4 || (it.size == 3 && !favorite)) && it.all { revision -> revision <= change.revision })
        }
    }

    private fun equal(a: ReminderEntity, b: ReminderEntity, field: Int): Boolean = when (field) {
        0 -> a.title == b.title
        1 -> a.hasSameSchedule(b)
        2 -> a.explicitlyActive == b.explicitlyActive
        else -> a.favorite == b.favorite
    }

    fun sameField(a: SyncChange, b: SyncChange, field: Int) = equal(
        ReminderSyncCodec.decode(a.recordId, requireNotNull(a.payload)),
        ReminderSyncCodec.decode(b.recordId, requireNotNull(b.payload)), field
    )

    private fun withRevisions(item: ReminderEntity, revisions: List<SyncRevision>): String =
        JSONObject(ReminderSyncCodec.encode(item))
            .put("fieldRevisions", revisions.joinToString(";") { encode(it) }).toString()

    fun stamp(change: SyncChange, previous: SyncChange?, forceFields: Set<Int> = emptySet()): SyncChange {
        if (change.payload == null) return change
        val item = ReminderSyncCodec.decode(change.recordId, change.payload)
        val old = previous?.payload?.let { ReminderSyncCodec.decode(change.recordId, it) }
        val oldRevisions = if (old != null) revisions(requireNotNull(previous)) else null
        val fields = if (item.favorite || oldRevisions?.size == 4) 4 else 3
        return change.copy(payload = withRevisions(item, List(fields) { index ->
            if (index in forceFields) change.revision
            else if (old != null && equal(item, old, index)) oldRevisions?.getOrNull(index) ?: change.revision
            else change.revision
        }))
    }

    data class Selection(val change: SyncChange, val derived: Boolean)

    fun winner(changes: List<SyncChange>): SyncChange =
        changes.maxWith(compareBy<SyncChange> { it.isDeletion }.thenBy { it.revision })

    fun merge(changes: List<SyncChange>, selected: Map<Int, Int> = emptyMap()): Selection {
        val latest = winner(changes)
        if (latest.isDeletion) return Selection(latest, false)
        val items = changes.map { ReminderSyncCodec.decode(it.recordId, requireNotNull(it.payload)) }
        val stamps = changes.map(::revisions)
        val fields = stamps.maxOf { it.size }
        val winners = List(fields) { field ->
            // Absence of the fourth clock in a legacy record is not an unstar.
            val candidates = changes.indices.filter { field < stamps[it].size }
            (selected[field] ?: candidates.maxBy { stamps[it][field] }).also { winner ->
                require(candidates.all {
                    stamps[it][field] != stamps[winner][field] || equal(items[it], items[winner], field)
                }) { "Inconsistent field revision" }
            }
        }
        val mergedStamps = List(fields) { stamps[winners[it]][it] }
        val latestIndex = changes.indexOf(latest)
        if (mergedStamps == stamps[latestIndex] &&
            winners.indices.all { equal(items[latestIndex], items[winners[it]], it) }) return Selection(latest, false)
        val enabled = items[winners[2]].explicitlyActive
        val merged = items[winners[1]].copy(title = items[winners[0]].title,
            explicitlyActive = enabled, active = enabled,
            favorite = fields == 4 && items[winners[3]].favorite)
        return Selection(latest.copy(payload = withRevisions(merged, mergedStamps)), true)
    }
}
