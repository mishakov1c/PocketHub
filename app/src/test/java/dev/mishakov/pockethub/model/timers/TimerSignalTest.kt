package dev.mishakov.pockethub.model.timers

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TimerSignalTest {
    private val tabata = TimerConfig.Tabata(
        TabataConfig(prepareSeconds = 10, workSeconds = 20, restSeconds = 10, rounds = 2, cycles = 2, cycleRestSeconds = 5)
    )
    private val pomodoro = TimerConfig.Pomodoro(PomodoroConfig(workMinutes = 1, shortBreakMinutes = 1))

    private fun start(config: TimerConfig, at: Long = 1_000L) =
        TimerEngine.start("s-${config.kind.id}", config, at, 100_000L)

    @Test
    fun pomodoroAnnouncesWorkAndBothBreaks() {
        assertEquals(TimerCue.REST_START, TimerSignals.transitionCue(TimerPhase.REST, false))
        assertEquals(TimerCue.REST_START, TimerSignals.transitionCue(TimerPhase.LONG_REST, false))
        assertEquals(TimerCue.WORK_START, TimerSignals.transitionCue(TimerPhase.WORK, false))
        assertEquals(TimerCue.COMPLETE, TimerSignals.transitionCue(TimerPhase.FINISHED, true))
        assertNull(TimerSignals.transitionCue(TimerPhase.PREPARE, false))
    }

    @Test
    fun tabataAnnouncesEveryPhaseBoundary() {
        var session = start(tabata)
        assertEquals(TimerPhase.PREPARE, session.phase)

        session = TimerEngine.advance(session, session.phaseEndsAtElapsedMs, 0L).session
        assertEquals(TimerPhase.WORK, session.phase)
        assertEquals(TimerCue.WORK_START, TimerSignals.transitionCue(session.phase, false))

        session = TimerEngine.advance(session, session.phaseEndsAtElapsedMs, 0L).session
        assertEquals(TimerPhase.REST, session.phase)
        assertEquals(TimerCue.REST_START, TimerSignals.transitionCue(session.phase, false))

        session = TimerEngine.advance(session, session.phaseEndsAtElapsedMs, 0L).session
        assertEquals(TimerPhase.WORK, session.phase)
        assertEquals(2, session.round)

        // Two work rounds, then the cycle rest of the first cycle.
        session = TimerEngine.advance(session, session.phaseEndsAtElapsedMs, 0L).session
        assertEquals(TimerPhase.CYCLE_REST, session.phase)
        assertEquals(TimerCue.CYCLE_REST_START, TimerSignals.transitionCue(session.phase, false))

        session = TimerEngine.advance(session, session.phaseEndsAtElapsedMs, 0L).session
        assertEquals(TimerPhase.WORK, session.phase)
        assertEquals(1, session.round)
        assertEquals(2, session.cycle)
    }

    @Test
    fun lastRoundOfLastCycleFinishesWithCompletionCue() {
        val short = TimerConfig.Tabata(TabataConfig(prepareSeconds = 0, workSeconds = 5, restSeconds = 5, rounds = 1, cycles = 1))
        val session = start(short)
        val finished = TimerEngine.advance(session, session.phaseEndsAtElapsedMs, 0L).session
        assertEquals(TimerStatus.FINISHED, finished.status)
        assertEquals(TimerCue.COMPLETE, TimerSignals.transitionCue(finished.phase, true))
    }

    @Test
    fun onlyAGenuinelyFreshBoundaryIsAnnounced() {
        assertTrue(TimerSignals.isFreshBoundary(10_000L, 10_000L))
        assertTrue(TimerSignals.isFreshBoundary(10_000L, 15_000L))
        assertFalse(TimerSignals.isFreshBoundary(10_000L, 15_001L))
        assertFalse(TimerSignals.isFreshBoundary(10_000L, 9_999L))
        assertFalse(TimerSignals.isFreshBoundary(null, 10_000L))
    }

    @Test
    fun warningsAreTabataOnly() {
        assertTrue(TimerSignals.supportsWarnings(TimerKind.TABATA))
        assertFalse(TimerSignals.supportsWarnings(TimerKind.POMODORO))
        val pomodoroSession = start(pomodoro)
        assertNull(TimerSignals.warningTriggerAt(pomodoroSession, 1_000L))
    }

    @Test
    fun warningIsArmedThreeSecondsBeforeTheBoundary() {
        val session = start(tabata)
        // Prepare lasts 10 s from t=1000: boundary at 11_000.
        assertEquals(8_000L, TimerSignals.warningTriggerAt(session, 1_000L))
        // At the warning moment itself the trigger is no longer in the future.
        assertNull(TimerSignals.warningTriggerAt(session, 8_000L))
        // A phase shorter than four seconds has no room for 3-2-1.
        val work = TimerEngine.advance(session, session.phaseEndsAtElapsedMs, 0L).session
        assertNull(TimerSignals.warningTriggerAt(work, work.phaseEndsAtElapsedMs - 3_000L))
        assertNull(TimerSignals.warningTriggerAt(work, work.phaseEndsAtElapsedMs - 3_999L))
        assertEquals(
            work.phaseEndsAtElapsedMs - 3_000L,
            TimerSignals.warningTriggerAt(work, work.phaseEndsAtElapsedMs - 4_000L)
        )
    }

    @Test
    fun warningDelaysStayAlignedWithTheRealBoundary() {
        assertEquals(listOf(0L, 1_000L, 2_000L), TimerSignals.warningDelaysMs(3_000L))
        assertEquals(listOf(0L, 1_150L, 2_150L), TimerSignals.warningDelaysMs(3_150L))
        assertTrue(TimerSignals.warningDelaysMs(2_399L).isEmpty())
        assertTrue(TimerSignals.warningDelaysMs(3_401L).isEmpty())
    }

    @Test
    fun warningWindowRejectsLateDelivery() {
        assertTrue(TimerSignals.isWarningWindow(2_400L))
        assertTrue(TimerSignals.isWarningWindow(3_400L))
        assertFalse(TimerSignals.isWarningWindow(2_399L))
        assertFalse(TimerSignals.isWarningWindow(3_401L))
        assertFalse(TimerSignals.isWarningWindow(0L))
    }

    @Test
    fun plannerChoosesEarliestOfWarningAndBoundaries() {
        val tabataSession = start(tabata)
        val pomodoroSession = start(pomodoro, at = 2_000L)
        // Tabata warning at 8_000 is earlier than its boundary (11_000) and the Pomodoro boundary (62_000).
        val plan = TimerAlarmPlanner.next(
            listOf(tabataSession, pomodoroSession),
            1_000L,
            setOf(tabataSession.id)
        )
        assertEquals(TimerWakeKind.WARNING, plan?.kind)
        assertEquals(8_000L, plan?.triggerElapsedMs)

        val boundaryOnly = TimerAlarmPlanner.next(
            listOf(tabataSession, pomodoroSession),
            1_000L,
            emptySet()
        )
        assertEquals(TimerWakeKind.BOUNDARY, boundaryOnly?.kind)
        assertEquals(tabataSession.phaseEndsAtElapsedMs, boundaryOnly?.triggerElapsedMs)
    }

    @Test
    fun pausedSessionsAreNeverPlanned() {
        val session = TimerEngine.pause(start(tabata), 2_000L)
        assertNull(TimerAlarmPlanner.next(listOf(session), 2_000L, setOf(session.id)))
    }
}
