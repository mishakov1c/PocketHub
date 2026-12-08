package dev.mishakov.pockethub.modules

import android.app.Application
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
class PocketHubModuleTest {
    private val app: Application get() = RuntimeEnvironment.getApplication()

    @Before fun setUp() {
        // Start every test from a clean "new profile" state.
        val prefs = app.getSharedPreferences("pockethub-modules", android.content.Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
    }

    @Test fun forNewProfilesTimersAreDisabledAndRemindersAreCore() {
        assertTrue(PocketHubModule.isEnabled(app, PocketHubModule.REMINDERS))
        assertFalse(PocketHubModule.isEnabled(app, PocketHubModule.TIMERS))
    }

    @Test fun explicitUserChoiceEnablesTimers() {
        PocketHubModule.setEnabled(app, PocketHubModule.TIMERS, true)
        assertTrue(PocketHubModule.isEnabled(app, PocketHubModule.TIMERS))
    }

    @Test fun explicitUserChoiceCanDisableTimersAgain() {
        PocketHubModule.setEnabled(app, PocketHubModule.TIMERS, true)
        PocketHubModule.setEnabled(app, PocketHubModule.TIMERS, false)
        assertFalse(PocketHubModule.isEnabled(app, PocketHubModule.TIMERS))
    }

    @Test fun remindersModuleIsCoreAndCannotBeDisabled() {
        PocketHubModule.setEnabled(app, PocketHubModule.REMINDERS, false)
        assertTrue(PocketHubModule.isEnabled(app, PocketHubModule.REMINDERS))
    }
}
