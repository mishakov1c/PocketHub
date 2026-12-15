package dev.mishakov.pockethub.wallet

import java.util.UUID

/** A typed, immutable DAG, scoped to one confirmed cloud. No wall clock chooses a winner. */
internal class WalletHistory(events: List<WalletEvent>) {
    private val records = events.associateBy { it.id }
    val tips: Map<UUID, List<WalletEvent>>
    val conflicts: Map<UUID, List<WalletEvent>>
    val live: Map<UUID, WalletReplica>

    init {
        require(records.size == events.size && events.size <= WALLET_MAX_EVENTS)
        val children = mutableMapOf<UUID, MutableList<UUID>>()
        val remaining = mutableMapOf<UUID, Int>()
        val ready = ArrayDeque<UUID>()
        events.forEach { row ->
            remaining[row.id] = row.parents.size
            if (row.parents.isEmpty()) ready.addLast(row.id)
            row.parents.forEach { parent ->
                val previous = requireNotNull(records[parent])
                require(previous.card == row.card && (previous.value != null || row.value == null))
                children.getOrPut(parent) { mutableListOf() }.add(row.id)
            }
        }
        // No recursion: a valid long offline history cannot overflow the stack.
        var visited = 0
        while (ready.isNotEmpty()) {
            val next = ready.removeFirst()
            visited++
            for (child in children[next].orEmpty()) {
                val count = remaining.getValue(child) - 1
                remaining[child] = count
                if (count == 0) ready.addLast(child)
            }
        }
        require(visited == records.size)
        tips = events.filter { it.id !in children }.sortedBy { it.id.toString() }.groupBy { it.card }
        require(tips.values.all { it.size <= 64 })
        conflicts = tips.filterValues { group -> group.any { it.value != group.first().value } }
        // Concurrent edits remain intact, never randomly selected. A deletion suppresses
        // stale descendants of the old live branch, even when the other phone was offline.
        live = tips.filterKeys { it !in conflicts }
            .mapNotNull { (card, group) -> group.first().value?.let { card to it } }
            .sortedWith(compareByDescending<Pair<UUID, WalletReplica>> { it.second.position }
                .thenBy { it.first.toString() }).toMap()
    }

    fun change(card: UUID, value: WalletReplica?, expected: List<UUID>): WalletEvent {
        val group = tips[card].orEmpty()
        require(card !in conflicts && group.map { it.id } == expected)
        require(group.none { it.value == null })
        return WalletEvent(UUID.randomUUID(), card, expected, value)
    }

    fun resolve(card: UUID, expected: List<UUID>, selected: UUID): List<WalletEvent> {
        val choices = requireNotNull(conflicts[card])
        require(expected == choices.map { it.id })
        val winner = choices.single { it.id == selected }
        val removed = choices.any { it.value == null }
        val merged = WalletEvent(UUID.randomUUID(), card, expected, if (removed) null else winner.value)
        if (!removed || winner.value == null) return listOf(merged)
        // Explicit recovery of an edited/deleted conflict creates a different card.
        return listOf(merged, WalletEvent(UUID.randomUUID(), UUID.randomUUID(), emptyList(), winner.value))
    }
}

/** pin is local only: provider + account + folder + credential epoch + installation + space. */
internal data class WalletPin(val space: UUID, val tag: String) {
    init { require(tag.matches(Regex("[0-9a-f]{64}"))) }
    override fun toString() = "WalletPin([redacted])"
}

/**
 * No observer infers a delete from a missing list row. Mutations produce explicit events.
 * A staged ciphertext is part of the durable state BEFORE its create-only upload.
 */
internal data class WalletJournal(
    val pin: WalletPin? = null,
    val active: Boolean = false,
    val keys: Set<String> = emptySet(),
    val records: List<WalletEvent> = emptyList(),
    val known: Map<UUID, String> = emptyMap(),
    val staged: Map<UUID, String> = emptyMap(),
    val retained: Map<UUID, UUID> = emptyMap()
) {
    val history = WalletHistory(records)
    // A visible local variant remains readable in an edit/edit conflict. A new
    // install never selects a random branch; any tombstone suppresses display.
    val visible: Map<UUID, WalletReplica> = (history.live + retained.mapValues { (card, id) ->
        val variants = history.conflicts.getValue(card)
        require(variants.none { it.value == null })
        requireNotNull(variants.single { it.id == id }.value)
    }).toList().sortedWith(compareByDescending<Pair<UUID, WalletReplica>> { it.second.position }
        .thenBy { it.first.toString() }).toMap()
    init {
        require(!active || pin != null)
        require((pin == null) == keys.isEmpty())
        require(keys.size <= WALLET_MAX_KEYS && keys.all(WalletArea.KEYS::accepts))
        val ids = records.mapTo(mutableSetOf()) { it.id }
        require(ids.containsAll(known.keys) && ids.containsAll(staged.keys))
        require(known.keys.none { it in staged } && (pin != null || (known.isEmpty() && staged.isEmpty())))
        require(known.values.all { it.matches(Regex("[a-f0-9]{64}")) })
        require(staged.values.all { it.length <= WALLET_OBJECT_BUDGET })
    }
    val pending get() = records.size - known.size

    fun edit(card: UUID, value: WalletReplica?, expected: List<UUID>): WalletJournal =
        copy(records = records + history.change(card, value, expected))

    fun resolve(card: UUID, expected: List<UUID>, selected: UUID): WalletJournal =
        copy(records = records + history.resolve(card, expected, selected), retained = retained - card)

    override fun toString() = "WalletJournal([redacted])"
}

internal interface WalletJournalPort {
    fun snapshot(): WalletJournal
    fun matches(expected: WalletJournal): Boolean = snapshot() == expected
    /** Atomic: false means a local save, disable or another operation already changed state. */
    fun commit(expected: WalletJournal, next: WalletJournal): Boolean
}
