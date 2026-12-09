package dev.mishakov.pockethub.model.timers

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TabataEngineTest {
    private val standard = TimerConfig.Tabata(TabataConfig())

    private fun start(config: TimerConfig = standard) = TimerEngine.start("t", config, 0L, 500_000L)

    @Test
    fun standardSequencePrepareWorkRestWork() {
        val session = start()
        assertEquals(TimerPhase.PREPARE, session.phase)
        assertEquals(10_000L, session.phaseDurationMs)

        val work = TimerEngine.advance(session, 10_000L, 0L).session
        assertEquals(TimerPhase.WORK, work.phase)
        assertEquals(1, work.round)
        assertEquals(1, work.cycle)
        assertEquals(20_000L, work.phaseDurationMs)

        val rest = TimerEngine.advance(work, 30_000L, 0L).session
        assertEquals(TimerPhase.REST, rest.phase)
        assertEquals(10_000L, rest.phaseDurationMs)
        assertEquals(1, rest.round)

        val secondWork = TimerEngine.advance(rest, 40_000L, 0L).session
        assertEquals(TimerPhase.WORK, secondWork.phase)
        assertEquals(2, secondWork.round)
    }

    @Test
    fun lastRoundOfLastCycleFinishesWithoutExtraRest() {
        // 10 prepare + 8*20 work + 7*10 rest = 240 s.
        val finish = TimerEngine.advance(start(), 240_000L, 0L).session
        assertEquals(TimerPhase.FINISHED, finish.phase)
        assertEquals(TimerStatus.FINISHED, finish.status)
        assertEquals(0L, finish.remainingMs(240_000L))
    }

    @Test
    fun cycleRestAppearsOnlyBetweenCycles() {
        val config = TimerConfig.Tabata(TabataConfig(rounds = 2, cycles = 2, cycleRestSeconds = 30, prepareSeconds = 0))
        // work1 0-20, rest 20-30, work2 30-50 -> cycle rest 50-80 -> work1 of cycle 2
        val afterCycleWork = TimerEngine.advance(start(config), 50_000L, 0L).session
        assertEquals(TimerPhase.CYCLE_REST, afterCycleWork.phase)
        assertEquals(30_000L, afterCycleWork.phaseDurationMs)

        val nextCycle = TimerEngine.advance(afterCycleWork, 80_000L, 0L).session
        assertEquals(TimerPhase.WORK, nextCycle.phase)
        assertEquals(1, nextCycle.round)
        assertEquals(2, nextCycle.cycle)

        // Last round of the last cycle again: finish, no extra rest.
        val finish = TimerEngine.advance(nextCycle, 80_000L + 20_000L + 10_000L + 20_000L, 0L).session
        assertEquals(TimerPhase.FINISHED, finish.phase)
    }

    @Test
    fun zeroPrepareStartsDirectlyWithWork() {
        val config = TimerConfig.Tabata(TabataConfig(prepareSeconds = 0))
        val session = start(config)
        assertEquals(TimerPhase.WORK, session.phase)
        assertEquals(20_000L, session.phaseDurationMs)
    }

    @Test
    fun namedRoundsShowCurrentExerciseAndNextDuringRest() {
        val config = TimerConfig.Tabata(
            TabataConfig(rounds = 3, cycles = 2, roundNames = listOf("Отжимания", "", "Планка"))
        )
        val work1 = TimerEngine.advance(start(config), 10_000L, 0L).session
        assertEquals("Отжимания", work1.currentLabel())

        val rest1 = TimerEngine.advance(work1, 30_000L, 0L).session
        assertEquals(null, rest1.nextLabel())

        val work2 = TimerEngine.advance(rest1, 40_000L, 0L).session
        assertEquals(null, work2.currentLabel())

        // After round 2 there is a normal rest, then round 3 starts at 70 s.
        val rest2 = TimerEngine.advance(work2, 60_000L, 0L).session
        assertEquals(TimerPhase.REST, rest2.phase)
        assertEquals("Планка", rest2.nextLabel())
        val work3 = TimerEngine.advance(rest2, 70_000L, 0L).session
        assertEquals("Планка", work3.currentLabel())

        // After the last round of cycle 1: cycle rest, next exercise starts the sequence again.
        val cycleRest = TimerEngine.advance(work3, 90_000L, 0L).session
        assertEquals(TimerPhase.CYCLE_REST, cycleRest.phase)
        assertEquals("Отжимания", cycleRest.nextLabel())
        val cycleTwo = TimerEngine.advance(cycleRest, 150_000L, 0L).session
        assertEquals(2, cycleTwo.cycle)
        assertEquals("Отжимания", cycleTwo.currentLabel())
        assertEquals(null, TimerEngine.advance(cycleTwo, 180_000L, 0L).session.currentLabel())
        assertEquals("Планка", TimerEngine.advance(cycleTwo, 210_000L, 0L).session.currentLabel())
    }

    @Test
    fun plainTabataHasNoLabels() {
        val session = TimerEngine.advance(start(), 10_000L, 0L).session
        assertEquals(null, session.currentLabel())
        assertEquals(null, session.nextLabel())
    }

    @Test
    fun pauseAndResumeKeepRoundAndRemaining() {
        val session = TimerEngine.advance(start(), 10_000L, 0L).session
        val paused = TimerEngine.pause(session, 15_000L)
        assertEquals(TimerStatus.PAUSED, paused.status)
        assertEquals(15_000L, paused.remainingMs(15_000L))

        val resumed = TimerEngine.resume(paused, 100_000L)
        assertEquals(TimerStatus.RUNNING, resumed.status)
        assertEquals(15_000L, resumed.remainingMs(100_000L))
        val next = TimerEngine.advance(resumed, 115_000L, 0L).session
        assertEquals(TimerPhase.REST, next.phase)
    }

    @Test
    fun longDelayCatchUpLandsOnCorrectRoundAndStatus() {
        // One hour into a 2-cycle standard tabata: all phases finished long ago.
        val config = TimerConfig.Tabata(TabataConfig(cycles = 2))
        val advance = TimerEngine.advance(start(config), 3_600_000L, 0L)
        assertEquals(TimerStatus.FINISHED, advance.session.status)
        assertTrue(advance.transitions > 10)
        assertTrue(advance.lastTransitionElapsedMs!! < 3_600_000L)
    }
}
