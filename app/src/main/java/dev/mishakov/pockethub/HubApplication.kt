package dev.mishakov.pockethub

import android.app.Application
import dev.mishakov.pockethub.data.ReminderDatabase
import dev.mishakov.pockethub.sync.ReminderCloudSync
import dev.mishakov.pockethub.sync.ReminderSyncJob
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collect

class HubApplication : Application() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    override fun onCreate() {
        super.onCreate()
        scope.launch {
            val database = ReminderDatabase.getInstance(this@HubApplication)
            val cloud = ReminderCloudSync(this@HubApplication, database)
            database.syncDao().pendingCounter().collect { counter ->
                if (cloud.configured() && cloud.connected()) {
                    ReminderSyncJob.schedulePeriodic(this@HubApplication)
                    if (counter > 0) ReminderSyncJob.schedulePending(this@HubApplication)
                }
            }
        }
    }
}
