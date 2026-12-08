package dev.mishakov.pockethub.navigation

import androidx.compose.runtime.mutableStateListOf

/** Destinations of the in-app navigation. A new built-in module adds one entry here. */
sealed interface PocketHubDestination {
    data object Home : PocketHubDestination
    data object Reminders : PocketHubDestination
    data object Timers : PocketHubDestination
    data object Settings : PocketHubDestination
}

/**
 * Minimal back-stack for the built-in screens. Kept dependency-free on purpose:
 * the navigation surface is small and must stay easy to extend module by module.
 */
class NavigationState(initial: PocketHubDestination = PocketHubDestination.Home) {
    private val stack = mutableStateListOf<PocketHubDestination>().apply {
        // A notification opens its tool on top of Home, so back always returns
        // to the main screen instead of leaving the app.
        if (initial != PocketHubDestination.Home) add(PocketHubDestination.Home)
        add(initial)
    }

    val current: PocketHubDestination get() = stack.last()
    val canGoBack: Boolean get() = stack.size > 1
    val depth: Int get() = stack.size

    fun navigate(destination: PocketHubDestination) {
        if (stack.last() != destination) stack.add(destination)
    }

    fun openFromExternal(destination: PocketHubDestination) {
        if (stack.last() == destination) return
        // An external entry point (notification) starts the tool on top of Home
        // so the regular back gesture returns to the main screen.
        stack.add(destination)
    }

    fun back(): Boolean {
        if (!canGoBack) return false
        stack.removeAt(stack.lastIndex)
        return true
    }
}
