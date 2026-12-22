package dev.mishakov.pockethub.sync

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * One mutex for manual operations, connection changes and automatic exchanges.
 * Waiters own their own coroutine. They never cancel (or keep alive) another
 * caller's request, and only reuse a successful, complete pass.
 */
internal class AutomaticSyncGate<K : Any> {
    private class Batch<K>(var receipt: Receipt<K>? = null)
    private class Receipt<K>(val generation: Any, val target: K, val result: SyncPassResult)

    private val lock = Mutex()
    @Volatile private var arrivals = Batch<K>()
    private var generation = Any()

    suspend fun <T> exclusive(block: suspend () -> T): T = lock.withLock {
        generation = Any() // A manual operation or rebind invalidates older receipts.
        block()
    }

    suspend fun automatic(
        target: suspend () -> K?,
        pending: suspend () -> Boolean,
        onWait: () -> Unit,
        onJoined: () -> Unit,
        perform: suspend (key: K, beforeInventory: () -> Unit) -> SyncPassResult
    ): SyncPassResult {
        val ticket = arrivals
        if (!lock.tryLock()) {
            onWait()
            lock.lock()
        }
        try {
            currentCoroutineContext().ensureActive()
            // Never use a binding or credentials captured before waiting.
            val current = target() ?: run {
                generation = Any()
                return SyncPassResult(0, 0, false)
            }
            val receipt = ticket.receipt
            if (receipt != null && receipt.generation === generation &&
                receipt.target == current && !pending()
            ) {
                onJoined()
                return receipt.result
            }
            generation = Any()
            val batch = arrivals
            val result = perform(current) {
                // A trigger arriving after the provider listing begins might
                // see new data. Give it a new batch, even if this pass succeeds.
                if (arrivals === batch) arrivals = Batch()
            }
            currentCoroutineContext().ensureActive()
            if (arrivals !== batch && !result.morePending && result.conflicts == 0) {
                // Only callers already waiting can still reference these batches.
                // No static cache of results or credentials survives the pass.
                val success = Receipt(generation, current, result)
                batch.receipt = success
                ticket.receipt = success
            }
            return result
        } finally {
            lock.unlock()
        }
    }
}
