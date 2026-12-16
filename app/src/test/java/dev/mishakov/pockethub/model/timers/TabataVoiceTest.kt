package dev.mishakov.pockethub.model.timers

import org.junit.Assert.*
import org.junit.Test

class TabataVoiceTest {
    @Test fun predictionFollowsEightRealRoundsAndNeverSpeaksAfterFinalWork() {
        var session = TimerEngine.start("test", TimerConfig.Tabata(TabataConfig(
            prepareSeconds = 4, workSeconds = 4, restSeconds = 4, rounds = 8
        )), 1000L, 2000L)
        val voices = mutableListOf<TimerSignals.Voice?>()
        repeat(16) {
            val end = session.phaseEndsAtElapsedMs
            for (early in listOf(3000L, 2000L, 0L))
                assertNull(TimerSignals.tabataVoice(session, end - early, true, true))
            assertNull(TimerSignals.tabataVoice(session, end - 1000L, false, true))
            assertNull(TimerSignals.tabataVoice(session, end - 1000L, true, false))
            voices += TimerSignals.tabataVoice(session, end - 1000L, true, true)
            session = TimerEngine.advance(session, end, 2000L + end - 1000L).session
        }
        assertEquals(List(7) { listOf(TimerSignals.Voice.WORK, TimerSignals.Voice.REST) }.flatten() +
            listOf(TimerSignals.Voice.WORK, null), voices)
        assertEquals(TimerPhase.FINISHED, session.phase)
        assertFalse(TimerSignals.tabataBoundarySoundSuppressed(TimerKind.TABATA, TimerCue.COMPLETE, true))
        assertFalse(TimerSignals.tabataBoundarySoundSuppressed(TimerKind.TABATA, TimerCue.WORK_START, false))
        assertFalse(TimerSignals.tabataBoundarySoundSuppressed(TimerKind.POMODORO, TimerCue.WORK_START, true))
        assertTrue(TimerSignals.tabataBoundarySoundSuppressed(TimerKind.TABATA, TimerCue.WORK_START, true))
    }
}
