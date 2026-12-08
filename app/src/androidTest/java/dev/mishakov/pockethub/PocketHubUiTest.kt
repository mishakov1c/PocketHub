package dev.mishakov.pockethub

import android.Manifest
import android.content.Context
import android.graphics.Bitmap
import android.os.Build
import android.os.SystemClock
import android.view.Choreographer
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.test.swipeRight
import androidx.compose.ui.test.swipeUp
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.mishakov.pockethub.data.ReminderDatabase
import dev.mishakov.pockethub.data.ReminderEntity
import dev.mishakov.pockethub.data.ReminderRepository
import dev.mishakov.pockethub.data.timer.TimerRepository
import dev.mishakov.pockethub.data.timer.TimerSignalStore
import dev.mishakov.pockethub.model.timers.PomodoroConfig
import dev.mishakov.pockethub.model.timers.TabataConfig
import dev.mishakov.pockethub.model.timers.TimerConfig
import dev.mishakov.pockethub.model.timers.TimerEngine
import dev.mishakov.pockethub.model.timers.TimerKind
import dev.mishakov.pockethub.model.timers.TimerStatus
import dev.mishakov.pockethub.modules.PocketHubModule
import dev.mishakov.pockethub.timers.TimerService
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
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
    private var timersInitiallyEnabled = false
    private val reminderTitles = (1..10).map { "UI тест · $it" }

    @Before
    fun prepare() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        if (Build.VERSION.SDK_INT >= 33) {
            instrumentation.uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.POST_NOTIFICATIONS)
        }
        timersInitiallyEnabled = PocketHubModule.isEnabled(context, PocketHubModule.TIMERS)
    }

    @After
    fun cleanUp() {
        if (::activity.isInitialized) activity.close()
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
        compose.onNodeWithText("Раунд 1/8 · Цикл 1/1").assertIsDisplayed()
        compose.onNodeWithText("00:10").assertExists()
        compose.onNodeWithTag("setting-Подготовка").assertExists()
        capture("tabata-ring")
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

    private fun capture(name: String) {
        if (InstrumentationRegistry.getArguments().getString("captureScreenshots") != "true") return
        compose.waitForIdle()
        // Compose semantics can settle before Android presents the updated window.
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val presented = CountDownLatch(1)
        instrumentation.runOnMainSync {
            Choreographer.getInstance().postFrameCallback {
                Choreographer.getInstance().postFrameCallback { presented.countDown() }
            }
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
