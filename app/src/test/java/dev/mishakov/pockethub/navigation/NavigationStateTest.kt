package dev.mishakov.pockethub.navigation

import dev.mishakov.pockethub.model.timers.TimerKind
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
        state.navigate(PocketHubDestination.Timers())
        state.navigate(PocketHubDestination.Timers())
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
    fun timersDestinationCarriesTheTab() {
        val pomodoro = PocketHubDestination.Timers(TimerKind.POMODORO)
        val tabata = PocketHubDestination.Timers(TimerKind.TABATA)
        assertTrue(pomodoro != tabata)

        val state = NavigationState()
        state.openFromExternal(tabata)
        assertEquals(tabata, state.current)
        assertEquals(2, state.depth)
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
    fun externalEntryBringsAnAlreadyOpenScreenToTheTopWithoutDuplicates() {
        val state = NavigationState()
        state.navigate(PocketHubDestination.Reminders)
        state.navigate(PocketHubDestination.Timers())
        state.navigate(PocketHubDestination.Settings)
        assertEquals(4, state.depth)

        state.openFromExternal(PocketHubDestination.Reminders)
        assertEquals(PocketHubDestination.Reminders, state.current)
        assertEquals(2, state.depth)
        assertTrue(state.back())
        assertEquals(PocketHubDestination.Home, state.current)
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

    @Test
    fun recreatingActivityRestoresTheStackAndTimerTab() {
        val original = NavigationState(PocketHubDestination.Reminders)
        val tabata = PocketHubDestination.Timers(TimerKind.TABATA)
        original.navigate(tabata)
        val restored = NavigationState.restore(original.snapshot())
        assertEquals(tabata, restored.current)
        assertTrue(restored.back())
        assertEquals(PocketHubDestination.Reminders, restored.current)
    }
}
