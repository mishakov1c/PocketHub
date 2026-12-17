package dev.mishakov.pockethub.shopping

import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import dev.mishakov.pockethub.modules.PocketHubModule
import dev.mishakov.pockethub.sync.transport.SyncHttpStatusException
import java.net.SocketTimeoutException
import javax.net.ssl.SSLException
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ShoppingSyncSchedulerTest {
    @Test fun onlyTransientFailuresAreRetried() {
        for (status in listOf(408, 429, 500, 503)) assertTrue(retryShoppingSync(SyncHttpStatusException(status)))
        for (status in listOf(400, 401, 403, 404, 409, 412)) assertFalse(retryShoppingSync(SyncHttpStatusException(status)))
        assertTrue(retryShoppingSync(SocketTimeoutException()))
        assertTrue(retryShoppingSync(ShoppingConcurrentEdit()))
        assertFalse(retryShoppingSync(SSLException("invalid certificate")))
        assertFalse(retryShoppingSync(ShoppingAccountChanged()))
    }

    @Test fun onlyAnEnabledAndConsentingStoreSchedulesOnePersistedJob() {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val disk = ShoppingLocal(app)
        val scheduler = app.getSystemService(JobScheduler::class.java)!!
        val before = disk.read()
        val history = ShoppingHistory("00000000-0000-4000-8000-000000000064", "a".repeat(64),
            true, emptyList(), emptySet())
        disk.compareAndSet(before, before.copy(history = history))
        ShoppingSyncScheduler.request(app)
        assertNull(scheduler.getPendingJob(ShoppingSyncScheduler.ID))
        PocketHubModule.setEnabled(app, PocketHubModule.SHOPPING, true)
        ShoppingSyncScheduler.request(app, pendingOnly = true)
        assertNull(scheduler.getPendingJob(ShoppingSyncScheduler.ID))
        repeat(3) { ShoppingSyncScheduler.request(app) }
        val jobs = scheduler.allPendingJobs.filter { it.id == ShoppingSyncScheduler.ID }
        assertEquals(1, jobs.size)
        assertTrue(jobs.single().isPersisted)
        assertEquals(JobInfo.NETWORK_TYPE_ANY, jobs.single().networkType)
        disk.disableCloud()
        ShoppingSyncScheduler.cancel(app)
        ShoppingSyncScheduler.request(app)
        assertNull(scheduler.getPendingJob(ShoppingSyncScheduler.ID))
    }
}
