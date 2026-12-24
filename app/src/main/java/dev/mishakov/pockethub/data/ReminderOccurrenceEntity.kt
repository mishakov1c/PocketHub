package dev.mishakov.pockethub.data

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import dev.mishakov.pockethub.model.OccurrenceState
import dev.mishakov.pockethub.model.ReminderDates
import dev.mishakov.pockethub.model.ReminderOccurrenceIdentity
import java.time.LocalDateTime

/**
 * An exception for one occurrence of a reminder series. The series schedule
 * remains untouched; rows only describe what happens to that occurrence.
 * deliveredLocal is device-local and is never part of a sync payload.
 */
@Entity(tableName = "reminder_occurrences", indices = [Index("seriesId")])
data class ReminderOccurrenceEntity(
    @PrimaryKey val id: String,
    val seriesId: String,
    val originalSlot: String,
    val state: String,
    val effectiveLocal: String? = null,
    val deliveredLocal: String? = null,
    /** Origin revision this action was created from; null for legacy actions. */
    val baseCounter: Long? = null,
    val baseDevice: String? = null,
    /** Author's local time, display only; never used to resolve conflicts. */
    val changedLocal: String? = null,
    /** Legacy Room v11 column. Never populate or export the old timing audit. */
    val localAudit: String? = null,
    val scheduleEpoch: String? = null
) {
    fun stateValue(): OccurrenceState? = OccurrenceState.fromKey(state)

    fun originalDateTime(): LocalDateTime? = ReminderDates.parseStorage(originalSlot)

    fun effectiveDateTime(): LocalDateTime? = effectiveLocal?.let(ReminderDates::parseStorage)

    fun deliveredDateTime(): LocalDateTime? = deliveredLocal?.let(ReminderDates::parseStorage)
}

internal enum class OccurrenceIssue {
    INVALID_ID, INVALID_SERIES, INVALID_SLOT, INVALID_STATE, INVALID_EFFECTIVE, INVALID_DELIVERED,
    INVALID_BASE, INVALID_CHANGED
}

internal fun ReminderOccurrenceEntity.occurrenceIssue(): OccurrenceIssue? {
    val original = ReminderDates.parseStorage(originalSlot) ?: return OccurrenceIssue.INVALID_SLOT
    if (scheduleEpoch != null && runCatching { java.util.UUID.fromString(scheduleEpoch).toString() }.getOrNull() != scheduleEpoch) return OccurrenceIssue.INVALID_ID
    if (seriesId.isBlank()) return OccurrenceIssue.INVALID_SERIES
    if (id != ReminderOccurrenceIdentity.id(seriesId, original, scheduleEpoch)) return OccurrenceIssue.INVALID_ID
    val stateValue = OccurrenceState.fromKey(state) ?: return OccurrenceIssue.INVALID_STATE
    if (effectiveLocal != null && ReminderDates.parseStorage(effectiveLocal) == null) {
        return OccurrenceIssue.INVALID_EFFECTIVE
    }
    if ((baseCounter == null) != (baseDevice == null)) return OccurrenceIssue.INVALID_BASE
    if (baseCounter != null && (baseCounter <= 0 || baseDevice.isNullOrBlank())) return OccurrenceIssue.INVALID_BASE
    if (changedLocal != null && ReminderDates.parseStorage(changedLocal) == null) return OccurrenceIssue.INVALID_CHANGED
    if (stateValue == OccurrenceState.COMPLETED && deliveredLocal != null) return OccurrenceIssue.INVALID_DELIVERED
    if (stateValue == OccurrenceState.SKIPPED) {
        if (effectiveLocal != null) return OccurrenceIssue.INVALID_EFFECTIVE
    } else if (effectiveLocal == null) {
        return OccurrenceIssue.INVALID_EFFECTIVE
    }
    if (deliveredLocal != null && ReminderDates.parseStorage(deliveredLocal) == null) {
        return OccurrenceIssue.INVALID_DELIVERED
    }
    return null
}
