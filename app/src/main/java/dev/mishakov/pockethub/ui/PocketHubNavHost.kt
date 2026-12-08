package dev.mishakov.pockethub.ui

import androidx.activity.compose.BackHandler
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import dev.mishakov.pockethub.data.ReminderRepository
import dev.mishakov.pockethub.modules.PocketHubModule
import dev.mishakov.pockethub.navigation.NavigationState
import dev.mishakov.pockethub.navigation.PocketHubDestination
import dev.mishakov.pockethub.notifications.ReminderScheduler
import dev.mishakov.pockethub.ui.home.HomeScreen
import dev.mishakov.pockethub.ui.settings.SettingsScreen
import dev.mishakov.pockethub.ui.timers.TimersScreen

/**
 * Central navigation surface. Built-in modules plug in as one more destination
 * branch, so adding a module never requires reworking the navigation itself.
 */
@Composable
fun PocketHubNavHost(
    navigation: NavigationState,
    repository: ReminderRepository,
    scheduler: ReminderScheduler,
    permissionRevision: Int
) {
    val context = LocalContext.current
    var timersEnabled by remember {
        mutableStateOf(PocketHubModule.isEnabled(context, PocketHubModule.TIMERS))
    }

    BackHandler(enabled = navigation.canGoBack) { navigation.back() }

    when (navigation.current) {
        PocketHubDestination.Home -> HomeScreen(
            remindersEnabled = PocketHubModule.isEnabled(context, PocketHubModule.REMINDERS),
            timersEnabled = timersEnabled,
            onOpenReminders = { navigation.navigate(PocketHubDestination.Reminders) },
            onOpenTimers = { navigation.navigate(PocketHubDestination.Timers) },
            onOpenSettings = { navigation.navigate(PocketHubDestination.Settings) }
        )

        PocketHubDestination.Reminders -> RemindersScreen(
            repository = repository,
            scheduler = scheduler,
            permissionRevision = permissionRevision,
            onBack = { navigation.back() }
        )

        PocketHubDestination.Timers -> TimersScreen(onBack = { navigation.back() })

        PocketHubDestination.Settings -> SettingsScreen(
            onBack = { navigation.back() },
            timersEnabled = timersEnabled,
            onTimersEnabledChange = { enabled ->
                PocketHubModule.setEnabled(context, PocketHubModule.TIMERS, enabled)
                timersEnabled = PocketHubModule.isEnabled(context, PocketHubModule.TIMERS)
            }
        )
    }
}
