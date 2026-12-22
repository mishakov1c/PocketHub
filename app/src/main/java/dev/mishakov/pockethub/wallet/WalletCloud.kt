package dev.mishakov.pockethub.wallet

import java.util.UUID
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Only reachable through an explicitly confirmed, separately pinned profile. */
internal interface WalletPrivateSpace {
    val pin: WalletPin
    /** Must fail closed if the local profile, credential epoch or parent space changed. */
    suspend fun checkIdentity()
    suspend fun names(area: WalletArea): List<String>?
    suspend fun createFolder(area: WalletArea)
    suspend fun verifyCreateOnly(area: WalletArea)
    suspend fun read(area: WalletArea, name: String): String
    suspend fun createOnly(area: WalletArea, name: String, body: String)
}

internal class WalletPreview internal constructor(
    internal val owner: WalletCloud, internal val before: WalletJournal,
    internal val fingerprint: WalletInventory, val incoming: Int, val conflicts: Int,
    val changed: Int, val hidden: Int, val outgoing: Int
) {
    val local get() = before.visible.size
    val createsKey get() = fingerprint.keys.isNullOrEmpty()
}

internal data class WalletInventory(val keys: Set<String>?, val files: Set<String>?, val hashes: Map<UUID, String>) {
    override fun toString() = "WalletInventory([redacted])"
}

private class FullWalletView(
    val fingerprint: WalletInventory, val keys: Map<String, WalletKey>,
    val records: List<WalletEvent>, val ciphertexts: Map<UUID, String>, val bytes: Int
) : AutoCloseable {
    override fun close() = keys.values.forEach { it.close() }

    fun merge(before: WalletJournal, pin: WalletPin): WalletJournal {
        val hashes = fingerprint.hashes
        require(keys.keys.containsAll(before.keys))
        require(before.known.all { (id, hash) -> hashes[id] == hash })
        val previous = before.records.associateBy { it.id }
        val incoming = records.filter { row ->
            val local = previous[row.id]
            if (local == null) true else {
                require(row == local)
                if (row.id !in before.known) require(before.staged[row.id] == ciphertexts[row.id])
                false
            }
        }
        if (keys.isEmpty()) {
            require(records.isEmpty() && before.pin == null)
            return before
        }
        val merged = before.records + incoming
        val retained = WalletHistory(merged).conflicts.mapNotNull { (id, versions) ->
            if (versions.any { it.value == null }) null else
                versions.firstOrNull { it.value == before.visible[id] }?.let { id to it.id }
        }.toMap()
        return WalletJournal(pin, true, keys.keys.toSet(), merged,
            hashes, before.staged.filterKeys { it !in hashes }, retained)
    }
}

/** Full authenticated inventories, never date-based conflict selection or deletion by absence. */
internal class WalletCloud(private val disk: WalletJournalPort, private val space: WalletPrivateSpace) {
    private val serial = Mutex()
    private val pin = space.pin

    private suspend fun guard(expected: WalletJournal) {
        currentCoroutineContext().ensureActive()
        require(expected.pin == null || expected.pin == pin)
        require(space.pin == pin)
        if (!disk.matches(expected)) throw WalletPreviewChanged()
        space.checkIdentity()
        currentCoroutineContext().ensureActive()
        require(space.pin == pin)
        if (!disk.matches(expected)) throw WalletPreviewChanged()
    }

    private suspend fun list(area: WalletArea): Set<String>? {
        val items = space.names(area) ?: return null
        require(items.size <= area.limit && items.all(area::accepts) && items.distinct().size == items.size)
        return items.toSortedSet()
    }

    private suspend fun inspect(expected: WalletJournal, initial: Boolean): FullWalletView {
        guard(expected)
        val keyList = list(WalletArea.KEYS)
        val files = list(WalletArea.EVENTS)
        val empty = files.isNullOrEmpty() && keyList.isNullOrEmpty()
        if (!empty || !initial || expected.pin != null) {
            require(keyList != null && keyList.isNotEmpty() && files != null)
        }
        require(keyList.orEmpty().containsAll(expected.keys))
        val keys = linkedMapOf<String, WalletKey>()
        val hashes = linkedMapOf<UUID, String>()
        val records = mutableListOf<WalletEvent>()
        val bodies = linkedMapOf<UUID, String>()
        var size = 0
        try {
            for (name in keyList.orEmpty()) {
                currentCoroutineContext().ensureActive()
                val record = space.read(WalletArea.KEYS, name)
                keys[name] = WalletKey.read(pin.space, name, record)
            }
            for (name in files.orEmpty()) {
                currentCoroutineContext().ensureActive()
                val record = space.read(WalletArea.EVENTS, name)
                require(record.length <= WALLET_OBJECT_BUDGET)
                size += record.length
                require(size <= WALLET_BYTE_BUDGET)
                val keyRef = record.substringBeforeLast('.').removePrefix("we1.")
                val event = requireNotNull(keys[keyRef]).open(name, record)
                require(bodies.put(event.id, record) == null)
                hashes[event.id] = walletDigest(record.encodeToByteArray())
                records.add(event)
            }
            // Validate the remote graph itself. Local rows may not plug holes in a truncated listing.
            WalletHistory(records)
            require(list(WalletArea.KEYS) == keyList && list(WalletArea.EVENTS) == files)
            guard(expected)
            return FullWalletView(WalletInventory(keyList, files, hashes), keys, records, bodies, size)
        } catch (failure: Throwable) {
            keys.values.forEach { it.close() }
            throw failure
        }
    }

