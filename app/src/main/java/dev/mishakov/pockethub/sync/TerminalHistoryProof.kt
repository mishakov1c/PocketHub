package dev.mishakov.pockethub.sync

import dev.mishakov.pockethub.data.ReminderOccurrenceEntity
import dev.mishakov.pockethub.model.OccurrenceState
import java.time.LocalDate

/** Fixed diagnostic category; never include a record, payload or provider response. */
internal class IncompleteCloudHistory : IllegalArgumentException("Cloud history is incomplete or does not match the local journal")
internal const val HISTORY_INCOMPLETE_CODE = "SYNC_HISTORY_INCOMPLETE"
internal const val HISTORY_INCOMPLETE_MESSAGE =
    "Не удалось подтвердить историю обмена. Данные сохранены; проверьте синхронизацию устройств."

/** Only the new cross-author terminal history proof is gated by these keys. */
internal data class HistoryProtection(
    val occurrenceIds: Set<String> = emptySet(),
    val seriesIds: Set<String> = emptySet()
) {
    fun includingPending(pending: List<SyncOutboxEntity>): HistoryProtection {
        val slots = occurrenceIds.toMutableSet()
        val series = seriesIds.toMutableSet()
        for (row in pending) when (row.collection) {
            ReminderSyncCollections.REMINDERS -> series.add(row.recordId)
            ReminderSyncCollections.OCCURRENCES -> {
                slots.add(row.recordId)
                val action = row.payload?.let { payload ->
                    runCatching { ReminderOccurrenceCodec.decode(row.recordId, payload, row.schemaVersion) }.getOrNull()
                }
                action?.let { series.add(it.seriesId) }
            }
        }
        return HistoryProtection(slots, series)
    }
}

private fun pastTerminal(action: ReminderOccurrenceEntity, today: LocalDate): Boolean =
    (action.stateValue() == OccurrenceState.SKIPPED || action.stateValue() == OccurrenceState.COMPLETED) &&
        action.originalDateTime()?.toLocalDate()?.let { it < today } == true &&
        (action.effectiveLocal == null || action.effectiveDateTime()?.toLocalDate()?.let { it < today } == true)

/** Wire semantic identity. changedLocal is author-local descriptive metadata,
 * not evidence of ordering; base revision is part of the user's action. */
private fun sameTerminalFields(
    older: SyncEnvelope,
    newer: SyncEnvelope,
    today: LocalDate
): Boolean {
    if (older.collection != ReminderSyncCollections.OCCURRENCES ||
        newer.collection != older.collection || older.change.recordId != newer.change.recordId ||
        older.change.schemaVersion != newer.change.schemaVersion) return false
    val left = older.change.payload ?: return false
    val right = newer.change.payload ?: return false
    val pair = runCatching {
        ReminderOccurrenceCodec.decode(older.change.recordId, left, older.change.schemaVersion) to
            ReminderOccurrenceCodec.decode(newer.change.recordId, right, newer.change.schemaVersion)
    }.getOrNull() ?: return false
    val (a,b) = pair
    return pastTerminal(a,today) && pastTerminal(b,today) &&
        a.id == b.id && a.seriesId == b.seriesId && a.scheduleEpoch == b.scheduleEpoch &&
        a.originalSlot == b.originalSlot && a.effectiveLocal == b.effectiveLocal &&
        a.state == b.state && a.baseCounter == b.baseCounter && a.baseDevice == b.baseDevice
}

/** Proof for acknowledged history only, NOT for pending writes or receipts.
 * Evaluate the highest numeric counter of the same slot; an older equivalent
 * action must never conceal a higher incompatible revision. Every tied winner
 * must agree, and a tie with the old counter is never a proof. */
internal fun equivalentTerminalHistoryCovered(
    older: SyncEnvelope,
    candidates: Collection<SyncEnvelope>,
    today: LocalDate
): Boolean {
    if (older.collection != ReminderSyncCollections.OCCURRENCES) return false
    val same = candidates.filter { it.collection == older.collection && it.change.recordId == older.change.recordId }
    val highest = same.maxOfOrNull { it.revision.counter } ?: return false
    if (highest <= older.revision.counter) return false
    val winners = same.filter { it.revision.counter == highest }
    return winners.all { it.revision.deviceId != older.revision.deviceId && sameTerminalFields(older,it,today) }
}

/** Coverage from an already verified complete inventory. Same-author
 * supersession, explicit newer tombstones, root deletion and retired legacy
 * recurrence have their own original semantics. The additional different-
 * author proof is intentionally limited to equivalent terminal past actions. */
internal fun snapshotCoversHistory(
    row: SyncRecordEntity,
    inventory: Collection<SyncEnvelope>,
    protection: HistoryProtection,
    today: LocalDate
): Boolean {
    val same = inventory.filter { it.collection == row.collection && it.change.recordId == row.recordId }
    val revision = SyncRevision(row.counter,row.deviceId)
    // Preserve the existing series-field/tombstone behavior.
    if (row.collection != ReminderSyncCollections.OCCURRENCES)
        return same.any { it.revision > revision || it.change.isDeletion }
    if (same.any { it.revision.deviceId == row.deviceId && it.revision.counter > row.counter }) return true
    // Explicit occurrence tombstones from rescheduling/deleting a slot stay
    // legitimate, but an older/equal unrelated tombstone cannot prove coverage.
    if (same.any { it.change.isDeletion && it.revision.counter > row.counter }) return true
    val payload = row.payload ?: return false
    val slot = runCatching { ReminderOccurrenceCodec.decode(row.recordId,payload,row.schemaVersion) }.getOrNull()
        ?: return false
    if (inventory.any { it.collection == ReminderSyncCollections.REMINDERS &&
            it.change.recordId == slot.seriesId && it.change.isDeletion }) return true
    if (same.isNotEmpty()) {
        if (row.recordId in protection.occurrenceIds || slot.seriesId in protection.seriesIds) return false
        val older = SyncEnvelope(row.collection,SyncChange(row.recordId,revision,payload,row.schemaVersion))
        return equivalentTerminalHistoryCovered(older,same,today)
    }
    // A wholly absent old legacy slot may have been retired by a later
    // closed slot. Do not use this proof for a slot that still exists.
    if (slot.scheduleEpoch != null || !pastTerminal(slot,today)) return false
    return inventory.any { e ->
        e.collection == row.collection && e.change.payload != null &&
            runCatching { ReminderOccurrenceCodec.decode(e.change.recordId,e.change.payload,e.change.schemaVersion) }
                .getOrNull()?.let { later ->
                    later.seriesId == slot.seriesId && later.scheduleEpoch == slot.scheduleEpoch &&
                        pastTerminal(later,today) && later.originalSlot > slot.originalSlot
                } == true
    }
}
