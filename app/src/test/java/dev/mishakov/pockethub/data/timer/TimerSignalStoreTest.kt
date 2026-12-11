package dev.mishakov.pockethub.data.timer

import android.app.Application
import android.content.Context
import dev.mishakov.pockethub.model.timers.TimerKind
import dev.mishakov.pockethub.model.timers.TimerSignalSettings
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class TimerSignalStoreTest {
    private lateinit var app: Application
    private lateinit var store: TimerSignalStore

    @Before
    fun setUp() {
        app = RuntimeEnvironment.getApplication()
        store = TimerSignalStore(app)
        // Every test starts from the defaults.
        TimerKind.entries.forEach {
            store.setSoundEnabled(it, true)
            store.setVibrationEnabled(it, true)
        }
    }

    @Test
    fun soundAndVibrationDefaultToOn() {
        TimerKind.entries.forEach { kind ->
            assertEquals(TimerSignalSettings(), store.settingsFor(kind))
        }
        assertEquals(setOf(TimerKind.POMODORO, TimerKind.TABATA), store.all().keys)
    }

    @Test
    fun settingsAreIndependentPerTimer() = runBlocking {
        store.setSoundEnabled(TimerKind.POMODORO, false)
        store.setVibrationEnabled(TimerKind.TABATA, false)

        val pomodoro = store.settingsFor(TimerKind.POMODORO)
        val tabata = store.settingsFor(TimerKind.TABATA)
        assertFalse(pomodoro.soundEnabled)
        assertTrue(pomodoro.vibrationEnabled)
        assertTrue(tabata.soundEnabled)
        assertFalse(tabata.vibrationEnabled)
        assertTrue(pomodoro.hasFeedback)
        assertTrue(tabata.hasFeedback)

        val published = store.settings.first()
        assertEquals(false, published[TimerKind.POMODORO]?.soundEnabled)
        assertEquals(false, published[TimerKind.TABATA]?.vibrationEnabled)
    }

    @Test
    fun valuesArePersistedInSharedPreferences() {
        store.setSoundEnabled(TimerKind.POMODORO, false)
        store.setVibrationEnabled(TimerKind.TABATA, false)

        val prefs = app.getSharedPreferences("pockethub-timer-signals", Context.MODE_PRIVATE)
        assertFalse(prefs.getBoolean("pomodoro-sound", true))
        assertTrue(prefs.getBoolean("pomodoro-vibration", false))
        assertTrue(prefs.getBoolean("tabata-sound", false))
        assertFalse(prefs.getBoolean("tabata-vibration", true))
    }

    @Test
    fun volumeChannelPersistsWithoutChangingPerTimerPreferences() {
        assertEquals(TimerVolumeChannel.ALARM, store.volumeChannel())
        store.setSoundEnabled(TimerKind.POMODORO, false)
        store.setVibrationEnabled(TimerKind.TABATA, false)
        store.setVolumeChannel(TimerVolumeChannel.MEDIA)

        val recreated = TimerSignalStore(app)
        assertEquals(TimerVolumeChannel.MEDIA, recreated.volumeChannel())
        assertFalse(recreated.settingsFor(TimerKind.POMODORO).soundEnabled)
        assertFalse(recreated.settingsFor(TimerKind.TABATA).vibrationEnabled)
    }

    @Test
    fun mutingBothDisablesAllFeedback() {
        store.setSoundEnabled(TimerKind.POMODORO, false)
        store.setVibrationEnabled(TimerKind.POMODORO, false)
        assertFalse(store.settingsFor(TimerKind.POMODORO).hasFeedback)
        assertTrue(store.settingsFor(TimerKind.TABATA).hasFeedback)
    }
}
