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
        assertTrue(TimerSignals.isDue(10_000L, 10_000L))
        assertTrue(TimerSignals.isDue(10_000L, 10_200L))
        assertFalse(TimerSignals.isDue(10_000L, 10_201L))
        assertFalse(TimerSignals.isDue(10_000L, 9_999L))
    }

    @Test
    fun warningsAreTabataOnly() {
        assertTrue(TimerSignals.supportsWarnings(TimerKind.TABATA))
        assertFalse(TimerSignals.supportsWarnings(TimerKind.POMODORO))
        assertTrue(TimerSignals.warningTimes(start(pomodoro)).isEmpty())
    }

    @Test
    fun warningsAreAtThreeTwoAndOneSecondsBeforeTheBoundary() {
        val session = start(tabata)
        val times = TimerSignals.warningTimes(session)
        assertEquals(listOf(8_000L, 9_000L, 10_000L), times)
        for ((index, at) in times.withIndex()) {
            assertEquals(at, TimerAlarmPlanner.nextEventAt(session, at - 1L, true))
            assertEquals(1_000L * (3 - index), session.remainingMs(at))
        }
        assertEquals(11_000L, TimerAlarmPlanner.nextEventAt(session, 10_000L, true))
    }

    @Test
    fun lateWakeDoesNotShiftTheNextCueOrReplayThePreviousOne() {
        val session = start(tabata)
        assertTrue(TimerSignals.warningTimes(session).none { TimerSignals.isDue(it, 8_550L) })
        assertEquals(9_000L, TimerAlarmPlanner.nextEventAt(session, 8_550L, true))
        assertEquals(10_000L, TimerAlarmPlanner.nextEventAt(session, 9_180L, true))
    }

    @Test
    fun liveMuteChangesOnlyTheCueSchedule() {
        val session = start(tabata)
        assertEquals(9_000L, TimerAlarmPlanner.nextEventAt(session, 8_500L, true))
        assertEquals(11_000L, TimerAlarmPlanner.nextEventAt(session, 8_500L, false))
        assertEquals(10_000L, TimerAlarmPlanner.nextEventAt(session, 9_500L, true))
        assertEquals(1_500L, session.remainingMs(9_500L))
    }

    @Test
    fun backgroundWakePrecedesWarningAndKeepsBoundaryRecovery() {
        val session = start(tabata)
        val sessions = listOf(session, start(pomodoro, 2_000L))
        val enabled = TimerSignals::supportsWarnings
        assertEquals(TimerWakePlan(TimerKind.TABATA, 7_000L), TimerAlarmPlanner.next(sessions, 1_000L, enabled))
        assertNull(TimerAlarmPlanner.awakeUntil(sessions, 6_999L, enabled))
        assertEquals(11_000L, TimerAlarmPlanner.awakeUntil(sessions, 7_000L, enabled))
        assertEquals(TimerWakePlan(TimerKind.TABATA, 11_000L), TimerAlarmPlanner.next(sessions, 7_000L, enabled))
        assertEquals(TimerWakePlan(TimerKind.TABATA, 10_000L), TimerAlarmPlanner.next(sessions, 1_000L) { false })
    }

    @Test
    fun pausedSessionsAreNeverPlanned() {
        val session = TimerEngine.pause(start(tabata), 2_000L)
        assertNull(TimerAlarmPlanner.next(listOf(session), 2_000L) { true })
        assertNull(TimerAlarmPlanner.nextEventAt(session, 2_000L, true))
    }

    @Test
    fun displayAndRingUseTheSameDeadlineOnBothSidesOfATransition() {
        val initial = start(tabata)
        val work = initial.atTime(initial.phaseEndsAtElapsedMs)
        val boundary = work.phaseEndsAtElapsedMs
        assertEquals(1L, work.atTime(boundary - 1).remainingMs(boundary - 1))
        val rest = work.atTime(boundary)
        assertEquals(TimerPhase.REST, rest.phase)
        assertEquals(10_000L, rest.remainingMs(boundary))
        assertEquals(9_000L, rest.remainingMs(boundary + 1_000L))
        assertEquals(8_000L, rest.remainingMs(boundary + 2_000L))
        assertEquals(0.05f, rest.progress(boundary + 500L), 0.0001f)
        assertEquals(0.20f, rest.progress(boundary + 2_000L), 0.0001f)
        assertEquals(boundary + 10_000L, rest.phaseEndsAtElapsedMs)
    }

    @Test
    fun resumingOneTimerMovesOnlyItsOwnDeadline() {
        val tabataSession = start(tabata)
        val pomodoroSession = start(pomodoro)
        val paused = TimerEngine.pause(tabataSession, 4_400L)
        assertEquals(6_600L, paused.remainingMs(6_900L))
        val resumed = TimerEngine.resume(paused, 6_900L)
        assertEquals(13_500L, resumed.phaseEndsAtElapsedMs)
        assertEquals(listOf(10_500L, 11_500L, 12_500L), TimerSignals.warningTimes(resumed))
        assertEquals(61_000L, pomodoroSession.atTime(6_900L).phaseEndsAtElapsedMs)
    }
}
