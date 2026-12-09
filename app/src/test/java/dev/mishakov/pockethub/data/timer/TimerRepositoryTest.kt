package dev.mishakov.pockethub.data.timer

import android.app.Application
import androidx.room.Room
import dev.mishakov.pockethub.data.ReminderDatabase
import dev.mishakov.pockethub.model.timers.PomodoroConfig
import dev.mishakov.pockethub.model.timers.TabataConfig
import dev.mishakov.pockethub.model.timers.TimerConfig
import dev.mishakov.pockethub.model.timers.TimerEngine
import dev.mishakov.pockethub.model.timers.TimerKind
import java.util.Base64
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class TimerRepositoryTest {
    private lateinit var database: ReminderDatabase
    private lateinit var repository: TimerRepository

    @Before fun setUp() {
        val app: Application = RuntimeEnvironment.getApplication()
        database = Room.inMemoryDatabaseBuilder(app, ReminderDatabase::class.java).build()
        repository = TimerRepository(database.timerDao())
    }

    @After fun tearDown() {
        database.close()
    }

    @Test fun pomodoroSettingsFallBackToDefaults() = runBlocking {
        assertEquals(PomodoroConfig(), repository.pomodoroSettings.first())
        assertEquals(PomodoroConfig(), repository.pomodoroSettingsNow())
    }

    @Test fun pomodoroSettingsArePersisted() = runBlocking {
        repository.savePomodoroSettings(PomodoroConfig(50, 10, 30, 2))
        assertEquals(PomodoroConfig(50, 10, 30, 2), repository.pomodoroSettings.first())
    }

    @Test fun tabataPresetsCanBeCreatedUpdatedAndDeleted() = runBlocking {
        val id = repository.saveTabataPreset("Утро", TabataConfig(rounds = 4, roundNames = listOf("A", "", "B")))
        var presets = repository.tabataPresets.first()
        assertEquals(1, presets.size)
        assertEquals("Утро", presets.first().name)
        assertEquals(listOf("A", "", "B"), presets.first().config.roundNames)

        repository.saveTabataPreset(id, "Утро 2", TabataConfig(rounds = 6))
        presets = repository.tabataPresets.first()
        assertEquals(1, presets.size)
        assertEquals("Утро 2", presets.first().name)
        assertEquals(6, presets.first().config.rounds)

        repository.deleteTabataPreset(id)
        assertTrue(repository.tabataPresets.first().isEmpty())
    }

    @Test fun loadsOldPresetsWithoutRewritingOrLosingEntries() = runBlocking {
        fun encoded(text: String) = Base64.getEncoder().encodeToString(text.toByteArray(Charsets.UTF_8))
        val rows = listOf(
            TabataPresetEntity("short", "Короткий список", "T;5;35;12;5;2;70;${encoded("А\n\nБ")}", 1L),
            TabataPresetEntity("extra", "Запасные имена", "T;0;25;8;2;3;45;${encoded("А\nБ\nВ\nГ")}", 2L),
            TabataPresetEntity("plain", "Без названий", "T;7;22;9;3;4;50;", 3L)
        )
        rows.forEach { database.timerDao().saveTabataPreset(it) }

        val presets = repository.tabataPresets.first().associateBy { it.id }
        assertEquals(rows.associate { it.id to it.name }, presets.mapValues { it.value.name })
        assertEquals(TabataConfig(5, 35, 12, 5, 2, 70, listOf("А", "Б", "А", "Б", "А")),
            presets.getValue("short").config)
        assertEquals(TabataConfig(0, 25, 8, 2, 3, 45, listOf("А", "Б", "В", "Г")),
            presets.getValue("extra").config)
        assertEquals(TabataConfig(7, 22, 9, 3, 4, 50), presets.getValue("plain").config)
        assertEquals(rows.toSet(), database.timerDao().observeTabataPresets().first().toSet())
    }

    @Test fun sessionsArePersistedAndMappedBack() = runBlocking {
        val session = TimerEngine.start(
            id = "s1",
            config = TimerConfig.Pomodoro(PomodoroConfig()),
            nowElapsedMs = 1_000L,
            nowWallMs = 10_000L
        )
        repository.saveSession(session)
        val loaded = repository.sessionsNow()
        assertEquals(1, loaded.size)
        assertEquals(session, loaded.first())
        assertEquals(session, repository.sessionNow(session.kind))

        repository.deleteSession(session.id)
        assertTrue(repository.sessionsNow().isEmpty())
        assertNull(repository.sessionNow(session.kind))
    }

    @Test fun oldActiveSnapshotKeepsItsShortListSemanticsWhenPresetsChange() = runBlocking {
        database.timerDao().saveSession(
            TimerSessionEntity(
                id = "previous", kind = "tabata", status = "PAUSED", phase = "WORK",
                phaseStartedElapsedMs = 51_000L, phaseDurationMs = 20_000L, remainingAtPauseMs = 7_000L,
                round = 3, cycle = 1, completedWorkPhases = 2, config = "T;0;20;5;5;2;60;QQpC",
                startedWallMs = 10_000L, startedElapsedMs = 1_000L
            )
        )
        repository.saveTabataPreset("Revised", TabataConfig(rounds = 3, roundNames = listOf("New")))
        val session = requireNotNull(repository.sessionNow(TimerKind.TABATA))
        assertEquals("A", session.currentLabel())
        assertEquals(7_000L, session.remainingMs(60_000L))
        assertEquals(listOf("A", "B", "A", "B", "A"), (session.config as TimerConfig.Tabata).values.roundNames)
    }

    @Test fun unknownConfigRowsAreIgnoredInsteadOfCrashing() = runBlocking {
        database.timerDao().saveSession(
            TimerSessionEntity(
                id = "broken", kind = "tabata", status = "RUNNING", phase = "WORK",
                phaseStartedElapsedMs = 0, phaseDurationMs = 1_000, remainingAtPauseMs = 0,
                round = 1, cycle = 1, completedWorkPhases = 0, config = "garbage",
                startedWallMs = 0, startedElapsedMs = 0
            )
        )
        assertTrue(repository.sessionsNow().isEmpty())
    }

    @Test fun clearingSessionsKeepsPresetsAndSettings() = runBlocking {
        repository.savePomodoroSettings(PomodoroConfig(workMinutes = 40))
        repository.saveTabataPreset("Preset", TabataConfig())
        repository.saveSession(TimerEngine.start("s", TimerConfig.standardTabata(), 0L, 0L))

        repository.clearSessions()

        assertTrue(repository.sessionsNow().isEmpty())
        assertEquals(1, repository.tabataPresets.first().size)
        assertEquals(40, repository.pomodoroSettingsNow().workMinutes)
    }
}
