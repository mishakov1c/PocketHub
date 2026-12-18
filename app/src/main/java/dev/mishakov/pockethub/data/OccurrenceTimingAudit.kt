package dev.mishakov.pockethub.data

import dev.mishakov.pockethub.model.OccurrenceState
import dev.mishakov.pockethub.model.ReminderDates
import org.json.JSONArray
import org.json.JSONObject

/** Local-only facts captured at the explicit timing-edit boundary. */
internal data class OccurrenceTimingEdit(val state: OccurrenceState, val from: String, val to: String, val at: String)

internal data class OccurrenceTimingAudit(val edits: List<OccurrenceTimingEdit>, val earlierUnknown: Boolean) {
    fun encodeLocal(): String = JSONObject().put("earlierUnknown", earlierUnknown)
        .put("edits", JSONArray().apply {
            edits.forEach { edit ->
                put(JSONObject().put("state", edit.state.key).put("from", edit.from)
                    .put("to", edit.to).put("at", edit.at))
            }
        }).toString()

    companion object {
        private const val LIMIT = 32

        fun read(row: ReminderOccurrenceEntity): OccurrenceTimingAudit? {
            val stored = row.localAudit?.takeIf { it.length <= 8192 } ?: return null
            return try {
                val json = JSONObject(stored)
                val entries = json.getJSONArray("edits")
                val gap = json.getBoolean("earlierUnknown")
                if (entries.length() !in 1..LIMIT) return null
                val edits = (0 until entries.length()).map { i ->
                    val entry = entries.getJSONObject(i)
                    val state = OccurrenceState.fromKey(entry.getString("state"))
                        ?.takeIf { it.isDeliverable } ?: return null
                    val from = entry.getString("from").takeIf { ReminderDates.parseStorage(it) != null } ?: return null
                    val to = entry.getString("to").takeIf { ReminderDates.parseStorage(it) != null } ?: return null
                    val at = entry.getString("at").takeIf { ReminderDates.parseStorage(it) != null } ?: return null
                    OccurrenceTimingEdit(state, from, to, at)
                }
                val last = edits.last()
                val attached = when (row.stateValue()) {
                    OccurrenceState.MOVED, OccurrenceState.SNOOZED ->
                        last.state.key == row.state && last.to == row.effectiveLocal &&
                            (row.changedLocal == null || last.at == row.changedLocal)
                    OccurrenceState.COMPLETED -> last.to == row.effectiveLocal
                    OccurrenceState.SKIPPED -> row.effectiveLocal == null
                    null -> false
                }
                if (!attached || edits.zipWithNext().any { (prior, next) -> prior.to != next.from } ||
                    (!gap && edits.first().from != row.originalSlot)) return null
                OccurrenceTimingAudit(edits, gap)
            } catch (_: org.json.JSONException) {
                null
            }
        }

        fun append(row: ReminderOccurrenceEntity, previous: ReminderOccurrenceEntity?, at: String): String? {
            val state = row.stateValue()?.takeIf { it.isDeliverable } ?: return null
            val next = row.effectiveLocal ?: return null
            val old = previous?.let(::read)
            val from = previous?.effectiveLocal ?: row.originalSlot
            val edits = old?.edits.orEmpty() + OccurrenceTimingEdit(state, from, next, at)
            return OccurrenceTimingAudit(edits.takeLast(LIMIT),
                old?.earlierUnknown == true || (previous != null && old == null) || edits.size > LIMIT).encodeLocal()
        }
    }
}
