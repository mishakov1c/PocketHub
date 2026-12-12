package dev.mishakov.pockethub.sync

import dev.mishakov.pockethub.data.ReminderEntity
import dev.mishakov.pockethub.data.hasSameSchedule
import org.json.JSONObject
import java.util.Base64

/** Independent logical clocks: title, complete schedule, explicit activation. */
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
        if (!json.has("fieldRevisions")) return List(3) { change.revision }
        return (json.get("fieldRevisions") as String).split(';').map(::decode).also {
            require(it.size == 3 && it.all { revision -> revision <= change.revision })
        }
    }

    private fun equal(a: ReminderEntity, b: ReminderEntity, field: Int): Boolean = when (field) {
        0 -> a.title == b.title
        1 -> a.hasSameSchedule(b)
        else -> a.explicitlyActive == b.explicitlyActive
    }

    private fun withRevisions(item: ReminderEntity, revisions: List<SyncRevision>): String =
        JSONObject(ReminderSyncCodec.encode(item))
            .put("fieldRevisions", revisions.joinToString(";") { encode(it) }).toString()

    fun stamp(change: SyncChange, previous: SyncChange?): SyncChange {
        if (change.payload == null) return change
        val item = ReminderSyncCodec.decode(change.recordId, change.payload)
        val old = previous?.payload?.let { ReminderSyncCodec.decode(change.recordId, it) }
        val oldRevisions = if (old != null) revisions(requireNotNull(previous)) else null
        return change.copy(payload = withRevisions(item, List(3) {
            if (old != null && equal(item, old, it)) requireNotNull(oldRevisions)[it] else change.revision
        }))
    }

    data class Selection(val change: SyncChange, val derived: Boolean)

    fun merge(changes: List<SyncChange>): Selection {
        val latest = changes.maxWith(compareBy<SyncChange> { it.isDeletion }.thenBy { it.revision })
        if (latest.isDeletion) return Selection(latest, false)
        val items = changes.map { ReminderSyncCodec.decode(it.recordId, requireNotNull(it.payload)) }
        val stamps = changes.map(::revisions)
        val winners = List(3) { field ->
            changes.indices.maxBy { stamps[it][field] }.also { winner ->
                require(changes.indices.all {
                    stamps[it][field] != stamps[winner][field] || equal(items[it], items[winner], field)
                }) { "Inconsistent field revision" }
            }
        }
        val mergedStamps = List(3) { stamps[winners[it]][it] }
        val latestIndex = changes.indexOf(latest)
        if (mergedStamps == stamps[latestIndex] &&
            (0..2).all { equal(items[latestIndex], items[winners[it]], it) }) return Selection(latest, false)
        val enabled = items[winners[2]].explicitlyActive
        val merged = items[winners[1]].copy(title = items[winners[0]].title,
            explicitlyActive = enabled, active = enabled)
        return Selection(latest.copy(payload = withRevisions(merged, mergedStamps)), true)
    }
}
