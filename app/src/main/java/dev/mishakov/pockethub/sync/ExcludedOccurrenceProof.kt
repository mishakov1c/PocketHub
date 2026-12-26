package dev.mishakov.pockethub.sync

import dev.mishakov.pockethub.data.ReminderOccurrenceEntity
import dev.mishakov.pockethub.model.OccurrenceState

/** An occurrence decision proof, not a general history or receipt proof.
 * A closed variant may witness another current variant only through its
 * explicit, strictly decreasing causal bases on the very same wire slot. */
internal fun occurrenceOf(row: SyncEnvelope): ReminderOccurrenceEntity? =
    if (row.collection != ReminderSyncCollections.OCCURRENCES) null
    else row.change.payload?.let { ReminderOccurrenceCodec.decode(row.change.recordId,it,row.change.schemaVersion) }

internal fun sameWireSlot(a: SyncEnvelope,b: SyncEnvelope): Boolean {
    if (a.collection != ReminderSyncCollections.OCCURRENCES || b.collection != a.collection ||
        a.change.recordId != b.change.recordId || a.change.schemaVersion != b.change.schemaVersion) return false
    val x=occurrenceOf(a) ?: return false
    val y=occurrenceOf(b) ?: return false
    return x.id==y.id && x.seriesId==y.seriesId && x.scheduleEpoch==y.scheduleEpoch && x.originalSlot==y.originalSlot
}

internal fun sameOccurrenceDecision(a: SyncEnvelope,b: SyncEnvelope): Boolean {
    if (!sameWireSlot(a,b)) return false
    val x=requireNotNull(occurrenceOf(a))
    val y=requireNotNull(occurrenceOf(b))
    return x.state==y.state && x.effectiveLocal==y.effectiveLocal
}

internal fun terminalOccurrence(row: SyncEnvelope): Boolean =
    occurrenceOf(row)?.stateValue() in setOf(OccurrenceState.COMPLETED,OccurrenceState.SKIPPED)

internal fun currentOccurrenceVariants(rows: Collection<SyncEnvelope>): List<SyncEnvelope> =
    rows.groupBy { it.revision.deviceId }.values.map { it.maxBy { row -> row.revision } }.sortedBy { it.revision }

/** Return the shortest actually observed witness chain, inclusive.  A base
 * hint alone cannot attest a missing intermediate link. The named rival is
 * already an independently verified envelope. */
internal fun terminalBranchPath(rival: SyncEnvelope, winner: SyncEnvelope, history: Collection<SyncEnvelope>): List<SyncEnvelope>? {
    if (!terminalOccurrence(winner) || !sameWireSlot(rival,winner)) return null
    if (sameOccurrenceDecision(rival,winner)) return emptyList()
    val chain = history.filter { sameWireSlot(it,winner) }.associateBy { it.revision }
    return history.filter { terminalOccurrence(it) && sameOccurrenceDecision(it,winner) &&
        it.revision.counter > rival.revision.counter }.mapNotNull { witness ->
        val path = mutableListOf<SyncEnvelope>()
        var current=witness
        repeat(512) {
            path += current
            val action=occurrenceOf(current) ?: return@mapNotNull null
            val counter=action.baseCounter ?: return@mapNotNull null
            val device=action.baseDevice ?: return@mapNotNull null
            if (counter>=current.revision.counter) return@mapNotNull null
            val base=SyncRevision(counter,device)
            if (base==rival.revision) return@mapNotNull path + rival
            current=chain[base] ?: return@mapNotNull null
        }
        null
    }.minWithOrNull(compareBy<List<SyncEnvelope>>({ it.size }, { it.first().revision }))
}

/** A legacy terminal confirmation is an actual strictly newer terminal
 * envelope with an independently observed exact same-slot, same-decision
 * terminal parent. A base hint by itself is not proof. */
internal fun confirmedLegacyTerminalPair(winner: SyncEnvelope, history: Collection<SyncEnvelope>): List<SyncEnvelope>? {
    if (!terminalOccurrence(winner) || winner.change.schemaVersion != 1) return null
    val action=occurrenceOf(winner) ?: return null
    if (action.scheduleEpoch != null) return null
    val counter=action.baseCounter ?: return null
    val device=action.baseDevice ?: return null
    if (counter >= winner.revision.counter) return null
    val parent=history.singleOrNull { it.revision == SyncRevision(counter,device) &&
        terminalOccurrence(it) && sameOccurrenceDecision(it,winner) } ?: return null
    return listOf(winner,parent)
}

/** A superseded terminal witness remains useful only when its
 * actual decision agrees with the chosen/current terminal value. */
internal fun confirmedLegacyTerminalHistory(winner: SyncEnvelope, history: Collection<SyncEnvelope>): List<SyncEnvelope>? =
    history.filter { terminalOccurrence(it) && sameOccurrenceDecision(it,winner) }
        .mapNotNull { confirmedLegacyTerminalPair(it,history) }
        .maxByOrNull { it.first().revision }

internal fun terminalBranchCovered(rival: SyncEnvelope,winner: SyncEnvelope,history: Collection<SyncEnvelope>): Boolean =
    terminalBranchPath(rival,winner,history)!=null

/** Preserve only current per-author variants and observed causal paths that
 * prove a retained terminal semantic group over a distinct current rival. */
internal fun occurrenceProofWitnesses(rows: Collection<SyncEnvelope>): Set<SyncEnvelope> {
    val current=currentOccurrenceVariants(rows)
    val keep=current.toMutableSet()
    for (winner in current.filter(::terminalOccurrence)) {
        for (rival in current) terminalBranchPath(rival,winner,rows)?.let { keep.addAll(it) }
    }
    return keep
}
