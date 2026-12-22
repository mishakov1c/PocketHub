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
import dev.mishakov.pockethub.modules.PocketHubModule
import dev.mishakov.pockethub.sync.transport.SyncHttpStatusException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.SupervisorJob

internal fun retryShoppingSync(error: Exception): Boolean = when (error) {
    is ShoppingConcurrentEdit -> true
    is SyncHttpStatusException -> error.status == 408 || error.status == 429 || error.status in 500..599
    is javax.net.ssl.SSLException -> false
    is SocketTimeoutException, is ConnectException, is UnknownHostException -> true
    is IOException -> error.message == "Cloud request failed" || error.message == "Cloud request timed out"
    else -> false
}

/** One persisted, network-constrained slot; job arguments never contain account data. */
internal object ShoppingSyncScheduler {
    private fun rejected(app: Context) {
        DeliveryJournal.record(app, DeliverySource.LIST_SYNC, DeliveryStep.REJECTED, trace = DeliveryTrace.fresh())
    }

    const val ID = 8521
    private var running = false
    private var dirty = false

    internal fun active(app: Context, pendingOnly: Boolean): Boolean = try {
        val history = if (PocketHubModule.isEnabled(app, PocketHubModule.SHOPPING))
            ShoppingLocal(app).read().history else null
        history?.active == true && (!pendingOnly || history.pending > 0)
    } catch (_: Exception) { false }

    @Synchronized
    fun request(context: Context, pendingOnly: Boolean = false) {
        val app = context.applicationContext
        if (!active(app, pendingOnly)) return
        if (running) { dirty = true; return }
        try {
            val scheduler = app.getSystemService(JobScheduler::class.java) ?: return rejected(app)
            if (scheduler.getPendingJob(ID) == null) schedule(app, scheduler)
        } catch (_: RuntimeException) {
            rejected(app)
            // The durable outbox is not discarded if the OS rejects scheduling.
        }
    }

    private fun schedule(app: Context, scheduler: JobScheduler) {
        val info = JobInfo.Builder(ID, ComponentName(app, ShoppingSyncJobService::class.java))
            .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
            .setPersisted(true)
            .setBackoffCriteria(30_000, JobInfo.BACKOFF_POLICY_EXPONENTIAL)
            .build()
        if (scheduler.schedule(info) != JobScheduler.RESULT_SUCCESS)
            rejected(app)
    }

    @Synchronized fun started() { running = true; dirty = false }

    @Synchronized fun stopped() { running = false; dirty = false }

    @Synchronized
    fun finished(context: Context, retry: Boolean, finishPlatform: (Boolean) -> Unit) {
        val again = dirty
        running = false
        dirty = false
        finishPlatform(retry)
        if (again && !retry && active(context, pendingOnly = false)) {
            try {
                val scheduler = context.getSystemService(JobScheduler::class.java) ?: return rejected(context)
                schedule(context, scheduler)
            } catch (_: RuntimeException) { rejected(context) }
        }
    }

    @Synchronized
    fun cancel(context: Context) {
        dirty = false
        context.getSystemService(JobScheduler::class.java)?.cancel(ID)
    }
}

class ShoppingSyncJobService : JobService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val runner by lazy { ShoppingJobRunner(applicationContext, DeliverySource.LIST_SYNC, scope) }

    override fun onStartJob(params: JobParameters): Boolean {
        ShoppingSyncScheduler.started()
        runner.start(work = {
            val app = applicationContext
            shoppingCloud(app, ShoppingLocal(app), DeliverySource.LIST_SYNC).sync()
        }) { error ->
            val retry = error != null && retryShoppingSync(error)
            ShoppingSyncScheduler.finished(applicationContext, retry) { jobFinished(params, it) }
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        runner.cancel(DeliveryStop.read(params))
        ShoppingSyncScheduler.stopped()
        return PocketHubModule.isEnabled(applicationContext, PocketHubModule.SHOPPING)
    }

    override fun onDestroy() {
        if (runner.cancel()) ShoppingSyncScheduler.stopped()
        scope.cancel()
        super.onDestroy()
    }
}
