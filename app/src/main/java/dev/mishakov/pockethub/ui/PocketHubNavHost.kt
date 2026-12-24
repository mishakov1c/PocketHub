package dev.mishakov.pockethub.ui

import androidx.activity.compose.BackHandler
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import dev.mishakov.pockethub.data.ReminderRepository
import dev.mishakov.pockethub.data.timer.TimerRepository
import dev.mishakov.pockethub.modules.PocketHubModule
import dev.mishakov.pockethub.navigation.NavigationState
import dev.mishakov.pockethub.navigation.PocketHubDestination
import dev.mishakov.pockethub.notifications.ReminderOccurrenceController
import dev.mishakov.pockethub.notifications.ReminderScheduler
import dev.mishakov.pockethub.timers.TimerService
import dev.mishakov.pockethub.ui.home.HomeScreen
import dev.mishakov.pockethub.ui.settings.SettingsScreen
import dev.mishakov.pockethub.ui.shopping.ShoppingScreen
import dev.mishakov.pockethub.ui.timers.TimersScreen
import dev.mishakov.pockethub.ui.timers.toggleTimer
import dev.mishakov.pockethub.ui.wallet.WalletScreen
import dev.mishakov.pockethub.ui.workout.WorkoutScreen
import dev.mishakov.pockethub.update.UpdateController
import kotlinx.coroutines.launch

/**
 * Central navigation surface. Built-in modules plug in as one more destination
 * branch, so adding a module never requires reworking the navigation itself.
 */
@Composable
internal fun PocketHubNavHost(
    navigation: NavigationState,
    repository: ReminderRepository,
    occurrenceController: ReminderOccurrenceController,
    timerRepository: TimerRepository,
    scheduler: ReminderScheduler,
    permissionRevision: Int,
    versionName: String,
    updates: UpdateController?,
    openReminderId: String?,
    onOpenReminderHandled: () -> Unit,
    reminderAction: ReminderActionRequest?,
    onReminderActionHandled: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var timersEnabled by remember {
        mutableStateOf(PocketHubModule.isEnabled(context, PocketHubModule.TIMERS))
    }
    val savedTimerSessions by timerRepository.sessions.collectAsState(initial = emptyList())
    val liveTimerSessions by TimerService.sessions.collectAsState()
    val timerSessions = liveTimerSessions ?: savedTimerSessions

    BackHandler(enabled = navigation.canGoBack) { navigation.back() }
    val reminderSurfaces = rememberSaveableStateHolder()

    when (val current = navigation.current) {
        PocketHubDestination.Home -> reminderSurfaces.SaveableStateProvider("home") {
            val walletEnabled = remember(context) { PocketHubModule.isEnabled(context, PocketHubModule.WALLET) }
            val workoutEnabled = remember(context) { PocketHubModule.isEnabled(context, PocketHubModule.WORKOUT) }
            val shoppingEnabled = remember(context) { PocketHubModule.isEnabled(context, PocketHubModule.SHOPPING) }
            val rows by repository.reminders.collectAsState(initial = null)
            HomeScreen(
                rows = rows,
                scheduler = scheduler,
                repository = repository,
                occurrenceController = occurrenceController,
                permissionRevision = permissionRevision,
                timersEnabled = timersEnabled,
                sessions = timerSessions,
                onOpenReminders = { navigation.navigate(PocketHubDestination.Reminders) },
                onOpenTimers = { navigation.navigate(PocketHubDestination.Timers(it)) },
                onOpenWallet = if (walletEnabled) ({ navigation.navigate(PocketHubDestination.Wallet) }) else null,
                onOpenShopping = if (shoppingEnabled) ({ navigation.navigate(PocketHubDestination.Shopping) }) else null,
                onOpenWorkout = if (workoutEnabled) ({ navigation.navigate(PocketHubDestination.Workout) }) else null,
                onToggleTimer = { toggleTimer(context, it) },
                onOpenSettings = { navigation.navigate(PocketHubDestination.Settings) }
            )
        }

        PocketHubDestination.Reminders -> reminderSurfaces.SaveableStateProvider("reminders") { RemindersScreen(
            repository = repository,
            occurrenceController = occurrenceController,
            scheduler = scheduler,
            permissionRevision = permissionRevision,
            openReminderId = openReminderId,
            onOpenReminderHandled = onOpenReminderHandled,
            reminderAction = reminderAction,
            onReminderActionHandled = onReminderActionHandled,
            onBack = { navigation.back() }
        ) }

        is PocketHubDestination.Timers -> TimersScreen(
            repository = timerRepository,
            initialTab = current.tab,
            onBack = { navigation.back() }
        )

        PocketHubDestination.Workout -> {
            // A restored navigation stack is not permission to open a disabled module.
            if (PocketHubModule.isEnabled(context, PocketHubModule.WORKOUT)) {
                WorkoutScreen(onBack = { navigation.back() })
            } else {
                LaunchedEffect(navigation) { navigation.back() }
            }
        }

        PocketHubDestination.Wallet -> {
            if (PocketHubModule.isEnabled(context, PocketHubModule.WALLET)) {
                WalletScreen(onBack = { navigation.back() })
            } else {
                LaunchedEffect(navigation) { navigation.back() }
            }
        }

        PocketHubDestination.Shopping -> {
            if (PocketHubModule.isEnabled(context, PocketHubModule.SHOPPING)) {
                ShoppingScreen(onBack = { navigation.back() },
                    onOpenCloudSettings = { navigation.navigate(PocketHubDestination.CloudSettings) })
            } else {
                LaunchedEffect(navigation) { navigation.back() }
            }
        }

        PocketHubDestination.Settings, PocketHubDestination.CloudSettings -> SettingsScreen(
            openSync = current == PocketHubDestination.CloudSettings,
            onBack = { navigation.back() },
            scheduler = scheduler,
            versionName = versionName,
            updates = updates,
            permissionRevision = permissionRevision,
            timersEnabled = timersEnabled,
            activeTimerCount = timerSessions.size,
            onDataRestored = {
                timersEnabled = PocketHubModule.isEnabled(context, PocketHubModule.TIMERS)
                scope.launch { scheduler.reconcile("data-import") }
            },
            onTimersEnabledChange = { enabled ->
                if (!enabled) TimerService.stopAll(context)
                PocketHubModule.setEnabled(context, PocketHubModule.TIMERS, enabled)
                timersEnabled = PocketHubModule.isEnabled(context, PocketHubModule.TIMERS)
            }
        )
    }
}
