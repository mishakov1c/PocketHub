package dev.mishakov.pockethub.sync

import dev.mishakov.pockethub.data.ReminderEntity
import dev.mishakov.pockethub.data.hasSameSchedule
import org.json.JSONObject
import java.util.Base64

/** Independent logical clocks: title, schedule, activation and optional favorite. */
internal object SeriesFieldMerge {
    internal fun encode(revision: SyncRevision): String =
        "${revision.counter}:${Base64.getEncoder().encodeToString(revision.deviceId.toByteArray(Charsets.UTF_8))}"

    internal fun decode(stamp: String): SyncRevision {
        val parts = stamp.split(':', limit = 2)
        require(parts.size == 2)
        val revision = SyncRevision(parts[0].toLong(), Charsets.UTF_8.newDecoder()
            .decode(java.nio.ByteBuffer.wrap(Base64.getDecoder().decode(parts[1]))).toString())
        require(encode(revision) == stamp)
        return revision
    }

    fun revisions(change: SyncChange): List<SyncRevision> {
        val json = JSONObject(requireNotNull(change.payload))
        require(change.schemaVersion != 2 || json.has("fieldRevisions")) { "Missing field revisions" }
        val favorite = json.optBoolean("favorite", false)
        return (if (!json.has("fieldRevisions")) {
            List(if (favorite) 4 else 3) { change.revision }
        } else {
            (json.get("fieldRevisions") as String).split(';').map(::decode)
        }).also {
            require((it.size == 4 || (it.size == 3 && !favorite)) && it.all { revision -> revision <= change.revision })
            rankRevision(change)
        }
    }

    fun rankRevision(change: SyncChange): SyncRevision? {
        val payload = requireNotNull(change.payload)
        if (change.schemaVersion == 1) return null
        val item = ReminderSyncCodec.decode(change.recordId, payload, change.schemaVersion)
        val token = JSONObject(payload).get("rankRevision")
        if (item.kind != "inbox") { require(token == JSONObject.NULL); return null }
        require(token is String) { "Missing inbox rank revision" }
        return decode(token).also { require(it <= change.revision) }
    }

    private fun equal(a: ReminderEntity, b: ReminderEntity, field: Int): Boolean = when (field) {
        0 -> a.title == b.title
        1 -> a.hasSameSchedule(b) && a.kind == b.kind && a.scheduleEpoch == b.scheduleEpoch
        2 -> a.explicitlyActive == b.explicitlyActive
        else -> a.favorite == b.favorite
    }

    fun sameField(a: SyncChange, b: SyncChange, field: Int) = equal(
        ReminderSyncCodec.decode(a.recordId, requireNotNull(a.payload), a.schemaVersion),
        ReminderSyncCodec.decode(b.recordId, requireNotNull(b.payload)), field
    )

    private fun withRevisions(item: ReminderEntity, revisions: List<SyncRevision>, rank: SyncRevision?,
        schemaVersion: Int): String =
        JSONObject(ReminderSyncCodec.encode(item, schemaVersion))
            .put("fieldRevisions", revisions.joinToString(";") { encode(it) })
            .apply {
                if (schemaVersion == 2) put("rankRevision", rank?.let(::encode) ?: JSONObject.NULL)
            }.toString()

    fun stamp(change: SyncChange, previous: SyncChange?, forceFields: Set<Int> = emptySet()): SyncChange {
        if (change.payload == null) return change
        val item = ReminderSyncCodec.decode(change.recordId, change.payload, change.schemaVersion)
        val old = previous?.payload?.let { ReminderSyncCodec.decode(change.recordId, it, previous.schemaVersion) }
        val oldRevisions = if (old != null) revisions(requireNotNull(previous)) else null
        val fields = if (item.favorite || oldRevisions?.size == 4) 4 else 3
        val rank = if (item.kind == "inbox") {
            if (old?.kind == "inbox" && old.scheduleEpoch == item.scheduleEpoch && old.inboxRank == item.inboxRank)
                rankRevision(requireNotNull(previous)) ?: change.revision
            else change.revision
        } else null
        return change.copy(payload = withRevisions(item, List(fields) { index ->
            if (index in forceFields || index == 2 && old?.kind != item.kind) change.revision
            else if (old != null && equal(item, old, index)) oldRevisions?.getOrNull(index) ?: change.revision
            else change.revision
        }, rank, change.schemaVersion))
    }

    data class Selection(val change: SyncChange, val derived: Boolean)

    fun winner(changes: List<SyncChange>): SyncChange =
        changes.maxWith(compareBy<SyncChange> { it.isDeletion }.thenBy { it.revision })

    fun merge(changes: List<SyncChange>, selected: Map<Int, Int> = emptyMap()): Selection {
        val latest = winner(changes)
        if (latest.isDeletion) return Selection(latest, false)
        val items = changes.map { ReminderSyncCodec.decode(it.recordId, requireNotNull(it.payload), it.schemaVersion) }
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
        val schedule = items[winners[1]]
        val rankStamps = changes.map(::rankRevision)
        val rankWinner = if (schedule.kind == "inbox") {
            val candidates = changes.indices.filter {
                rankStamps[it] != null && items[it].kind == "inbox" && items[it].scheduleEpoch == schedule.scheduleEpoch
            }
            candidates.maxBy { requireNotNull(rankStamps[it]) }.also { chosen ->
                require(candidates.all { rankStamps[it] != rankStamps[chosen] ||
                    items[it].inboxRank == items[chosen].inboxRank }) { "Inconsistent inbox rank revision" }
            }
        } else null
        val rankRevision = rankWinner?.let { rankStamps[it] }
        val latestIndex = changes.indexOf(latest)
        if (mergedStamps == stamps[latestIndex] && rankRevision == rankStamps[latestIndex] &&
            winners.indices.all { equal(items[latestIndex], items[winners[it]], it) } &&
            (rankWinner == null || items[latestIndex].inboxRank == items[rankWinner].inboxRank))
            return Selection(latest, false)

        // Inbox cannot be disabled. The caller detects unresolved concurrent
        // activation and conversion before applying this derived payload.
        val enabled = items[winners[2]].explicitlyActive
        require(schedule.kind != "inbox" || enabled) { "Conflicting activation and Inbox conversion" }
        require(schedule.kind != "inbox" || fields != 4 || !items[winners[3]].favorite) { "Conflicting legacy favorite" }
        val merged = schedule.copy(title = items[winners[0]].title,
            explicitlyActive = enabled, active = enabled,
            favorite = schedule.kind != "inbox" && fields == 4 && items[winners[3]].favorite,
            inboxRank = rankWinner?.let { items[it].inboxRank })
        val schema = ReminderSyncCodec.schema(merged)
        return Selection(latest.copy(payload = withRevisions(merged, mergedStamps, rankRevision, schema),
            schemaVersion = schema), true)
    }
}
