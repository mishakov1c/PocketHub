package dev.mishakov.pockethub

import android.content.Intent
import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.mutableIntStateOf
import androidx.lifecycle.lifecycleScope
import dev.mishakov.pockethub.data.ReminderDatabase
import dev.mishakov.pockethub.data.ReminderRepository
import dev.mishakov.pockethub.navigation.NavigationState
import dev.mishakov.pockethub.navigation.PocketHubDestination
import dev.mishakov.pockethub.notifications.ReminderDiagnostics
import dev.mishakov.pockethub.notifications.ReminderScheduler
import dev.mishakov.pockethub.ui.PocketHubNavHost
import dev.mishakov.pockethub.ui.theme.PocketHubTheme
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    companion object {
        /** Set by reminder notifications so a tap opens the reminders tool, not Home. */
        const val EXTRA_OPEN_REMINDERS = "dev.mishakov.pockethub.OPEN_REMINDERS"
    }

    private lateinit var scheduler: ReminderScheduler
    private var navigation: NavigationState? = null
    private val permissionRevision = mutableIntStateOf(0)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ReminderDiagnostics.record(applicationContext, "ACTIVITY_CREATE")
        val dao = ReminderDatabase.getInstance(applicationContext).reminderDao()
        scheduler = ReminderScheduler(applicationContext, dao)
        val repository = ReminderRepository(dao)

        val navigation = NavigationState(initialDestination(intent))
        this.navigation = navigation

        setContent {
            PocketHubTheme {
                PocketHubNavHost(
                    navigation = navigation,
                    repository = repository,
                    scheduler = scheduler,
                    permissionRevision = permissionRevision.intValue
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.getBooleanExtra(EXTRA_OPEN_REMINDERS, false)) {
            navigation?.openFromExternal(PocketHubDestination.Reminders)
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

    private fun initialDestination(intent: Intent?): PocketHubDestination =
        if (intent?.getBooleanExtra(EXTRA_OPEN_REMINDERS, false) == true) {
            PocketHubDestination.Reminders
        } else {
            PocketHubDestination.Home
        }
}
