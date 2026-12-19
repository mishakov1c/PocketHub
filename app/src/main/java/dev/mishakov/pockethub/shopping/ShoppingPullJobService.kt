package dev.mishakov.pockethub.shopping

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import dev.mishakov.pockethub.notifications.DeliveryJournal
import dev.mishakov.pockethub.notifications.DeliverySource
import dev.mishakov.pockethub.notifications.DeliveryStep
import dev.mishakov.pockethub.notifications.DeliveryStop
import dev.mishakov.pockethub.notifications.DeliveryTrace
import android.content.Context
import dev.mishakov.pockethub.sync.AndroidSyncConfigSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.withContext

internal object ShoppingPullScheduler {
    private fun rejected(app: Context) {
        DeliveryJournal.record(app, DeliverySource.LIST_PULL, DeliveryStep.REJECTED, trace = DeliveryTrace.fresh())
    }

    const val ID = 8522

    internal fun canKeep(context: Context): Boolean =
        ShoppingSyncScheduler.active(context, pendingOnly = false) &&
            AndroidSyncConfigSource(context).savedProvider() != null

    /** Runs on a lifecycle signal, not after the periodic job completes. */
    suspend fun reconcile(context: Context) = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        if (!canKeep(app)) {
            cancel(app)
            return@withContext
        }
        try {
            shoppingCloud(app, ShoppingLocal(app)).verifyPullBinding()
            ensure(app)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: ShoppingAccountChanged) {
            cancel(app)
        } catch (_: Exception) {
            // Temporarily unavailable binding: do not create a new periodic job.
        }
    }

    @Synchronized fun ensure(context: Context) {
        val app = context.applicationContext
        if (!ShoppingSyncScheduler.active(app, pendingOnly = false)) return
        try {
            val scheduler = app.getSystemService(JobScheduler::class.java) ?: return rejected(app)
            if (scheduler.getPendingJob(ID) != null) return
            val result = scheduler.schedule(JobInfo.Builder(ID, ComponentName(app, ShoppingPullJobService::class.java))
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setPersisted(true)
                .setPeriodic(15 * 60_000L)
                .build())
            if (result != JobScheduler.RESULT_SUCCESS)
                rejected(app)
        } catch (_: RuntimeException) {
            rejected(app)
            // Foreground sync and the separate outgoing job remain available.
        }
    }

    @Synchronized fun cancel(context: Context) {
        try { context.getSystemService(JobScheduler::class.java)?.cancel(ID) }
        catch (_: RuntimeException) { /* recheck consent before the next run */ }
    }
}

/** Separate service and job ID: neither scheduler cancels the other's running work. */
class ShoppingPullJobService : JobService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val runner by lazy { ShoppingJobRunner(applicationContext, DeliverySource.LIST_PULL, scope) }

    override fun onStartJob(params: JobParameters): Boolean {
        val app = applicationContext
        var disconnected = false
        runner.start(work = {
            withContext(Dispatchers.IO) {
                disconnected = !ShoppingPullScheduler.canKeep(app)
                if (disconnected) null else shoppingCloud(app, ShoppingLocal(app), DeliverySource.LIST_PULL).pull()
            }
        }) { error ->
            // Do not turn a periodic wake into an aggressive retry loop.
            jobFinished(params, false)
            if (disconnected || error is ShoppingAccountChanged) ShoppingPullScheduler.cancel(app)
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        runner.cancel(DeliveryStop.read(params))
        return false
    }

    override fun onDestroy() {
        runner.cancel()
        scope.cancel()
        super.onDestroy()
    }
}
