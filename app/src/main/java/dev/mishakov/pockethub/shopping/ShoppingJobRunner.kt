package dev.mishakov.pockethub.shopping

import android.content.Context
import dev.mishakov.pockethub.notifications.DeliveryJournal
import dev.mishakov.pockethub.notifications.DeliverySource
import dev.mishakov.pockethub.notifications.DeliveryStage
import dev.mishakov.pockethub.notifications.DeliveryStep
import dev.mishakov.pockethub.notifications.DeliveryStop
import dev.mishakov.pockethub.notifications.DeliveryTrace
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

/** One logical attempt, including time spent waiting for the cloud mutex. */
internal class ShoppingPass(
    private val context: Context?, val source: DeliverySource
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<ShoppingPass>
    val trace = DeliveryTrace.fresh()
    private var stage: DeliveryStage? = null
    private var closed = false

    // A stopped HTTP call can return late. Never overwrite STOP with a late success.
    @Synchronized fun event(step: DeliveryStep, at: DeliveryStage? = null, count: Int? = null) {
        if (closed || context == null) return
        if (at != null) stage = at
        DeliveryJournal.record(context, source, step, count = count, stage = at, trace = trace)
    }

    @Synchronized fun finish(result: ShoppingLocalState?, error: Exception?, stop: DeliveryStop? = null) {
        if (closed || context == null) return
        closed = true
        if (stop != null)
            DeliveryJournal.record(context, source, DeliveryStep.STOP, stage = stage, trace = trace, stop = stop)
        val step = when {
            error != null -> DeliveryStep.failure(error)
            result?.history?.active != true -> DeliveryStep.UNBOUND
            else -> DeliveryStep.OK
        }
        DeliveryJournal.record(context, source, step, stage = stage.takeIf { error != null }, trace = trace)
    }
}

/** JobService callbacks and the completion decision run on the main dispatcher. */
internal class ShoppingJobRunner(
    private val context: Context, private val source: DeliverySource, private val scope: CoroutineScope
) {
    private data class Running(val pass: ShoppingPass, val job: Job)
    private var active: Running? = null

    fun start(work: suspend () -> ShoppingLocalState?, complete: (Exception?) -> Unit) {
        cancel()
        val pass = ShoppingPass(context, source)
        pass.event(DeliveryStep.START)
        val worker = scope.launch(pass + DeliveryTrace.context(pass.trace), start = CoroutineStart.LAZY) {
            var failure: Exception? = null
            val result = try {
                work().also { ensureActive() }
            } catch (error: Exception) {
                failure = error
                null
            }
            // Only the current job may finish its platform callback or alter retry state.
            if (active?.pass !== pass) return@launch
            active = null
            pass.finish(result, failure)
            complete(failure)
        }
        active = Running(pass, worker)
        worker.start()
    }

    fun cancel(reason: DeliveryStop? = null): Boolean {
        val previous = active
        if (previous == null) {
            if (reason != null) DeliveryJournal.record(context, source, DeliveryStep.STOP,
                trace = DeliveryTrace.fresh(), stop = reason)
            return false
        }
        active = null
        // Also covers cancellation before LAZY starts and before acquiring the gate.
        previous.pass.finish(null, kotlinx.coroutines.CancellationException(), reason)
        previous.job.cancel()
        return true
    }
}
