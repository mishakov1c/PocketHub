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
        PocketHubModule.setEnabled(app, PocketHubModule.TIMERS, true)
    }

    @Test fun bothModulesAreAvailableByDefaultForAcceptedBuild() {
        assertTrue(PocketHubModule.isEnabled(app, PocketHubModule.REMINDERS))
        assertTrue(PocketHubModule.isEnabled(app, PocketHubModule.TIMERS))
    }

    @Test fun timersModuleCanBeDisabledAndEnabledAgain() {
        PocketHubModule.setEnabled(app, PocketHubModule.TIMERS, false)
        assertFalse(PocketHubModule.isEnabled(app, PocketHubModule.TIMERS))
        PocketHubModule.setEnabled(app, PocketHubModule.TIMERS, true)
        assertTrue(PocketHubModule.isEnabled(app, PocketHubModule.TIMERS))
    }

    @Test fun remindersModuleIsCoreAndCannotBeDisabled() {
        PocketHubModule.setEnabled(app, PocketHubModule.REMINDERS, false)
        assertTrue(PocketHubModule.isEnabled(app, PocketHubModule.REMINDERS))
    }

    @Test fun disablingTimersDoesNotTouchOtherModules() {
        PocketHubModule.setEnabled(app, PocketHubModule.TIMERS, false)
        assertTrue(PocketHubModule.isEnabled(app, PocketHubModule.REMINDERS))
    }
}
