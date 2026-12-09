package dev.mishakov.pockethub.model.timers

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TimerConfigTest {
    @Test
    fun pomodoroCodecRoundTrip() {
        val config = TimerConfig.Pomodoro(PomodoroConfig(30, 7, 20, 3))
        assertEquals(config, TimerConfigCodec.decode(TimerConfigCodec.encode(config)))
    }

    @Test
    fun tabataCodecRoundTripWithNames() {
        val config = TimerConfig.Tabata(
            TabataConfig(
                prepareSeconds = 5, workSeconds = 25, restSeconds = 15,
                rounds = 6, cycles = 3, cycleRestSeconds = 90,
                roundNames = listOf("Отжимания", "Приседания", "Планка")
            )
        )
        assertEquals(config, TimerConfigCodec.decode(TimerConfigCodec.encode(config)))
    }

    @Test
    fun tabataCodecRoundTripWithoutNames() {
        val config = TimerConfig.Tabata(TabataConfig(roundNames = null))
        assertEquals(config, TimerConfigCodec.decode(TimerConfigCodec.encode(config)))
    }

    @Test
    fun namesWithSemicolonsAndUnicodeSurviveTheCodec() {
        // One name per line in the editor: names never contain line breaks.
        val names = listOf("Жим; лёжа", "", "«Планка»", "")
        val config = TimerConfig.Tabata(TabataConfig(roundNames = names))
        val decoded = TimerConfigCodec.decode(TimerConfigCodec.encode(config)) as TimerConfig.Tabata
        assertEquals(names, decoded.values.roundNames)
    }

    @Test
    fun namesWithLineBreaksAreRejectedByValidation() {
        assertFalse(TabataConfig(roundNames = listOf("Жим\nлёжа")).isValid)
        assertTrue(TabataConfig(roundNames = listOf("")).isValid)
    }

    @Test
    fun invalidOrCorruptedConfigIsRejected() {
        assertNull(TimerConfigCodec.decode(""))
        assertNull(TimerConfigCodec.decode("X;1;2"))
        assertNull(TimerConfigCodec.decode("P;0;5;15;4"))
        assertNull(TimerConfigCodec.decode("T;10;0;10;8;1;60;"))
        assertNull(TimerConfigCodec.decode("T;10;20;10;65;1;60;"))
        assertNull(TimerConfigCodec.decode("garbage"))
    }

    @Test
    fun validationMatchesAppShelfRanges() {
        assertTrue(TabataConfig().isValid)
        assertFalse(TabataConfig(workSeconds = 0).isValid)
        assertFalse(TabataConfig(rounds = 65).isValid)
        assertFalse(TabataConfig(cycles = 0).isValid)
        assertFalse(TabataConfig(prepareSeconds = 3600).isValid)
        assertFalse(TabataConfig(roundNames = emptyList()).isValid)
        assertFalse(PomodoroConfig(workMinutes = 0).isValid)
        assertFalse(PomodoroConfig(intervalsBeforeLongBreak = 13).isValid)
    }

    @Test
    fun sparseExerciseNamesStayInTheirRounds() {
        val config = TabataConfig(rounds = 5, roundNames = listOf("A", "", "C"))
        assertEquals("A", config.nameForWorkRound(1))
        assertNull(config.nameForWorkRound(2))
        assertEquals("C", config.nameForWorkRound(3))
        assertNull(config.nameForWorkRound(5))
        assertNull(config.nameForWorkRound(0))
    }

    @Test
    fun roundCountChangesKeepIndicesAndIdentifyNamesThatWouldBeLost() {
        val config = TabataConfig(rounds = 4, roundNames = listOf("A", "", "C"))
        val enlarged = config.withRoundCount(5)
        assertEquals(config.roundNames, enlarged.roundNames)
        assertNull(enlarged.nameForWorkRound(5))
        assertEquals(0, config.namesLostByReducingRounds(3))
        assertEquals(1, config.namesLostByReducingRounds(2))
        assertEquals(listOf("A"), config.withRoundCount(2).roundNames)

        val legacyOverflow = config.copy(rounds = 1)
        assertNull(legacyOverflow.nameForWorkRound(3))
        assertEquals("C", legacyOverflow.withRoundCount(3).nameForWorkRound(3))
    }
}
