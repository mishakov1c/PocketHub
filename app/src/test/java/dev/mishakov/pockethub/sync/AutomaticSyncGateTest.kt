package dev.mishakov.pockethub.sync

import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart.UNDISPATCHED
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class AutomaticSyncGateTest {
    private val gate = AutomaticSyncGate<String>()
    private val calls = mutableListOf<String>()
    private val release = CompletableDeferred<Unit>()
    private val ok = SyncPassResult(1, 0, false)
    private var target: String? = "A"
    private var pending = false
    private var waits = 0
    private var joins = 0

    // UNDISPATCHED puts each caller at the chosen suspension point without sleeps.
    private suspend fun sync(
        exchange: suspend (() -> Unit) -> SyncPassResult = { seal -> seal(); ok }
    ) = gate.automatic(
        target = { target }, pending = { pending },
        onWait = { waits++ }, onJoined = { joins++ }
    ) { key, seal ->
        calls += key
        exchange(seal)
    }

    private suspend fun paused() = sync { seal -> release.await(); seal(); ok }

    @Test fun overlappingForegroundAndJobsShareOnlyThisInventory() = runBlocking<Unit> {
        val foreground = async(start = UNDISPATCHED) { paused() }
        val jobs = List(3) { async(start = UNDISPATCHED) { sync() } }
        assertEquals(3, waits)
        release.complete(Unit)
        assertEquals(ok, foreground.await())
        jobs.forEach { assertEquals(ok, it.await()) }
        assertEquals(3, joins)
        assertEquals(listOf("A"), calls)
        sync()
        assertEquals(2, calls.size) // no time-based suppression
    }

    @Test fun triggerAfterListingGetsANewPassEvenWhenNoOutboxExists() = runBlocking<Unit> {
        val owner = async(start = UNDISPATCHED) { sync { seal -> seal(); release.await(); ok } }
        val next = List(2) { async(start = UNDISPATCHED) { sync() } }
        release.complete(Unit)
        owner.await()
        next.forEach { it.await() }
        assertEquals(2, calls.size)
        assertEquals(1, joins)
    }

    @Test fun newLocalEditCannotBeHiddenByAnEarlierSuccessfulResult() = runBlocking<Unit> {
        val owner = async(start = UNDISPATCHED) { paused() }
        val job = async(start = UNDISPATCHED) { sync { seal -> seal(); pending = false; ok } }
        pending = true
        release.complete(Unit)
        owner.await()
        job.await()
        assertFalse(pending)
        assertEquals(2, calls.size)
    }

    @Test fun changedBindingIsReadOnlyAfterAcquiringLock() = runBlocking<Unit> {
        val owner = async(start = UNDISPATCHED) { paused() }
        val second = async(start = UNDISPATCHED) { sync() }
        target = "B"
        release.complete(Unit)
        owner.await()
        second.await()
        assertEquals(listOf("A", "B"), calls)
        assertEquals(0, joins)
    }

    @Test fun manualExchangeRunsAndInvalidatesAnOlderReceipt() = runBlocking<Unit> {
        val owner = async(start = UNDISPATCHED) { paused() }
        val manual = async(start = UNDISPATCHED) { gate.exclusive { calls += "manual" } }
        val job = async(start = UNDISPATCHED) { sync() }
        release.complete(Unit)
        owner.await()
        manual.await()
        job.await()
        assertEquals(listOf("A", "manual", "A"), calls)
    }

    @Test fun pausedOrDisconnectedWaiterDoesNotExchange() = runBlocking<Unit> {
        val owner = async(start = UNDISPATCHED) { paused() }
        val job = async(start = UNDISPATCHED) { sync() }
        target = null
        release.complete(Unit)
        owner.await()
        assertEquals(SyncPassResult(0, 0, false), job.await())
        assertEquals(1, calls.size)
        assertEquals(0, joins)
    }

    @Test fun cancellingAWaitingJobDoesNotCancelForegroundOrOtherWaiters() = runBlocking<Unit> {
        val foreground = async(start = UNDISPATCHED) { paused() }
        val stopped = async(start = UNDISPATCHED) { sync() }
        val other = async(start = UNDISPATCHED) { sync() }
        stopped.cancelAndJoin()
        assertTrue(foreground.isActive)
        release.complete(Unit)
        assertEquals(ok, foreground.await())
        assertEquals(ok, other.await())
        assertEquals(1, calls.size)
        assertEquals(1, joins)
    }

    @Test fun cancelledOwnerLeavesForegroundFreeToRetry() = runBlocking<Unit> {
        val stopped = async(start = UNDISPATCHED) { sync { awaitCancellation() } }
        val foreground = async(start = UNDISPATCHED) { sync() }
        stopped.cancelAndJoin()
        assertEquals(ok, foreground.await())
        assertEquals(2, calls.size)
        assertEquals(0, joins)
    }

    @Test fun failedOrIncompletePassNeverCompletesWaiters() = runBlocking<Unit> {
        for (incomplete in listOf(null, ok.copy(morePending = true), ok.copy(conflicts = 1))) {
            val resume = CompletableDeferred<Unit>()
            val owner = async(start = UNDISPATCHED) {
                try {
                    sync { seal -> resume.await(); seal(); incomplete ?: throw IOException("offline") }
                } catch (_: IOException) { null }
            }
            val job = async(start = UNDISPATCHED) { sync() }
            resume.complete(Unit)
            assertEquals(incomplete, owner.await())
            assertEquals(ok, job.await())
        }
        assertEquals(6, calls.size)
        assertEquals(0, joins)
    }
}
