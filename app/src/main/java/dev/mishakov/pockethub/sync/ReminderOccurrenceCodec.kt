package dev.mishakov.pockethub.sync

import dev.mishakov.pockethub.data.ReminderOccurrenceEntity
import dev.mishakov.pockethub.data.occurrenceIssue
import dev.mishakov.pockethub.model.OccurrenceState
import dev.mishakov.pockethub.model.ReminderDates
import dev.mishakov.pockethub.model.ReminderOccurrenceIdentity
import org.json.JSONObject

/** Collection names in the existing journal. Occurrences are a separate collection. */
internal object ReminderSyncCollections {
    const val REMINDERS = "reminders"
    const val OCCURRENCES = "reminder_occurrences"
    /** Local metadata collections stored in the journal, never uploaded. */
    const val LOCAL_OCCURRENCE_BASE = "local_occurrence_base"
    const val LOCAL_CONFLICT = "local_conflict"
}

/** Result of a user decision on one detected occurrence conflict. */
internal enum class ConflictOutcome { RESOLVED, STALE, MISSING, UNSUPPORTED }

/**
 * Deliberate occurrence actions are synchronized; the local delivery marker is
 * not. Applying the same revision twice is idempotent.
 */
internal object ReminderOccurrenceCodec {
    fun encode(item: ReminderOccurrenceEntity): String = JSONObject()
        .put("id", item.id)
        .put("seriesId", item.seriesId)
        .put("originalSlot", item.originalSlot)
        .put("state", item.state)
        .put("effectiveLocal", item.effectiveLocal ?: JSONObject.NULL)
        .toString()

    fun decode(recordId: String, payload: String): ReminderOccurrenceEntity {
        validateWireFields(payload, setOf("id", "seriesId", "originalSlot", "state", "effectiveLocal"))
        val json = JSONObject(payload)
        require(json.get("id") == recordId)
        val seriesId = json.get("seriesId") as String
        val originalSlot = json.get("originalSlot") as String
        val slot = requireNotNull(ReminderDates.parseStorage(originalSlot))
        require(slot.second == 0 && ReminderOccurrenceIdentity.id(seriesId, slot) == recordId)
        val state = json.get("state") as String
        require(OccurrenceState.fromKey(state) != null)
        val effective = json.get("effectiveLocal").takeUnless { it == JSONObject.NULL } as String?
        return ReminderOccurrenceEntity(
            id = recordId,
            seriesId = seriesId,
            originalSlot = originalSlot,
            state = state,
            effectiveLocal = effective
        ).also { require(it.occurrenceIssue() == null) { "Invalid occurrence exception" } }
    }
}
