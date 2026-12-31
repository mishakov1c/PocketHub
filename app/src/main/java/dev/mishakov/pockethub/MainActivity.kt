package dev.mishakov.pockethub

import android.content.Intent
import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.enableEdgeToEdge
import androidx.activity.compose.setContent
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.lifecycle.lifecycleScope
import dev.mishakov.pockethub.data.ReminderDatabase
import dev.mishakov.pockethub.data.ReminderRepository
import dev.mishakov.pockethub.data.timer.TimerRepository
import dev.mishakov.pockethub.model.timers.TimerKind
import dev.mishakov.pockethub.model.ReminderDates
import dev.mishakov.pockethub.navigation.NavigationState
import dev.mishakov.pockethub.navigation.PocketHubDestination
import dev.mishakov.pockethub.notifications.ReminderDiagnostics
import dev.mishakov.pockethub.notifications.ReminderNotifications
import dev.mishakov.pockethub.notifications.ReminderOccurrenceController
import dev.mishakov.pockethub.notifications.ReminderScheduler
import dev.mishakov.pockethub.sync.ReminderCloudSync
import dev.mishakov.pockethub.timers.TimerService
import dev.mishakov.pockethub.ui.PocketHubNavHost
import dev.mishakov.pockethub.ui.ReminderActionRequest
import dev.mishakov.pockethub.ui.theme.PocketHubTheme
import dev.mishakov.pockethub.update.UpdateController
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import dev.mishakov.pockethub.sync.ReminderSyncJob

class MainActivity : ComponentActivity() {
    companion object {
        /** Set by reminder notifications so a tap opens the reminders tool, not Home. */
        const val EXTRA_OPEN_REMINDERS = "dev.mishakov.pockethub.OPEN_REMINDERS"

        /** Set by timer notifications: open the timers tool, optionally on a tab. */
        const val EXTRA_OPEN_TIMERS = "dev.mishakov.pockethub.OPEN_TIMERS"
        const val EXTRA_TIMERS_TAB = "dev.mishakov.pockethub.TIMERS_TAB"

        /** Reminder body tap and occurrence action intents. */
        const val EXTRA_REMINDER_ID = "dev.mishakov.pockethub.REMINDER_ID"
        const val EXTRA_REMINDER_ACTION = "dev.mishakov.pockethub.REMINDER_ACTION"
        const val EXTRA_REMINDER_SERIES_ID = "dev.mishakov.pockethub.REMINDER_SERIES_ID"
        const val EXTRA_REMINDER_SLOTS = "dev.mishakov.pockethub.REMINDER_SLOTS"
        const val EXTRA_REMINDER_EFFECTIVE = "dev.mishakov.pockethub.REMINDER_EFFECTIVE"
        private const val NAVIGATION_STATE = "pockethub.navigation"
    }

    private lateinit var scheduler: ReminderScheduler
    private lateinit var timerRepository: TimerRepository
    private lateinit var cloudSync: ReminderCloudSync
    private var lastCloudSyncAt = 0L
    private var cloudPoll: Job? = null
    private var cloudPending: Job? = null
    private var cloudSend: Job? = null
    private var navigation: NavigationState? = null
    private val permissionRevision = mutableIntStateOf(0)
    private val reminderAction = mutableStateOf<ReminderActionRequest?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        ReminderDiagnostics.record(applicationContext, "ACTIVITY_CREATE")
        val database = ReminderDatabase.getInstance(applicationContext)
        val dao = database.reminderDao()
        scheduler = ReminderScheduler(applicationContext, dao, database.occurrenceDao())
        cloudSync = ReminderCloudSync(applicationContext, database)
        val repository = ReminderRepository(database)
        val occurrenceController = ReminderOccurrenceController(applicationContext, database)
        timerRepository = TimerRepository(database.timerDao())
        reminderAction.value = parseReminderAction(intent)

        val navigation = savedInstanceState?.getStringArrayList(NAVIGATION_STATE)
            ?.let { NavigationState.restore(it) } ?: NavigationState(initialDestination(intent))
        if (reminderAction.value != null) navigation.openFromExternal(PocketHubDestination.Reminders)
        this.navigation = navigation
        val versionName = packageManager.getPackageInfo(packageName, 0).versionName.orEmpty()
        val updates = UpdateController.get(this, versionName)

