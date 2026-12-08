package dev.mishakov.pockethub.navigation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NavigationStateTest {
    @Test
    fun startsAtHomeWithoutBack() {
        val state = NavigationState()
        assertEquals(PocketHubDestination.Home, state.current)
        assertFalse(state.canGoBack)
        assertFalse(state.back())
    }

    @Test
    fun opensModuleAndBackReturnsHome() {
        val state = NavigationState()
        state.navigate(PocketHubDestination.Reminders)
        assertEquals(PocketHubDestination.Reminders, state.current)
        assertTrue(state.canGoBack)
        assertTrue(state.back())
        assertEquals(PocketHubDestination.Home, state.current)
        assertFalse(state.canGoBack)
    }

    @Test
    fun repeatedNavigationDoesNotGrowTheStack() {
        val state = NavigationState()
        state.navigate(PocketHubDestination.Timers)
        state.navigate(PocketHubDestination.Timers)
        assertEquals(2, state.depth)
    }

    @Test
    fun notificationEntryKeepsHomeUnderneath() {
        val state = NavigationState(PocketHubDestination.Reminders)
        assertEquals(PocketHubDestination.Reminders, state.current)
        assertTrue(state.back())
        assertEquals(PocketHubDestination.Home, state.current)
    }

    @Test
    fun externalEntryFromHomeAddsTargetOnTop() {
        val state = NavigationState()
        state.openFromExternal(PocketHubDestination.Reminders)
        assertEquals(PocketHubDestination.Reminders, state.current)
        assertEquals(2, state.depth)
        assertTrue(state.back())
        assertEquals(PocketHubDestination.Home, state.current)
    }

    @Test
    fun externalEntryDoesNotDuplicateTheCurrentScreen() {
        val state = NavigationState()
        state.openFromExternal(PocketHubDestination.Reminders)
        state.openFromExternal(PocketHubDestination.Reminders)
        assertEquals(2, state.depth)
    }

    @Test
    fun deepBackSequenceUnwindsEveryAddedScreen() {
        val state = NavigationState()
        state.navigate(PocketHubDestination.Reminders)
        state.navigate(PocketHubDestination.Settings)
        assertEquals(PocketHubDestination.Settings, state.current)
        state.back()
        assertEquals(PocketHubDestination.Reminders, state.current)
        state.back()
        assertEquals(PocketHubDestination.Home, state.current)
    }
}