    suspend fun preview(): WalletPreview = serial.withLock {
        val before = disk.snapshot()
        require(!before.active)
        inspect(before, initial = true).use { view ->
            val combined = view.merge(before, pin)
            WalletPreview(this, before, view.fingerprint,
                WalletHistory(view.records).live.size, combined.history.conflicts.size,
                combined.visible.count { (id, card) -> before.visible[id] != card },
                (before.visible.keys - combined.visible.keys).size, combined.pending)
        }
    }

    private suspend fun publish(expected: WalletJournal, area: WalletArea, name: String, body: String) {
        require(area.accepts(name))
        guard(expected)
        space.createOnly(area, name, body)
        // An HTTP 202, an existing-object conflict, or a lost response is not an acknowledgement.
        guard(expected)
        require(space.read(area, name) == body)
    }

    suspend fun enable(preview: WalletPreview): WalletJournal = serial.withLock {
        val before = preview.before
        walletEnableStep(WalletEnableStep.RECHECK) {
            require(preview.owner === this && !before.active)
            inspect(before, initial = true).use { current ->
                if (current.fingerprint != preview.fingerprint) throw WalletPreviewChanged()
                current.merge(before, pin)
            }
        }
        var newKey: String? = null
        if (preview.createsKey) walletEnableStep(WalletEnableStep.FOLDERS) {
            require(before.pin == null)
            for (area in WalletArea.entries) {
                guard(before)
                if (list(area) == null) {
                    space.createFolder(area)
                    requireNotNull(list(area))
                }
            }
        }
        // Prove that neither remote folder permits overwriting before any
        // new cloud key is created or local consent committed.
        walletEnableStep(WalletEnableStep.CONDITIONAL_WRITE) {
            for (area in WalletArea.entries) {
                guard(before)
                space.verifyCreateOnly(area)
            }
        }
        val enabled = walletEnableStep(WalletEnableStep.KEYS) {
            if (preview.createsKey) {
                // A concurrent first pairing may already have supplied a valid root.
                // A non-empty history, even on a brand-new phone, NEVER causes regeneration.
                inspect(before, initial = true).use { view ->
                    require(view.records.isEmpty())
                    if (view.keys.isEmpty()) WalletKey.fresh(pin.space).use { key ->
                        newKey = key.name
                        publish(before, WalletArea.KEYS, key.name, key.export())
                    }
                }
            }
            inspect(before, initial = false).use { view ->
                require(view.fingerprint.hashes == preview.fingerprint.hashes)
                require(view.keys.keys.containsAll(preview.fingerprint.keys.orEmpty()))
                newKey?.let { require(it in view.keys) }
                view.merge(before, pin)
            }
        }
        walletEnableStep(WalletEnableStep.CONSENT) {
            guard(before)
            check(disk.commit(before, enabled))
        }
        walletEnableStep(WalletEnableStep.FIRST_EXCHANGE) { exchange(enabled) }
    }

    // This is a local operation even if the network is missing or credentials have changed.
    fun disable() {
        val state = disk.snapshot()
        check(disk.commit(state, state.copy(active = false)))
    }

    suspend fun synchronize(): WalletJournal = serial.withLock {
        val before = disk.snapshot()
        require(before.active && before.pin == pin)
        exchange(before)
    }

    private suspend fun exchange(before: WalletJournal): WalletJournal {
        val scheduled = inspect(before, initial = false).use { view ->
            val combined = view.merge(before, pin)
            val key = view.keys.values.first()
            val seals = linkedMapOf<UUID, String>()
            var total = view.bytes
            for (row in combined.records) {
                if (row.id in combined.known) continue
                val cached = combined.staged[row.id]
                val encrypted = if (cached == null) key.seal(row) else {
                    val ref = cached.substringBeforeLast('.').removePrefix("we1.")
                    require(requireNotNull(view.keys[ref]).open(row.filename, cached) == row)
                    cached
                }
                require(encrypted.length <= WALLET_OBJECT_BUDGET)
                total += encrypted.length
                require(total <= WALLET_BYTE_BUDGET)
                seals[row.id] = encrypted
            }
            combined.copy(staged = seals)
        }
        guard(before)
        check(disk.commit(before, scheduled))
        if (scheduled.staged.isEmpty()) return scheduled
        // Upload parents before their children even after decoding a persisted journal in arbitrary order.
        val remaining = scheduled.staged.toMutableMap()
        while (remaining.isNotEmpty()) {
            val next = scheduled.records.filter { it.id in remaining && it.parents.none(remaining::containsKey) }
            require(next.isNotEmpty())
            for (event in next) {
                publish(scheduled, WalletArea.EVENTS, event.filename, remaining.getValue(event.id))
                remaining.remove(event.id)
            }
        }
        val confirmed = inspect(scheduled, initial = false).use { view ->
            val state = view.merge(scheduled, pin)
            require(state.pending == 0 && state.staged.isEmpty())
            state
        }
        guard(scheduled)
        check(disk.commit(scheduled, confirmed))
        return confirmed
    }
}