        setContent {
            PocketHubTheme {
                PocketHubNavHost(
                    navigation = navigation,
                    repository = repository,
                    occurrenceController = occurrenceController,
                    timerRepository = timerRepository,
                    scheduler = scheduler,
                    permissionRevision = permissionRevision.intValue,
                    versionName = versionName,
                    updates = updates,
                    openReminderId = null,
                    onOpenReminderHandled = {},
                    reminderAction = reminderAction.value,
                    onReminderActionHandled = {
                        reminderAction.value = null
                        clearReminderActionExtras()
                    }
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        reminderAction.value = parseReminderAction(intent)
        when {
            intent.getBooleanExtra(EXTRA_OPEN_REMINDERS, false) || reminderAction.value != null ->
                navigation?.openFromExternal(PocketHubDestination.Reminders)
            intent.getBooleanExtra(EXTRA_OPEN_TIMERS, false) ->
                navigation?.openFromExternal(PocketHubDestination.Timers(timersTab(intent)))
        }
    }

    override fun onResume() {
        super.onResume()
        lifecycleScope.launch(Dispatchers.IO) {
            dev.mishakov.pockethub.shopping.ShoppingSyncScheduler.request(applicationContext)
            dev.mishakov.pockethub.shopping.ShoppingPullScheduler.reconcile(applicationContext)
        }
        ReminderDiagnostics.recordState(applicationContext, "ACTIVITY_RESUME")
        lifecycleScope.launch(Dispatchers.IO) {
            // Diagnostics must not block local reminders or a foreground exchange.
            runCatching { ReminderSyncJob.recordOnResume(applicationContext) }
        }
        permissionRevision.intValue++
        cloudPoll?.cancel()
        cloudPoll = lifecycleScope.launch {
            while (true) {
                delay(60_000)
                cloudSync.synchronizeQuietly(dev.mishakov.pockethub.notifications.ExchangeReason.POLL)
            }
        }
        cloudPending?.cancel()
        cloudPending = lifecycleScope.launch {
            val dao = ReminderDatabase.getInstance(applicationContext).syncDao()
            dao.pendingCounter().collectLatest { counter ->
                if (cloudSync.configured() && cloudSync.connected()) {
                    ReminderSyncJob.schedulePeriodic(applicationContext)
                    if (counter > 0) {
                        ReminderSyncJob.schedulePending(applicationContext)
                        delay(5_000)
                        if (cloudSend?.isActive != true)
                            cloudSend = lifecycleScope.launch {
                                cloudSync.synchronizeQuietly(dev.mishakov.pockethub.notifications.ExchangeReason.LOCAL)
                            }
                    }
                }
            }
        }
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
            // Cloud sync is optional and never blocks local reminders. A short
            // throttle avoids repeated provider requests on configuration changes.
            val now = System.currentTimeMillis()
            if (now - lastCloudSyncAt >= 60_000L) {
                lastCloudSyncAt = now
                try {
                    cloudSync.synchronizeQuietly()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    Log.w("PocketHubSync", "Cloud sync was skipped", error)
                }
            }
        }
    }

    override fun onStop() {
        cloudPoll?.cancel()
        cloudPending?.cancel()
        if (!isChangingConfigurations && dev.mishakov.pockethub.sync.AndroidSyncConfigSource(this).savedProvider() != null)
            ReminderSyncJob.scheduleFollowUp(applicationContext)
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

    private fun parseReminderAction(intent: Intent?): ReminderActionRequest? {
        if (intent == null) return null
        val kind = when (intent.getStringExtra(EXTRA_REMINDER_ACTION)) {
            ReminderNotifications.ACTION_OPEN -> ReminderActionRequest.Kind.OPEN
            ReminderNotifications.ACTION_SNOOZE -> ReminderActionRequest.Kind.SNOOZE
            ReminderNotifications.ACTION_MOVE -> ReminderActionRequest.Kind.MOVE
            ReminderNotifications.ACTION_SKIP -> ReminderActionRequest.Kind.SKIP
            else -> {
                // A notification posted by the preceding version carries
                // only the series ID; the original slot cannot be guessed.
                val legacy = intent.getStringExtra(EXTRA_REMINDER_ID)
                return legacy?.takeIf { intent.getBooleanExtra(EXTRA_OPEN_REMINDERS,false) }?.let {
                    ReminderActionRequest(ReminderActionRequest.Kind.LEGACY_OPEN,it,emptyList(),null)
                }
            }
        }
        val seriesId = intent.getStringExtra(EXTRA_REMINDER_SERIES_ID) ?: return null
        val slots = intent.getStringArrayListExtra(EXTRA_REMINDER_SLOTS)
            ?.filter { it.isNotBlank() }
            .orEmpty()
        val effective = intent.getStringExtra(EXTRA_REMINDER_EFFECTIVE)
        if (seriesId.isBlank() || slots.isEmpty()) {
            return if (kind == ReminderActionRequest.Kind.OPEN)
                ReminderActionRequest(ReminderActionRequest.Kind.LEGACY_OPEN,seriesId,emptyList(),null)
            else null
        }
        // Every notification action (including old quick actions) must carry
        // the effective time witnessed by the original delivery. Never resolve
        // a missing or malformed time against the current row.
        if (ReminderDates.parseStorage(effective) == null)
            return ReminderActionRequest(ReminderActionRequest.Kind.LEGACY_OPEN,seriesId,emptyList(),null)
        return ReminderActionRequest(
            kind = kind,
            seriesId = seriesId,
            slots = slots.distinct(),
            expectedEffective = effective,
            expectedEpoch = intent.getStringExtra(ReminderNotifications.EXTRA_EPOCH)
        )
    }

    private fun clearReminderActionExtras() {
        intent?.removeExtra(EXTRA_REMINDER_ID)
        intent?.removeExtra(EXTRA_REMINDER_ACTION)
        intent?.removeExtra(EXTRA_REMINDER_SERIES_ID)
        intent?.removeExtra(EXTRA_REMINDER_SLOTS)
        intent?.removeExtra(EXTRA_REMINDER_EFFECTIVE)
        intent?.removeExtra(ReminderNotifications.EXTRA_EPOCH)
    }

    private fun timersTab(intent: Intent): TimerKind {
        val tab = intent.getStringExtra(EXTRA_TIMERS_TAB)
        return TimerKind.entries.firstOrNull { it.id == tab } ?: TimerKind.POMODORO
    }
}
