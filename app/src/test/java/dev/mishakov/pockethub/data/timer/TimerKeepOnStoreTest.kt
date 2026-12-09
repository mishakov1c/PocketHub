package dev.mishakov.pockethub.data.timer

import android.app.Application
import dev.mishakov.pockethub.model.timers.TimerKind
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class TimerKeepOnStoreTest {
    private val context: Application = RuntimeEnvironment.getApplication()

    @Test
    fun defaultsFollowTheAgreedPerTimerChoice() {
        val store = TimerKeepOnStore(context)
        assertTrue(store.enabledFor(TimerKind.TABATA))
        assertFalse(store.enabledFor(TimerKind.POMODORO))
        assertTrue(store.settings.value[TimerKind.TABATA] == true)
        assertTrue(store.settings.value[TimerKind.POMODORO] == false)
    }

    @Test
    fun changesPersistIndependentlyPerTimer() {
        val first = TimerKeepOnStore(context)
        first.setEnabled(TimerKind.TABATA, false)
        first.setEnabled(TimerKind.POMODORO, true)
        assertFalse(first.enabledFor(TimerKind.TABATA))
        assertTrue(first.enabledFor(TimerKind.POMODORO))

        // A new instance reads the same persisted state, per timer and independent.
        val second = TimerKeepOnStore(context)
        assertFalse(second.enabledFor(TimerKind.TABATA))
        assertTrue(second.enabledFor(TimerKind.POMODORO))
        second.setEnabled(TimerKind.TABATA, true)
        assertTrue(second.enabledFor(TimerKind.TABATA))
        assertTrue(second.enabledFor(TimerKind.POMODORO))
    }
}
