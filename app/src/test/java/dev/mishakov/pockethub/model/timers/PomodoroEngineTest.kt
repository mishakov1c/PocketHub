package dev.mishakov.pockethub.model.timers

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PomodoroEngineTest {
    private val workMs = 25 * 60_000L
    private val shortMs = 5 * 60_000L
    private val longMs = 15 * 60_000L
    private val config = TimerConfig.Pomodoro(PomodoroConfig(25, 5, 15, 4))

    private fun start() = TimerEngine.start("s", config, 0L, 1_000_000L)

    @Test
    fun startBeginsWithWorkPhase() {
        val session = start()
        assertEquals(TimerPhase.WORK, session.phase)
        assertEquals(TimerStatus.RUNNING, session.status)
        assertEquals(workMs, session.phaseDurationMs)
        assertEquals(1, session.round)
        assertEquals(0, session.completedWorkPhases)
    }

    @Test
    fun workEndsInShortBreakThenWorkAgain() {
        val afterWork = TimerEngine.advance(start(), workMs, 1_000_000L + workMs).session
        assertEquals(TimerPhase.REST, afterWork.phase)
        assertEquals(shortMs, afterWork.phaseDurationMs)
        assertEquals(1, afterWork.completedWorkPhases)
        assertEquals(2, afterWork.round)

        val afterBreak = TimerEngine.advance(afterWork, workMs + shortMs, 2_000_000L).session
        assertEquals(TimerPhase.WORK, afterBreak.phase)
        assertEquals(workMs, afterBreak.phaseDurationMs)
        assertEquals(2, afterBreak.round)
    }

    @Test
    fun longBreakComesAfterConfiguredNumberOfWorks() {
        var session = start()
        var now = 0L
        repeat(3) {
            session = TimerEngine.advance(session, now + workMs, 0L).session
            now += workMs
            assertEquals(TimerPhase.REST, session.phase)
            session = TimerEngine.advance(session, now + shortMs, 0L).session
            now += shortMs
            assertEquals(TimerPhase.WORK, session.phase)
        }
        session = TimerEngine.advance(session, now + workMs, 0L).session
        assertEquals(TimerPhase.LONG_REST, session.phase)
        assertEquals(4, session.completedWorkPhases)
        assertEquals(longMs, session.phaseDurationMs)

        val afterLong = TimerEngine.advance(session, now + workMs + longMs, 0L).session
        assertEquals(TimerPhase.WORK, afterLong.phase)
        assertEquals(5, afterLong.round)
    }

    @Test
    fun pauseStoresRemainingAndResumeKeepsIt() {
        val paused = TimerEngine.pause(start(), workMs / 2)
        assertEquals(TimerStatus.PAUSED, paused.status)
        assertEquals(workMs / 2, paused.remainingMs(workMs))
        // A paused session ignores time passing.
        val stillPaused = TimerEngine.advance(paused, 10 * workMs, 0L).session
        assertEquals(TimerStatus.PAUSED, stillPaused.status)
        assertEquals(workMs / 2, stillPaused.remainingMs(10 * workMs))

        val resumed = TimerEngine.resume(paused, 100_000L)
        assertEquals(TimerStatus.RUNNING, resumed.status)
        assertEquals(workMs / 2, resumed.remainingMs(100_000L))
        val next = TimerEngine.advance(resumed, 100_000L + workMs / 2, 0L).session
        assertEquals(TimerPhase.REST, next.phase)
    }

    @Test
    fun longDelayCatchUpComputesCurrentPhaseWithoutLosingTransitions() {
        // 10 hours later: many phases have passed; one call must land on the actual phase.
        val now = 10 * 60 * 60 * 1000L
        val advance = TimerEngine.advance(start(), now, 0L)
        assertTrue(advance.transitions > 10)
        assertEquals(TimerStatus.RUNNING, advance.session.status)
        assertTrue(advance.session.phaseEndsAtElapsedMs > now)
        assertTrue(advance.lastTransitionElapsedMs!! <= now)
    }

    @Test
    fun differentConfigurationsKeepTheirFrozenValues() {
        val other = TimerEngine.start("x", TimerConfig.Pomodoro(PomodoroConfig(50, 10, 30, 2)), 0L, 0L)
        assertEquals(50 * 60_000L, other.phaseDurationMs)
        assertNotEquals(other.phaseDurationMs, start().phaseDurationMs)
    }
}
