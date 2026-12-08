package dev.mishakov.pockethub.model.timers

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TimerAnchorTest {
    @Test
    fun consistentWallAndMonotonicProgressIsValid() {
        assertTrue(TimerEngine.isAnchorValid(1_000L, 5_000L, 1_000L + 60_000L, 5_000L + 60_500L))
    }

    @Test
    fun rebootResetsMonotonicClockAndInvalidatesTheAnchor() {
        // elapsedRealtime is smaller after reboot than at session start.
        assertFalse(TimerEngine.isAnchorValid(1_000L, 5_000_000L, 1_000L + 600_000L, 200_000L))
    }

    @Test
    fun wallClockJumpWithoutMonotonicProgressInvalidatesTheAnchor() {
        assertFalse(TimerEngine.isAnchorValid(1_000L, 10_000L, 1_000L + 3_600_000L, 10_000L + 5_000L))
    }

    @Test
    fun smallClockCorrectionWithinToleranceIsAccepted() {
        assertTrue(TimerEngine.isAnchorValid(1_000L, 10_000L, 1_000L + 60_000L, 10_000L + 61_000L))
    }
}
