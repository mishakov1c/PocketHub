package dev.mishakov.pockethub

import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.mutableIntStateOf
import androidx.lifecycle.lifecycleScope
import dev.mishakov.pockethub.data.ReminderDatabase
import dev.mishakov.pockethub.data.ReminderRepository
import dev.mishakov.pockethub.notifications.ReminderScheduler
import dev.mishakov.pockethub.notifications.ReminderDiagnostics
import dev.mishakov.pockethub.ui.RemindersScreen
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    private lateinit var scheduler: ReminderScheduler
    private val permissionRevision = mutableIntStateOf(0)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ReminderDiagnostics.record(applicationContext, "ACTIVITY_CREATE")
        val dao = ReminderDatabase.getInstance(applicationContext).reminderDao()
        scheduler = ReminderScheduler(applicationContext, dao)
        val repository = ReminderRepository(dao)

        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                RemindersScreen(repository, scheduler, permissionRevision.intValue)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        ReminderDiagnostics.recordState(applicationContext, "ACTIVITY_RESUME")
        permissionRevision.intValue++
        lifecycleScope.launch {
            try {
                scheduler.reconcile("activity-resume")
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                ReminderDiagnostics.record(applicationContext, "ACTIVITY_RECONCILE_ERROR", error)
                Log.e("PocketHubReminder", "Unable to reconcile on resume", error)
            }
        }
    }

    override fun onStop() {
        ReminderDiagnostics.recordState(applicationContext, "ACTIVITY_STOP")
        super.onStop()
    }
}
