package dev.mishakov.pockethub.navigation

import androidx.compose.runtime.mutableStateListOf
import dev.mishakov.pockethub.model.timers.TimerKind

/** Destinations of the in-app navigation. A new built-in module adds one entry here. */
sealed interface PocketHubDestination {
    data object Home : PocketHubDestination
    data object Reminders : PocketHubDestination
    data class Timers(val tab: TimerKind = TimerKind.POMODORO) : PocketHubDestination
    data object Workout : PocketHubDestination
    data object Wallet : PocketHubDestination
    data object Shopping : PocketHubDestination
    data object Settings : PocketHubDestination
    data object CloudSettings : PocketHubDestination
}

/**
 * Minimal back-stack for the built-in screens. Kept dependency-free on purpose:
 * the navigation surface is small and must stay easy to extend module by module.
 */
class NavigationState(initial: PocketHubDestination = PocketHubDestination.Home) {
    companion object {
        fun restore(saved: List<String>): NavigationState = NavigationState().apply {
            saved.mapNotNull { key ->
                when {
                    key == "home" -> PocketHubDestination.Home
                    key == "reminders" -> PocketHubDestination.Reminders
                    key == "workout" -> PocketHubDestination.Workout
                    key == "wallet" -> PocketHubDestination.Wallet
                    key == "shopping" -> PocketHubDestination.Shopping
                    key == "settings" -> PocketHubDestination.Settings
                    key == "settings/sync" -> PocketHubDestination.CloudSettings
                    key.startsWith("timers/") -> TimerKind.entries.firstOrNull { it.id == key.substringAfter("/") }
                        ?.let { PocketHubDestination.Timers(it) }
                    else -> null
                }
            }.forEach(::navigate)
        }
    }

    private val stack = mutableStateListOf<PocketHubDestination>().apply {
        // A notification opens its tool on top of Home, so back always returns
        // to the main screen instead of leaving the app.
        if (initial != PocketHubDestination.Home) add(PocketHubDestination.Home)
        add(initial)
    }

    val current: PocketHubDestination get() = stack.last()
    val canGoBack: Boolean get() = stack.size > 1
    val depth: Int get() = stack.size

    fun snapshot(): ArrayList<String> = ArrayList(stack.drop(1).map { destination ->
        when (destination) {
            PocketHubDestination.Home -> "home"
            PocketHubDestination.Reminders -> "reminders"
            PocketHubDestination.Workout -> "workout"
            PocketHubDestination.Wallet -> "wallet"
            PocketHubDestination.Shopping -> "shopping"
            PocketHubDestination.Settings -> "settings"
            PocketHubDestination.CloudSettings -> "settings/sync"
            is PocketHubDestination.Timers -> "timers/${destination.tab.id}"
        }
    })

    fun navigate(destination: PocketHubDestination) {
        if (stack.last() != destination) stack.add(destination)
    }

    /**
     * External entry points (notifications) must not pile up duplicate screens:
     * an already open destination is brought to the top instead of being pushed again.
     */
    fun openFromExternal(destination: PocketHubDestination) {
        val existing = stack.indexOf(destination)
        if (existing >= 0) {
            while (stack.size > existing + 1) stack.removeAt(stack.lastIndex)
            return
        }
        stack.add(destination)
    }

    fun back(): Boolean {
        if (!canGoBack) return false
        stack.removeAt(stack.lastIndex)
        return true
    }
}
