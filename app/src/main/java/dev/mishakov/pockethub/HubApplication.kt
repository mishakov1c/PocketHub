package dev.mishakov.pockethub

import android.app.Application
import android.net.ConnectivityManager
import android.net.Network
import dev.mishakov.pockethub.data.ReminderDatabase
import dev.mishakov.pockethub.sync.AndroidSyncConfigSource
import dev.mishakov.pockethub.sync.ReminderCloudSync
import dev.mishakov.pockethub.sync.ReminderSyncJob
import dev.mishakov.pockethub.widget.ReminderWidgetRuntime
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collect

class HubApplication : Application() {
    private var scope: CoroutineScope? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    override fun onCreate() {
        super.onCreate()
        ReminderWidgetRuntime.start(this)
        // Most profiles have no cloud configured; do not open Room or start
        // background coroutines just to discover that there is nothing to sync.
        if (AndroidSyncConfigSource(this).load() != null) startSyncObserver()
    }

    @Synchronized
    internal fun startSyncObserver() {
        if (scope != null) return
        val worker = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        scope = worker
        worker.launch {
            val database = ReminderDatabase.getInstance(this@HubApplication)
            val cloud = ReminderCloudSync(this@HubApplication, database)
            database.syncDao().pendingCounter().collect { counter ->
                if (cloud.configured() && cloud.connected()) {
                    ReminderSyncJob.schedulePeriodic(this@HubApplication)
                    if (counter > 0) ReminderSyncJob.schedulePending(this@HubApplication)
                }
            }
        }
        val cm = getSystemService(ConnectivityManager::class.java)
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                worker.launch {
                    val cloud = ReminderCloudSync(this@HubApplication, ReminderDatabase.getInstance(this@HubApplication))
                    if (cloud.configured() && cloud.connected())
                        ReminderSyncJob.schedulePending(this@HubApplication)
                }
            }
        }
        try {
            cm.registerDefaultNetworkCallback(callback)
            networkCallback = callback
        } catch (_: SecurityException) { /* periodic network-constrained job remains */ }
    }

    override fun onTerminate() {
        networkCallback?.let {
            runCatching { getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(it) }
        }
        scope?.cancel()
        super.onTerminate()
    }
}
