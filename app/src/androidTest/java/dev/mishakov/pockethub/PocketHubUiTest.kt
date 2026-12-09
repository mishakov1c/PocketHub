package dev.mishakov.pockethub

import android.Manifest
import android.content.Context
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.Choreographer
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDisplayed
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.test.swipeRight
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.text.TextLayoutResult
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.lifecycle.Lifecycle
import dev.mishakov.pockethub.data.ReminderDatabase
import dev.mishakov.pockethub.data.ReminderEntity
import dev.mishakov.pockethub.data.ReminderRepository
import dev.mishakov.pockethub.data.timer.TimerRepository
import dev.mishakov.pockethub.data.timer.TabataSettings
import dev.mishakov.pockethub.data.timer.TabataSettingsStore
import dev.mishakov.pockethub.data.timer.TabataPresetEntity
import dev.mishakov.pockethub.data.timer.TimerSignalStore
import dev.mishakov.pockethub.model.timers.PomodoroConfig
import dev.mishakov.pockethub.model.ReminderDates
import dev.mishakov.pockethub.model.timers.TabataConfig
import dev.mishakov.pockethub.model.timers.TimerConfig
import dev.mishakov.pockethub.model.timers.TimerEngine
import dev.mishakov.pockethub.model.timers.TimerKind
import dev.mishakov.pockethub.model.timers.TimerPhase
import dev.mishakov.pockethub.model.timers.TimerStatus
import dev.mishakov.pockethub.modules.PocketHubModule
import dev.mishakov.pockethub.timers.TimerService
import java.io.File
import java.time.LocalDate
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PocketHubUiTest {
    @get:Rule val compose = createEmptyComposeRule()

    private val context: Context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val database get() = ReminderDatabase.getInstance(context)
    private val reminders get() = ReminderRepository(database.reminderDao())
    private val timers get() = TimerRepository(database.timerDao())
    private lateinit var activity: ActivityScenario<MainActivity>
    private lateinit var initialTabataSettings: TabataSettings
    private var timersInitiallyEnabled = false
    private val reminderTitles = (1..10).map { "UI тест · $it" }

    @Before
    fun prepare() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        if (Build.VERSION.SDK_INT >= 33) {
            instrumentation.uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.POST_NOTIFICATIONS)
        }
        if (Build.VERSION.SDK_INT >= 31 && screenshotsEnabled()) {
            val permission = instrumentation.uiAutomation.executeShellCommand(
                "appops set ${context.packageName} SCHEDULE_EXACT_ALARM allow"
            )
            ParcelFileDescriptor.AutoCloseInputStream(permission).bufferedReader().use { it.readText() }
        }
        timersInitiallyEnabled = PocketHubModule.isEnabled(context, PocketHubModule.TIMERS)
        initialTabataSettings = TabataSettingsStore(context).load()
        TabataSettingsStore(context).save(TabataSettings())
        runBlocking {
            listOf("ui-tabata-fixture", "ui-mockup-pomodoro", "ui-mockup-tabata").forEach { timers.deleteSession(it) }
        }
    }

    @After
    fun cleanUp() {
        if (::activity.isInitialized) activity.close()
        TabataSettingsStore(context).save(initialTabataSettings)
        PocketHubModule.setEnabled(context, PocketHubModule.TIMERS, timersInitiallyEnabled)
        TimerSignalStore.get(context).apply {
            TimerKind.entries.forEach {
                setSoundEnabled(it, true)
                setVibrationEnabled(it, true)
            }
        }
        runBlocking {
            timers.clearSessions()
            reminderTitles.indices.forEach { reminders.delete("ui-fixture-$it") }
        }
    }

    @Test
    fun swipeRevealsOneRowAndDeleteRequiresConfirmation() {
        seedReminders()
        openReminders()
        val first = reminderTitles[0]
        val second = reminderTitles[1]

        row(first).performTouchInput { swipeLeft() }
        compose.onAllNodesWithContentDescription("Изменить").assertCountEquals(1)
        compose.onAllNodesWithContentDescription("Удалить").assertCountEquals(1)
        capture("reminders-swipe")
        row(first).performTouchInput { swipeRight(startX = left + 10f, endX = centerX) }
        compose.onAllNodesWithContentDescription("Удалить").assertCountEquals(0)

        row(first).performTouchInput { swipeLeft() }
        row(second).performTouchInput { swipeLeft() }
        compose.onAllNodesWithContentDescription("Удалить").assertCountEquals(1)
        compose.onNodeWithContentDescription("Удалить").performClick()
        compose.onNodeWithText("Удалить напоминание?").assertIsDisplayed()
        compose.onNodeWithText("«$second» будет удалено с этого устройства.").assertIsDisplayed()
        compose.onNodeWithText("Отмена").performClick()
        row(second).assertIsDisplayed()

        row(first).performTouchInput { swipeLeft() }
        row(second).performTouchInput { click(Offset(centerX / 2, centerY)) }
        compose.onAllNodesWithContentDescription("Удалить").assertCountEquals(0)

        row(first).performTouchInput { swipeLeft() }
        compose.onNodeWithContentDescription("Удалить").performClick()
        compose.onNodeWithText("Удалить").performClick()
        compose.waitUntil(5_000) { compose.onAllNodes(hasText(first)).fetchSemanticsNodes().isEmpty() }
        row(second).assertIsDisplayed()
    }

    @Test
    fun verticalSwipeScrollsAndTalkBackActionsWorkWithCardClosed() {
        seedReminders()
        openReminders()
        compose.onNodeWithTag("reminder-list").performTouchInput { swipeUp() }
        compose.onAllNodesWithContentDescription("Удалить").assertCountEquals(0)
        val last = reminderTitles.last()
        compose.onNodeWithTag("reminder-list").performScrollToNode(hasText(last))
        val card = compose.onNode(hasText(last) and SemanticsMatcher.keyIsDefined(SemanticsActions.CustomActions))
        val actions = card.fetchSemanticsNode().config[SemanticsActions.CustomActions]
        assertEquals(listOf("Изменить", "Удалить"), actions.map { it.label })
        compose.runOnIdle { assertTrue(actions.first().action()) }
        compose.onNodeWithText("Редактирование").assertIsDisplayed()
    }

    @Test
    fun homeControlsPauseAndResumeTabataAndOpenItsTab() {
        val kind = TimerKind.TABATA
        PocketHubModule.setEnabled(context, PocketHubModule.TIMERS, true)
        val session = TimerEngine.start(
            id = "ui-tabata-fixture",
            config = TimerConfig.Tabata(TabataConfig(prepareSeconds = 120)),
            nowElapsedMs = SystemClock.elapsedRealtime(),
            nowWallMs = System.currentTimeMillis()
        )
        runBlocking { timers.saveSession(session) }
        activity = ActivityScenario.launch(MainActivity::class.java)
        try {
            val pause = "Пауза: Табата"
            val resume = "Продолжить: Табата"
            compose.waitUntil(10_000) { compose.onAllNodesWithContentDescription(pause).fetchSemanticsNodes().size == 1 }
            capture("home")
            compose.onNodeWithContentDescription(pause).performClick()
            compose.waitUntil(10_000) { compose.onAllNodesWithContentDescription(resume).fetchSemanticsNodes().size == 1 }
            compose.waitUntil(5_000) { runBlocking { timers.sessionNow(kind)?.status } == TimerStatus.PAUSED }
            val paused = runBlocking { timers.sessionNow(kind) }
            assertEquals(TimerStatus.PAUSED, paused?.status)

            compose.onNodeWithText("Табата").performClick()
            compose.onNodeWithTag("timer-tab-tabata").assertIsSelected()
            capture("tabata")
            compose.onNodeWithTag("timer-tab-pomodoro").performClick()
            compose.onNodeWithTag("timer-tab-pomodoro").assertIsSelected()
            capture("pomodoro")
            compose.onNodeWithContentDescription("Назад").performClick()
            compose.onNodeWithContentDescription(resume).performClick()
            compose.waitUntil(10_000) { compose.onAllNodesWithContentDescription(pause).fetchSemanticsNodes().size == 1 }
            compose.waitUntil(5_000) { runBlocking { timers.sessionNow(kind)?.status } == TimerStatus.RUNNING }
            assertEquals(TimerStatus.RUNNING, runBlocking { timers.sessionNow(kind)?.status })
        } finally {
            TimerService.reset(context, kind)
            compose.waitUntil(10_000) { runBlocking { timers.sessionNow(kind) == null } }
        }
    }

    @Test
    fun soundAndVibrationTogglesAreIndependentPerTimer() {
        launchTimers()
        compose.onNodeWithContentDescription("Выключить звук").performClick()
        compose.waitUntil(5_000) {
            compose.onAllNodesWithContentDescription("Включить звук").fetchSemanticsNodes().size == 1
        }
        compose.onNodeWithContentDescription("Выключить вибрацию").assertExists()
        capture("pomodoro-signals")

        compose.onNodeWithTag("timer-tab-tabata").performClick()
        compose.onNodeWithContentDescription("Выключить звук").assertExists()
        compose.onNodeWithContentDescription("Выключить вибрацию").performClick()
        compose.waitUntil(5_000) {
            compose.onAllNodesWithContentDescription("Включить вибрацию").fetchSemanticsNodes().size == 1
        }
        capture("tabata-signals")

        compose.onNodeWithContentDescription("Назад").performClick()
        compose.onNodeWithText("Таймеры").performClick()
        compose.waitUntil(5_000) {
            compose.onAllNodes(hasTestTag("timer-tab-pomodoro")).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithContentDescription("Включить звук").assertExists()
        compose.onNodeWithContentDescription("Выключить вибрацию").assertExists()
        compose.onNodeWithTag("timer-tab-tabata").performClick()
        compose.onNodeWithContentDescription("Выключить звук").assertExists()
        compose.onNodeWithContentDescription("Включить вибрацию").assertExists()
    }

    @Test
    fun pomodoroWorkIsEditedInACompactRowDialog() {
        launchTimers()
        compose.onNodeWithTag("setting-Работа").performClick()
        compose.onNodeWithText("Допустимо: 1–240").assertIsDisplayed()
        capture("pomodoro-setting-dialog")
        compose.onNode(hasSetTextAction()).performTextClearance()
        compose.onNode(hasSetTextAction()).performTextInput("30")
        compose.onNodeWithText("Сохранить").performClick()
        compose.waitUntil(5_000) { runBlocking { timers.pomodoroSettingsNow().workMinutes } == 30 }
        compose.onNodeWithText("30 мин").assertExists()
        runBlocking { timers.savePomodoroSettings(PomodoroConfig()) }
    }

    @Test
    fun tabataRingShowsPhaseTimeRoundAndCycle() {
        launchTimers()
        compose.onNodeWithTag("timer-tab-tabata").performClick()
        val details = compose.onNodeWithText("Раунд 1/8 · Цикл 1/1")
        compose.waitUntil(5_000) { details.isDisplayed() }
        details.assertIsDisplayed()
        compose.onNodeWithText("00:10").assertExists()
        compose.onNodeWithTag("tabata-ring-exercise").assertDoesNotExist()
        compose.onNodeWithTag("setting-Подготовка").assertExists()
        capture("tabata-ring")
    }

    @Test
    fun tabataExerciseEditorReordersProtectsAndPersistsSparseNames() {
        TabataSettingsStore(context).save(TabataSettings(config = TabataConfig(rounds = 3)))
        launchTimers()
        compose.onNodeWithTag("timer-tab-tabata").performClick()
        openExercises()
        val first = compose.onNodeWithTag("tabata-exercise-1")
        val third = compose.onNodeWithTag("tabata-exercise-3")
        first.performScrollTo().performTouchInput { click() }
        first.performTextInput("Приседания")
        third.performScrollTo().performTouchInput { click() }
        third.performTextInput("Планка")
        var keyboardTop = 0
        compose.waitUntil(5_000) {
            activity.onActivity { screen ->
                val root = screen.window.decorView
                val insets = ViewCompat.getRootWindowInsets(root)
                if (insets?.isVisible(WindowInsetsCompat.Type.ime()) == true) {
                    keyboardTop = root.height - insets.getInsets(WindowInsetsCompat.Type.ime()).bottom
                }
            }
            keyboardTop > 0
        }
        val saveButton = compose.onNodeWithText("Сохранить").assertIsDisplayed()
        assertTrue(saveButton.fetchSemanticsNode().boundsInWindow.bottom <= keyboardTop)
        capture("06a-tabata-exercise-editor-keyboard")
        third.performImeAction()

        activity.recreate()
        assertExercise(3, "Планка")
        capture("06-tabata-exercise-editor")
        compose.onNodeWithContentDescription("Назад").performClick()
        compose.onNodeWithText("Выйти без сохранения?").assertIsDisplayed()
        compose.onNodeWithText("Отмена").performClick()
        val handle = compose.onNodeWithTag("tabata-drag-1").performScrollTo()
        val secondHandle = compose.onNodeWithTag("tabata-drag-2")
        val distance = secondHandle.fetchSemanticsNode().positionInRoot.y - handle.fetchSemanticsNode().positionInRoot.y
        handle.performTouchInput { swipe(center, center + Offset(0f, distance)) }
        assertExercise(1, "")
        assertExercise(2, "Приседания")
        assertExercise(3, "Планка")
        compose.onNodeWithText("Сохранить").performClick()

        activity.close()
        launchTimers()
        compose.onNodeWithTag("timer-tab-tabata").performClick()
        openExercises()
        assertExercise(1, "")
        assertExercise(2, "Приседания")
        assertExercise(3, "Планка")
        compose.onNodeWithContentDescription("Назад").performClick()

        setRoundCount(4)
        openExercises()
        assertExercise(3, "Планка")
        assertExercise(4, "")
        compose.onNodeWithContentDescription("Назад").performClick()
        setRoundCount(2)
        compose.onNodeWithText("Уменьшить число раундов?").assertIsDisplayed()
        compose.onNodeWithText("Отмена").performClick()
        openExercises()
        assertExercise(3, "Планка")
        compose.onNodeWithContentDescription("Назад").performClick()
        setRoundCount(2)
        compose.onNodeWithText("Уменьшить").performClick()
        openExercises()
        compose.onNodeWithTag("tabata-exercise-3").assertDoesNotExist()
        assertExercise(2, "Приседания")

        first.performScrollTo().performClick().performTextInput("Мост")
        compose.onNodeWithText("Заполнить первым названием").performScrollTo().performClick()
        assertExercise(2, "Мост")
        compose.onNodeWithContentDescription("Очистить раунд 2").performScrollTo().performClick()
        assertExercise(2, "")
        compose.onNodeWithText("Очистить все").performScrollTo().performClick()
        compose.onNodeWithText("Очистить все названия?").assertIsDisplayed()
        compose.onNodeWithText("Очистить").performClick()
        assertExercise(1, "")
        compose.onNodeWithText("Сохранить").performClick()
        assertEquals(null, TabataSettingsStore(context).load().config.roundNames)
    }

    @Test
    fun legacyPresetSelectionSurvivesRestartAndStandardRemainsProtected() {
        val preset = TabataPresetEntity("ui-legacy-tabata", "Legacy Tabata", "T;8;44;11;3;2;60;QQpC", 1L)
        runBlocking { database.timerDao().saveTabataPreset(preset) }
        try {
            launchTimers()
            compose.onNodeWithTag("timer-tab-tabata").performClick()
            compose.onNodeWithTag("setting-Пресет").performScrollTo().performClick()
            compose.onNodeWithText(preset.name).performClick()
            openExercises()
            assertExercise(1, "A")
            assertExercise(2, "B")
            assertExercise(3, "A")
            compose.onNodeWithContentDescription("Назад").performClick()

            activity.close()
            launchTimers()
            compose.onNodeWithTag("timer-tab-tabata").performClick()
            compose.waitUntil(5_000) { compose.onAllNodes(hasText(preset.name)).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText(preset.name).performScrollTo().assertIsDisplayed()
            compose.onNodeWithTag("setting-Пресет").performScrollTo().performClick()
            compose.onNodeWithText("Стандартная табата").performClick()
            assertEquals(TabataSettings(), TabataSettingsStore(context).load())
            assertEquals(preset, runBlocking {
                database.timerDao().observeTabataPresets().first().single { it.id == preset.id }
            })
        } finally {
            runBlocking { timers.deleteTabataPreset(preset.id) }
        }
    }

    @Test
    fun tabataRingShowsCurrentThenNextExerciseFromActiveSnapshot() {
        val longName = "Приседания с гантелями"
        val config = TabataConfig(prepareSeconds = 0, workSeconds = 10, restSeconds = 60, rounds = 3,
            roundNames = listOf(longName, "Планка"))
        TabataSettingsStore(context).save(TabataSettings(config = config))
        launchTimers()
        compose.onNodeWithTag("timer-tab-tabata").performClick()
        try {
            compose.onNodeWithText("Старт").performScrollTo().performClick()
            val exercise = compose.onNodeWithTag("tabata-ring-exercise")
            compose.waitUntil(5_000) { compose.onAllNodes(hasTestTag("tabata-ring-exercise")).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("timer-ring").performScrollTo()
            exercise.assertTextEquals(longName)
            compose.onNodeWithText("Раунд 1/3 · Цикл 1/1").assertIsDisplayed()
            val layout = mutableListOf<TextLayoutResult>()
            val nameLayout = exercise.fetchSemanticsNode().config[SemanticsActions.GetTextLayoutResult]
            compose.runOnIdle { assertTrue(nameLayout.action!!.invoke(layout)) }
            assertEquals(2, layout.single().lineCount)
            assertTrue(!layout.single().hasVisualOverflow)
            assertTrue(exercise.fetchSemanticsNode().boundsInRoot.bottom <
                compose.onNodeWithContentDescription("Осталось", substring = true).fetchSemanticsNode().boundsInRoot.top)
            capture("07-tabata-named-exercises")

            openExercises()
            compose.onNodeWithTag("tabata-exercise-2").performScrollTo().performClick().performTextClearance()
            compose.onNodeWithTag("tabata-exercise-2").performTextInput("Мост")
            compose.onNodeWithText("Сохранить").performClick()
            assertEquals("Мост", TabataSettingsStore(context).load().config.nameForWorkRound(2))
            assertEquals(TimerConfig.Tabata(config), runBlocking { timers.sessionNow(TimerKind.TABATA)?.config })
            compose.waitUntil(15_000) { compose.onAllNodes(hasText("Далее")).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("timer-ring").performScrollTo()
            exercise.assertTextEquals("Планка")
            compose.onNodeWithText("Далее").assertIsDisplayed()
            compose.onNodeWithTag("timer-ring-phase").assertTextEquals("Отдых")
            capture("08-tabata-next-exercise")
        } finally {
            TimerService.stopAll(context)
            compose.waitUntil(5_000) { runBlocking { timers.sessionsNow().isEmpty() } }
        }
    }

    @Test
    fun wideLayoutShowsRingExercisesAndFoldingSettings() {
        TabataSettingsStore(context).save(
            TabataSettings(config = TabataConfig(
                prepareSeconds = 0, workSeconds = 30, restSeconds = 10, rounds = 2,
                roundNames = listOf("Приседания", "Планка")
            ))
        )
        useTabletWindow()
        try {
            launchTimers()
            compose.onNodeWithTag("timer-tab-tabata").performClick()
            compose.waitUntil(20_000) {
                var widthDp = 0
                activity.onActivity { widthDp = it.resources.configuration.screenWidthDp }
                widthDp >= 700
            }
            compose.waitUntil(15_000) { hasNode("timer-side-panel") }
            compose.onNodeWithTag("setting-Работа").performScrollTo().assertExists()
            capture("09-tablet-tabata-settings")

            compose.onNodeWithText("Старт").assertIsDisplayed().performClick()
            compose.waitUntil(10_000) { runBlocking { timers.sessionNow(TimerKind.TABATA)?.phase == TimerPhase.WORK } }
            compose.waitUntil(10_000) { hasNode("tabata-wide-current") }
            compose.onNodeWithTag("tabata-wide-current").assertTextEquals("Приседания")
            compose.onNodeWithTag("tabata-wide-next").assertTextEquals("Планка")
            compose.onNodeWithTag("setting-Работа").assertDoesNotExist()
            capture("10-tablet-tabata-work")

            compose.onNodeWithTag("timer-settings-toggle").performScrollTo().performClick()
            compose.onNodeWithTag("setting-Работа").performScrollTo().assertExists()
            val ring = compose.onNodeWithTag("timer-ring").fetchSemanticsNode().boundsInRoot
            val panel = compose.onNodeWithTag("timer-side-panel").fetchSemanticsNode().boundsInRoot
            assertTrue(ring.right <= panel.left + 1f)

            val before = requireNotNull(runBlocking { timers.sessionNow(TimerKind.TABATA) })
            rotateLandscape()
            compose.waitUntil(15_000) { hasNode("timer-side-panel") }
            compose.onNodeWithTag("tabata-wide-current").assertTextEquals("Приседания")
            assertEquals(before.phaseStartedElapsedMs,
                requireNotNull(runBlocking { timers.sessionNow(TimerKind.TABATA) }).phaseStartedElapsedMs)
            capture("12-tablet-tabata-landscape")

            compose.onNodeWithTag("timer-tab-pomodoro").performClick()
            compose.waitUntil(10_000) { hasNode("timer-side-panel") }
            compose.onNodeWithTag("setting-Работа").performScrollTo().assertExists()
        } finally {
            rotatePortrait()
            TimerService.stopAll(context)
            compose.waitUntil(5_000) { runBlocking { timers.sessionsNow().isEmpty() } }
            resetWindow()
        }
    }

    @Test
    fun rotationKeepsActiveTimersAndDoesNotReplaySound() {
        TabataSettingsStore(context).save(
            TabataSettings(config = TabataConfig(
                prepareSeconds = 0, workSeconds = 120, restSeconds = 30, rounds = 2,
                roundNames = listOf("Приседания", "Планка")
            ))
        )
        TimerSignalStore.get(context).setSoundEnabled(TimerKind.TABATA, true)
        TimerSignalStore.get(context).setSoundEnabled(TimerKind.POMODORO, true)
        launchTimers()
        compose.onNodeWithTag("timer-tab-tabata").performClick()
        try {
            compose.onNodeWithText("Старт").performScrollTo().performClick()
            compose.waitUntil(10_000) { runBlocking { timers.sessionNow(TimerKind.TABATA)?.phase == TimerPhase.WORK } }
            compose.waitUntil(5_000) { hasNode("tabata-ring-exercise") }
            val before = requireNotNull(runBlocking { timers.sessionNow(TimerKind.TABATA) })
            clearTimerLog()
            val playsBefore = timerAudioPlays()
            assertEquals(0, playsBefore)

            rotateLandscape()
            compose.waitUntil(15_000) { hasNode("tabata-ring-exercise") }
            compose.onNodeWithTag("tabata-ring-exercise").assertTextEquals("Приседания")
            val after = requireNotNull(runBlocking { timers.sessionNow(TimerKind.TABATA) })
            assertEquals(before.id, after.id)
            assertEquals(before.phase, after.phase)
            assertEquals(before.phaseStartedElapsedMs, after.phaseStartedElapsedMs)
            assertEquals(before.phaseDurationMs, after.phaseDurationMs)
            assertEquals(0, timerAudioPlays())

            rotatePortrait()
            compose.waitUntil(15_000) { hasNode("tabata-ring-exercise") }
            assertEquals(before.phaseStartedElapsedMs,
                requireNotNull(runBlocking { timers.sessionNow(TimerKind.TABATA) }).phaseStartedElapsedMs)

            TimerService.stopAll(context)
            compose.waitUntil(5_000) { runBlocking { timers.sessionsNow().isEmpty() } }
            TimerService.start(context, TimerConfig.Pomodoro(PomodoroConfig(workMinutes = 1)))
            compose.onNodeWithTag("timer-tab-pomodoro").performClick()
            compose.waitUntil(10_000) { runBlocking { timers.sessionNow(TimerKind.POMODORO) != null } }
            val pomodoroBefore = requireNotNull(runBlocking { timers.sessionNow(TimerKind.POMODORO) })
            clearTimerLog()
            rotateLandscape()
            compose.waitUntil(10_000) { runBlocking { timers.sessionNow(TimerKind.POMODORO) != null } }
            val pomodoroAfter = requireNotNull(runBlocking { timers.sessionNow(TimerKind.POMODORO) })
            assertEquals(pomodoroBefore.id, pomodoroAfter.id)
            assertEquals(pomodoroBefore.phaseStartedElapsedMs, pomodoroAfter.phaseStartedElapsedMs)
            assertEquals(0, timerAudioPlays())
        } finally {
            rotatePortrait()
            TimerService.stopAll(context)
            compose.waitUntil(5_000) { runBlocking { timers.sessionsNow().isEmpty() } }
        }
    }

    @Test
    fun brandIconsArePackagedAndShownInTimers() {
        assertNotNull(context.getDrawable(R.mipmap.ic_launcher))
        assertNotNull(context.getDrawable(R.drawable.ic_launcher_foreground))
        assertNotNull(context.getDrawable(R.drawable.timer_pomodoro))
        assertNotNull(context.getDrawable(R.drawable.timer_tabata))
        launchTimers()
        compose.onNodeWithTag("timer-glyph-pomodoro").performScrollTo().assertExists()
        compose.onNodeWithTag("timer-tab-tabata").performClick()
        compose.onNodeWithTag("timer-glyph-tabata").assertExists()
        capture("11-tabata-brand-icon")
    }

    private fun hasNode(tag: String) =
        compose.onAllNodes(hasTestTag(tag)).fetchSemanticsNodes().isNotEmpty()

    private fun shell(command: String): String =
        ParcelFileDescriptor.AutoCloseInputStream(
            InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command)
        ).bufferedReader().use { it.readText() }

    private fun useTabletWindow() {
        shell("wm size 1600x2560")
        shell("wm density 320")
    }

    private fun resetWindow() {
        shell("wm size reset")
        shell("wm density reset")
    }

    private fun rotateLandscape() {
        activity.onActivity { it.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE }
        compose.waitUntil(15_000) {
            var landscape = false
            activity.onActivity { landscape = it.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE }
            landscape
        }
    }

    private fun rotatePortrait() {
        if (!::activity.isInitialized) return
        activity.onActivity { it.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT }
        compose.waitUntil(15_000) {
            var portrait = false
            activity.onActivity { portrait = it.resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT }
            portrait
        }
    }

    private fun clearTimerLog() {
        ParcelFileDescriptor.AutoCloseInputStream(
            InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand("logcat -c")
        ).use { it.readBytes() }
    }

    private fun timerAudioPlays(): Int {
        val text = ParcelFileDescriptor.AutoCloseInputStream(
            InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand("logcat -d -s PocketHubTimer:I")
        ).bufferedReader().use { it.readText() }
        return Regex("AUDIO_PLAY").findAll(text).count()
    }

    private fun openExercises() = compose.onNodeWithTag("setting-Упражнения").performScrollTo().performClick()

    private fun assertExercise(round: Int, name: String) {
        val field = compose.onNodeWithTag("tabata-exercise-$round").performScrollTo()
        assertEquals(name, field.fetchSemanticsNode().config[SemanticsProperties.EditableText].text)
    }

    private fun setRoundCount(rounds: Int) {
        compose.onNodeWithTag("setting-Раунды").performScrollTo().performClick()
        val field = compose.onNode(hasSetTextAction())
        field.performTextClearance()
        field.performTextInput(rounds.toString())
        compose.onNodeWithText("Сохранить").performClick()
    }

    @Test
    fun tabataAdvancesInBackgroundWhilePomodoroKeepsItsDeadline() {
        launchTimers()
        val signals = TimerSignalStore.get(context)
        val tabata = TimerKind.TABATA
        val pomodoro = TimerKind.POMODORO
        try {
            TimerService.start(context, TimerConfig.Pomodoro(PomodoroConfig(workMinutes = 1)))
            TimerService.start(
                context,
                TimerConfig.Tabata(TabataConfig(prepareSeconds = 0, workSeconds = 7, restSeconds = 10, rounds = 2))
            )
            compose.waitUntil(5_000) { runBlocking { timers.sessionsNow().size } == 2 }
            val initial = runBlocking { timers.sessionsNow().associateBy { it.kind } }
            val firstEnd = initial.getValue(tabata).phaseEndsAtElapsedMs
            val pomodoroEnd = initial.getValue(pomodoro).phaseEndsAtElapsedMs
            signals.setSoundEnabled(tabata, false)
            assertTrue(signals.settingsFor(pomodoro).soundEnabled)
            assertTrue(signals.settingsFor(tabata).vibrationEnabled)
            TimerService.sync(context)
            activity.moveToState(Lifecycle.State.CREATED)

            val timeout = firstEnd + 4_000L
            var resting = runBlocking { timers.sessionNow(tabata) }
            while (resting?.phase != TimerPhase.REST && SystemClock.elapsedRealtime() < timeout) {
                SystemClock.sleep(20L)
                resting = runBlocking { timers.sessionNow(tabata) }
            }
            assertEquals(TimerPhase.REST, resting?.phase)
            assertEquals(firstEnd, resting?.phaseStartedElapsedMs)
            assertEquals(firstEnd + 10_000L, resting?.phaseEndsAtElapsedMs)
            assertEquals(pomodoroEnd, runBlocking { timers.sessionNow(pomodoro)?.phaseEndsAtElapsedMs })
        } finally {
            activity.moveToState(Lifecycle.State.RESUMED)
            TimerService.stopAll(context)
            compose.waitUntil(5_000) { runBlocking { timers.sessionsNow().isEmpty() } }
        }
    }

    @Test
    fun reminderEditorCreatesEditsAndProtectsUnsavedChanges() {
        val displayTitle = "Выпить лекарство"
        val title = "$displayTitle · UI"
        val edited = "Выпить лекарство после завтрака · UI"
        val reminderCard = SemanticsMatcher.keyIsDefined(SemanticsActions.CustomActions)
        activity = ActivityScenario.launch(MainActivity::class.java)
        compose.onNodeWithText("Напоминания").performClick()
        try {
            compose.onNodeWithContentDescription("Добавить напоминание").performClick()
            compose.onNodeWithText("Новое напоминание").assertIsDisplayed()
            compose.onNodeWithTag("reminder-title").performTextInput(displayTitle)
            compose.onNodeWithTag("reminder-title").performImeAction()
            compose.onNodeWithText("Повтор").performScrollTo().performClick()
            compose.onNodeWithText("Ежедневно").performClick()
            capture("05-reminder-editor")
            compose.onNodeWithTag("reminder-title").performTextClearance()
            compose.onNodeWithTag("reminder-title").performTextInput(title)
            compose.onNodeWithTag("reminder-title").performImeAction()
            val active = compose.onNodeWithContentDescription("Активно")
            active.performScrollTo().assertIsDisplayed().assertIsOn().performClick()
            active.assertIsOff()
            activity.recreate()
            compose.onNodeWithTag("reminder-title").assertTextEquals(title)
            compose.onNodeWithContentDescription("Активно").assertIsOff()
            compose.onNodeWithText("Сохранить").performScrollTo().performClick()
            val savedCard = hasText(title) and reminderCard
            compose.waitUntil(5_000) { compose.onAllNodes(savedCard).fetchSemanticsNodes().isNotEmpty() }
            val saved = runBlocking { remindersDaoRow(title) }
            assertEquals("daily", saved?.repeat)
            assertEquals(false, saved?.active)

            val card = compose.onNode(savedCard)
            val edit = card.fetchSemanticsNode().config[SemanticsActions.CustomActions].single { it.label == "Изменить" }
            compose.runOnIdle { assertTrue(edit.action()) }
            compose.onNodeWithText("Редактирование").assertIsDisplayed()
            compose.onNodeWithTag("reminder-title").performTextClearance()
            compose.onNodeWithTag("reminder-title").performTextInput(edited)
            compose.onNodeWithTag("reminder-title").performImeAction()
            compose.onNodeWithContentDescription("Назад").performClick()
            compose.onNodeWithText("Уйти без сохранения?").assertIsDisplayed()
            compose.onNodeWithText("Продолжить редактирование").performClick()
            compose.onNodeWithTag("reminder-title").assertTextEquals(edited)
            compose.onNodeWithContentDescription("Активно").assertIsOff().performScrollTo().performClick()
            compose.onNodeWithText("Сохранить").performScrollTo().performClick()
            val editedCard = hasText(edited) and reminderCard
            compose.waitUntil(5_000) { compose.onAllNodes(editedCard).fetchSemanticsNodes().isNotEmpty() }
            val changed = runBlocking { remindersDaoRow(edited) }
            assertEquals(saved?.id, changed?.id)
            assertEquals(saved?.dueLocal, changed?.dueLocal)
            assertEquals(true, changed?.active)
        } finally {
            runBlocking {
                listOf(title, edited).forEach { value -> remindersDaoRow(value)?.let { reminders.delete(it.id) } }
            }
        }
    }

    @Test
    fun captureActiveTimerAndReminderScreens() {
        if (!screenshotsEnabled()) return
        val titles = listOf("Выпить лекарство", "Купить продукты", "Поздравить маму", "Прогулка с детьми", "Проверить почту")
        PocketHubModule.setEnabled(context, PocketHubModule.TIMERS, true)
        val now = SystemClock.elapsedRealtime()
        val wall = System.currentTimeMillis()
        runBlocking {
            timers.saveSession(TimerEngine.start(
                "ui-mockup-pomodoro", TimerConfig.Pomodoro(PomodoroConfig()), now - 78_000L, wall - 78_000L
            ))
            timers.saveSession(TimerEngine.start(
                "ui-mockup-tabata",
                TimerConfig.Tabata(TabataConfig(prepareSeconds = 0, workSeconds = 90)),
                now - 25_000L,
                wall - 25_000L
            ))
            titles.forEachIndexed { index, title ->
                reminders.save(
                    ReminderEntity(
                        id = "ui-mockup-reminder-$index",
                        title = title,
                        dueLocal = ReminderDates.formatStorage(LocalDate.now().plusDays(1L + index)
                            .atTime(listOf(9, 18, 10, 13, 9)[index], 0)),
                        repeat = if (index == 0) "daily" else "once",
                        active = index != 2,
                        repeatDay = null,
                        repeatMonth = null
                    )
                )
            }
        }
        activity = ActivityScenario.launch(MainActivity::class.java)
        try {
            compose.waitUntil(10_000) { compose.onAllNodes(hasText("Активные таймеры")).fetchSemanticsNodes().isNotEmpty() }
            capture("01-home")
            compose.onNodeWithText("Помодоро").performClick()
            compose.onNodeWithTag("timer-tab-pomodoro").assertIsSelected()
            compose.waitUntil(5_000) { compose.onNodeWithText("Интервал 1 из 4").isDisplayed() }
            capture("02-pomodoro")
            compose.onNodeWithTag("timer-tab-tabata").performClick()
            compose.waitUntil(5_000) { compose.onNodeWithText("Раунд 1/8 · Цикл 1/1").isDisplayed() }
            capture("03-tabata")
            compose.onNodeWithContentDescription("Назад").performClick()
            compose.onNodeWithText("Напоминания").performClick()
            compose.waitUntil(10_000) { row(titles.first()).isDisplayed() }
            val card = titles[3]
            compose.onNodeWithTag("reminder-list").performScrollToNode(hasText(card))
            row(card).performTouchInput { swipeLeft() }
            compose.onNodeWithContentDescription("Удалить").assertIsDisplayed()
            capture("04-reminders")
        } finally {
            TimerService.stopAll(context)
            compose.waitUntil(5_000) { runBlocking { timers.sessionsNow().isEmpty() } }
            runBlocking { titles.indices.forEach { reminders.delete("ui-mockup-reminder-$it") } }
        }
    }

    private fun launchTimers() {
        PocketHubModule.setEnabled(context, PocketHubModule.TIMERS, true)
        activity = ActivityScenario.launch(MainActivity::class.java)
        compose.onNodeWithText("Таймеры").performClick()
        compose.waitUntil(5_000) {
            compose.onAllNodes(hasTestTag("timer-tab-pomodoro")).fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun row(title: String) = compose.onNodeWithText(title)

    private suspend fun remindersDaoRow(title: String) = reminders.reminders.first().firstOrNull { it.title == title }

    private fun screenshotsEnabled() = InstrumentationRegistry.getArguments().getString("captureScreenshots") == "true"

    private fun capture(name: String) {
        if (!screenshotsEnabled()) return
        compose.waitForIdle()
        // Compose semantics can settle well before the emulator compositor presents the screen.
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val presented = CountDownLatch(1)
        instrumentation.runOnMainSync {
            val choreographer = Choreographer.getInstance()
            choreographer.postFrameCallback(object : Choreographer.FrameCallback {
                private var frames = 0
                override fun doFrame(frameTimeNanos: Long) {
                    if (++frames == 8) presented.countDown() else choreographer.postFrameCallback(this)
                }
            })
        }
        check(presented.await(5, TimeUnit.SECONDS))
        val automation = instrumentation.uiAutomation
        val screenshot = requireNotNull(automation.takeScreenshot())
        val directory = requireNotNull(context.getExternalFilesDir("screenshots"))
        try {
            File(directory, "$name.png").outputStream().use { output ->
                check(screenshot.compress(Bitmap.CompressFormat.PNG, 100, output))
            }
        } finally {
            screenshot.recycle()
        }
    }

    private fun openReminders() {
        activity = ActivityScenario.launch(MainActivity::class.java)
        compose.onNodeWithText("Напоминания").performClick()
        compose.waitUntil(5_000) { compose.onAllNodes(hasText(reminderTitles.first())).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("reminder-list").performScrollToNode(hasText(reminderTitles.first()))
    }

    private fun seedReminders() = runBlocking {
        reminderTitles.forEachIndexed { index, title ->
            reminders.save(
                ReminderEntity(
                    id = "ui-fixture-$index",
                    title = title,
                    dueLocal = "2099-12-${(index + 1).toString().padStart(2, '0')}T12:00:00",
                    repeat = "once",
                    active = false,
                    repeatDay = null,
                    repeatMonth = null
                )
            )
        }
    }
}
