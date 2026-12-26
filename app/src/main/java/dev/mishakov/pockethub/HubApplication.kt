package dev.mishakov.pockethub

import android.app.Application
import android.net.ConnectivityManager
import android.net.Network
import dev.mishakov.pockethub.data.ReminderDatabase
import dev.mishakov.pockethub.sync.AndroidSyncConfigSource
import dev.mishakov.pockethub.sync.SyncHealth
import dev.mishakov.pockethub.sync.SyncWindow
import dev.mishakov.pockethub.sync.ReminderSyncJob
import dev.mishakov.pockethub.sync.ReminderCloudSync
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collect

class HubApplication : Application() {
    private var scope: CoroutineScope? = null
    private val recovery = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var syncWindow: SyncWindow? = null

    override fun onCreate() {
        super.onCreate()
        recovery.launch { dev.mishakov.pockethub.sync.RetiredReminderWake.remove(this@HubApplication) }
        // Reconcile an existing opt-in after process restart. No Data Layer calls for untouched profiles.
        if (java.io.File(noBackupFilesDir, "pw010-media-pc-v1").exists()) recovery.launch {
            val config = runCatching { dev.mishakov.pockethub.mediapc.MediaPcStore(this@HubApplication).read() }
                .getOrDefault(dev.mishakov.pockethub.mediapc.MediaPcConfig())
            dev.mishakov.pockethub.mediapc.MediaPcCapability.reconcile(this@HubApplication, config)
        }
        // Most profiles have no cloud configured; do not open Room or start
        // background coroutines just to discover that there is nothing to sync.
        recovery.launch {
            val app = this@HubApplication
            val cm = getSystemService(ConnectivityManager::class.java)
            // The persisted job resumes pending work even if this process never observes the network.
            dev.mishakov.pockethub.shopping.ShoppingSyncScheduler.request(app, pendingOnly = true)
            dev.mishakov.pockethub.shopping.ShoppingPullScheduler.reconcile(app)
            if (cm != null) {
                val initial = cm.activeNetwork
                var first = true
                runCatching {
                    cm.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                        override fun onAvailable(network: Network) {
                            val startup = first && network == initial
                            first = false
                            if (!startup) recovery.launch {
                                dev.mishakov.pockethub.shopping.ShoppingSyncScheduler.request(app)
                            }
                        }
                    })
                }
            }
        }
        val config = AndroidSyncConfigSource(this)
        if (config.savedProvider() != null) startSyncObserver()
        if (config.credentialRevision() != null) recovery.launch {
            val database = ReminderDatabase.getInstance(this@HubApplication)
            try {
                ReminderCloudSync(this@HubApplication, database, config).restoreConflictDelivery()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Existing outbox remains available for a manual exchange.
            }
        }
    }

    @Synchronized
    internal fun startSyncObserver() {
        if (scope != null || !SyncHealth.enabled(this)) return
        val worker = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        scope = worker
        worker.launch {
            val database = ReminderDatabase.getInstance(this@HubApplication)
            database.syncDao().pendingCounter().collect { counter ->
                if (database.syncDao().connection() != null) {
                    ReminderSyncJob.schedulePeriodic(this@HubApplication)
                    if (counter > 0) ReminderSyncJob.schedulePending(this@HubApplication)
                }
            }
        }
        val cm = getSystemService(ConnectivityManager::class.java)
        val atRegistration = runCatching { cm.activeNetwork }.getOrNull()
        val callback = object : ConnectivityManager.NetworkCallback() {
            private var first = true
            override fun onAvailable(network: Network) {
                val initial = first && network == atRegistration
                first = false
                worker.launch {
                    val dao = ReminderDatabase.getInstance(this@HubApplication).syncDao()
                    if (dao.connection() == null) return@launch
                    // Android also announces the current default network on registration.
                    // Do not create another automatic pass on every cold job start.
                    if (!initial || dao.pending(1).isNotEmpty()) ReminderSyncJob.schedulePending(this@HubApplication,
                        dev.mishakov.pockethub.notifications.ExchangeReason.NETWORK)
                    else ReminderSyncJob.requestCatchUp(this@HubApplication, SyncWindow.Signal.NETWORK)
                }
            }
        }
        try {
            cm.registerDefaultNetworkCallback(callback)
            networkCallback = callback
        } catch (_: RuntimeException) { /* periodic network-constrained job remains */ }
        syncWindow = runCatching { SyncWindow().also { it.register(this) } }.getOrNull()
    }

    @Synchronized
    internal fun stopSyncObserver() {
        scope?.cancel()
        scope = null
        syncWindow?.let { runCatching { unregisterReceiver(it) } }
        syncWindow = null
        networkCallback?.let {
            runCatching { getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(it) }
        }
        networkCallback = null
    }

    override fun onTerminate() {
        recovery.cancel()
        stopSyncObserver()
        super.onTerminate()
    }
}
