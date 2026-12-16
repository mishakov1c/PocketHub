package dev.mishakov.pockethub.model.timers

import org.junit.Assert.*
import org.junit.Test

class TabataVoiceTest {
    @Test fun voicesOnlyTabataWorkAndRestWithSoundAndOptIn() {
        for (kind in TimerKind.entries) for (cue in TimerCue.entries) {
            assertNull(TimerSignals.tabataVoice(kind, cue, false, true))
            assertNull(TimerSignals.tabataVoice(kind, cue, true, false))
            val expected = if (kind != TimerKind.TABATA) null else when (cue) {
                TimerCue.WORK_START -> TimerSignals.Voice.WORK
                TimerCue.REST_START, TimerCue.CYCLE_REST_START -> TimerSignals.Voice.REST
                else -> null
            }
            assertEquals(expected, TimerSignals.tabataVoice(kind, cue, true, true))
        }
    }
}
