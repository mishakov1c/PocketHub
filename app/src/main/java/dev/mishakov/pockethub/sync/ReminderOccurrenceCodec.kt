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
    const val LOCAL_DELETE_ORIGIN = "local_delete_origin"
    const val LOCAL_RESTORE_HOLD = "local_restore_hold"
    const val LOCAL_CONFLICT = "local_conflict"
    const val LOCAL_SERIES_CONFLICT = "local_series_conflict"
}

/** Result of a user decision on one detected conflict. */
internal enum class ConflictOutcome { RESOLVED, STALE, MISSING, UNSUPPORTED }

/**
 * Deliberate occurrence actions are synchronized; the local delivery marker is
 * not. Every action may carry the revision it was created from and the author's
 * local time. Legacy beta.4 payloads have neither and stay readable.
 */
internal object ReminderOccurrenceCodec {
    private val legacyFields = setOf("id", "seriesId", "originalSlot", "state", "effectiveLocal")
    private val optionalFields = setOf("baseCounter", "baseDevice", "changedLocal")
    private val fields = legacyFields + optionalFields

    fun encode(item: ReminderOccurrenceEntity): String = JSONObject()
        .put("id", item.id)
        .put("seriesId", item.seriesId)
        .put("originalSlot", item.originalSlot)
        .put("state", item.state)
        .put("effectiveLocal", item.effectiveLocal ?: JSONObject.NULL)
        .apply {
            if (item.baseCounter != null && item.baseDevice != null) {
                put("baseCounter", item.baseCounter.toString())
                put("baseDevice", item.baseDevice)
            }
        }
        .apply { item.changedLocal?.let { put("changedLocal", it) } }
        .toString()

    fun decode(recordId: String, payload: String): ReminderOccurrenceEntity {
        validateWireFields(payload, fields)
        val json = JSONObject(payload)
        require(json.get("id") == recordId)
        val seriesId = json.get("seriesId") as String
        val originalSlot = json.get("originalSlot") as String
        val slot = requireNotNull(ReminderDates.parseStorage(originalSlot))
        require(slot.second == 0 && ReminderOccurrenceIdentity.id(seriesId, slot) == recordId)
        val state = json.get("state") as String
        require(OccurrenceState.fromKey(state) != null)
        val effective = json.get("effectiveLocal").takeUnless { it == JSONObject.NULL } as String?
        val baseCounter = if (json.has("baseCounter")) {
            require(json.get("baseCounter") is String)
            requireNotNull((json.get("baseCounter") as String).toLongOrNull()) { "Invalid origin counter" }
        } else null
        val baseDevice = if (json.has("baseDevice")) json.get("baseDevice") as String else null
        require((baseCounter == null) == (baseDevice == null)) { "Incomplete origin revision" }
        require(baseCounter == null || (baseCounter > 0 && !baseDevice.isNullOrBlank())) { "Invalid origin revision" }
        val changed = if (json.has("changedLocal")) {
            (json.get("changedLocal") as String).also {
                require(ReminderDates.parseStorage(it) != null) { "Invalid author time" }
            }
        } else null
        return ReminderOccurrenceEntity(
            id = recordId,
            seriesId = seriesId,
            originalSlot = originalSlot,
            state = state,
            effectiveLocal = effective,
            baseCounter = baseCounter,
            baseDevice = baseDevice,
            changedLocal = changed
        ).also { require(it.occurrenceIssue() == null) { "Invalid occurrence exception" } }
    }
}
