package dev.mishakov.pockethub

import android.content.Intent
import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.enableEdgeToEdge
import androidx.activity.compose.setContent
import androidx.compose.runtime.mutableIntStateOf
import androidx.lifecycle.lifecycleScope
import dev.mishakov.pockethub.data.ReminderDatabase
import dev.mishakov.pockethub.data.ReminderRepository
import dev.mishakov.pockethub.data.timer.TimerRepository
import dev.mishakov.pockethub.model.timers.TimerKind
import dev.mishakov.pockethub.navigation.NavigationState
import dev.mishakov.pockethub.navigation.PocketHubDestination
import dev.mishakov.pockethub.notifications.ReminderDiagnostics
import dev.mishakov.pockethub.notifications.ReminderScheduler
import dev.mishakov.pockethub.timers.TimerService
import dev.mishakov.pockethub.ui.PocketHubNavHost
import dev.mishakov.pockethub.ui.theme.PocketHubTheme
import dev.mishakov.pockethub.update.UpdateController
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    companion object {
        /** Set by reminder notifications so a tap opens the reminders tool, not Home. */
        const val EXTRA_OPEN_REMINDERS = "dev.mishakov.pockethub.OPEN_REMINDERS"

        /** Set by timer notifications: open the timers tool, optionally on a tab. */
        const val EXTRA_OPEN_TIMERS = "dev.mishakov.pockethub.OPEN_TIMERS"
        const val EXTRA_TIMERS_TAB = "dev.mishakov.pockethub.TIMERS_TAB"
        private const val NAVIGATION_STATE = "pockethub.navigation"
    }

    private lateinit var scheduler: ReminderScheduler
    private lateinit var timerRepository: TimerRepository
    private var navigation: NavigationState? = null
    private val permissionRevision = mutableIntStateOf(0)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        ReminderDiagnostics.record(applicationContext, "ACTIVITY_CREATE")
        val database = ReminderDatabase.getInstance(applicationContext)
        val dao = database.reminderDao()
        scheduler = ReminderScheduler(applicationContext, dao)
        val repository = ReminderRepository(database)
        timerRepository = TimerRepository(database.timerDao())

        val navigation = savedInstanceState?.getStringArrayList(NAVIGATION_STATE)
            ?.let { NavigationState.restore(it) } ?: NavigationState(initialDestination(intent))
        this.navigation = navigation
        val versionName = packageManager.getPackageInfo(packageName, 0).versionName.orEmpty()
        val updates = UpdateController.get(this, versionName)

        setContent {
            PocketHubTheme {
                PocketHubNavHost(
                    navigation = navigation,
                    repository = repository,
                    timerRepository = timerRepository,
                    scheduler = scheduler,
                    permissionRevision = permissionRevision.intValue,
                    versionName = versionName,
                    updates = updates
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        when {
            intent.getBooleanExtra(EXTRA_OPEN_REMINDERS, false) ->
                navigation?.openFromExternal(PocketHubDestination.Reminders)
            intent.getBooleanExtra(EXTRA_OPEN_TIMERS, false) ->
                navigation?.openFromExternal(PocketHubDestination.Timers(timersTab(intent)))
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
            // Restore timers after boot or process death; the service invalidates
            // sessions whose monotonic anchor is no longer valid.
            try {
                if (timerRepository.sessionsNow().isNotEmpty()) {
                    TimerService.sync(applicationContext)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.w("PocketHubTimer", "Unable to sync timers on resume", error)
            }
        }
    }

    override fun onStop() {
        ReminderDiagnostics.recordState(applicationContext, "ACTIVITY_STOP")
        super.onStop()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putStringArrayList(NAVIGATION_STATE, navigation?.snapshot())
        super.onSaveInstanceState(outState)
    }

    private fun initialDestination(intent: Intent?): PocketHubDestination = when {
        intent == null -> PocketHubDestination.Home
        intent.getBooleanExtra(EXTRA_OPEN_REMINDERS, false) -> PocketHubDestination.Reminders
        intent.getBooleanExtra(EXTRA_OPEN_TIMERS, false) -> PocketHubDestination.Timers(timersTab(intent))
        else -> PocketHubDestination.Home
    }

    private fun timersTab(intent: Intent): TimerKind {
        val tab = intent.getStringExtra(EXTRA_TIMERS_TAB)
        return TimerKind.entries.firstOrNull { it.id == tab } ?: TimerKind.POMODORO
    }
}
