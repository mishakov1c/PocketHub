package dev.mishakov.pockethub.data

import dev.mishakov.pockethub.model.OccurrenceState
import dev.mishakov.pockethub.model.ReminderDates
import java.time.LocalDateTime
import org.json.JSONArray
import org.json.JSONObject

/** Wire v1 clears the time on skip. A series slot alone does not prove when it was skipped. */
internal fun ReminderOccurrenceEntity.knownDueTime(): LocalDateTime? =
    effectiveDateTime() ?: OccurrenceTimingAudit.read(this)?.lastTime?.let(ReminderDates::parseStorage)

/** Local-only facts captured at the explicit timing-edit boundary. */
internal data class OccurrenceTimingEdit(val state: OccurrenceState, val from: String, val to: String, val at: String)

internal data class OccurrenceTimingAudit(
    val edits: List<OccurrenceTimingEdit>, val earlierUnknown: Boolean,
    // A local skip can observe the current time even when no earlier edits were recorded.
    val observed: String? = null,
    val reopened: Boolean = false
) {
    fun encodeLocal(): String = JSONObject().put("earlierUnknown", earlierUnknown)
        .put("edits", JSONArray().apply {
            edits.forEach { edit ->
                put(JSONObject().put("state", edit.state.key).put("from", edit.from)
                    .put("to", edit.to).put("at", edit.at))
            }
        }).put("observed", observed).put("reopened", reopened).toString()

    val lastTime get() = edits.lastOrNull()?.to ?: observed

    companion object {
        private const val LIMIT = 32

        fun read(row: ReminderOccurrenceEntity): OccurrenceTimingAudit? {
            val stored = row.localAudit?.takeIf { it.length <= 8192 } ?: return null
            return try {
                val json = JSONObject(stored)
                val entries = json.getJSONArray("edits")
                val gap = json.getBoolean("earlierUnknown")
                val observed = if (json.has("observed")) json.getString("observed") else null
                val reopened = json.optBoolean("reopened", false)
                if (entries.length() > LIMIT || (entries.length() == 0) != (observed != null)) return null
                if (observed != null && ReminderDates.parseStorage(observed) == null) return null
                val edits = (0 until entries.length()).map { i ->
                    val entry = entries.getJSONObject(i)
                    val state = OccurrenceState.fromKey(entry.getString("state"))
                        ?.takeIf { it.isDeliverable } ?: return null
                    val from = entry.getString("from").takeIf { ReminderDates.parseStorage(it) != null } ?: return null
                    val to = entry.getString("to").takeIf { ReminderDates.parseStorage(it) != null } ?: return null
                    val at = entry.getString("at").takeIf { ReminderDates.parseStorage(it) != null } ?: return null
                    OccurrenceTimingEdit(state, from, to, at)
                }
                val audit = OccurrenceTimingAudit(edits, gap, observed, reopened)
                val last = edits.lastOrNull()
                val attached = when (row.stateValue()) {
                    OccurrenceState.MOVED, OccurrenceState.SNOOZED ->
                        (if (reopened) row.stateValue() == OccurrenceState.MOVED else last?.state?.key == row.state) &&
                            audit.lastTime == row.effectiveLocal
                    OccurrenceState.COMPLETED -> audit.lastTime == row.effectiveLocal
                    OccurrenceState.SKIPPED -> row.effectiveLocal == null
                    null -> false
                }
                if (!attached || edits.zipWithNext().any { (prior, next) -> prior.to != next.from } ||
                    (!gap && (edits.firstOrNull()?.from ?: observed) != row.originalSlot)) return null
                audit
            } catch (_: org.json.JSONException) {
                null
            } catch (_: IllegalArgumentException) {
                null
            }
        }

        fun append(
            row: ReminderOccurrenceEntity, previous: ReminderOccurrenceEntity?, at: String
        ): String? {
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
