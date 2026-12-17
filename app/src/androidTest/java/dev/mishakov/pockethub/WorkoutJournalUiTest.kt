package dev.mishakov.pockethub

import android.content.Context
import android.graphics.Bitmap
import android.view.KeyEvent
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.mishakov.pockethub.modules.PocketHubModule
import dev.mishakov.pockethub.sync.transport.ImmutableObjectStore
import dev.mishakov.pockethub.sync.transport.SyncSpaceIdentity
import dev.mishakov.pockethub.sync.transport.WorkoutDirectory
import dev.mishakov.pockethub.ui.theme.PocketHubTheme
import dev.mishakov.pockethub.ui.workout.WorkoutHistoryHeader
import dev.mishakov.pockethub.ui.workout.WorkoutCloudButton
import dev.mishakov.pockethub.ui.workout.JournalCloud
import dev.mishakov.pockethub.ui.workout.WorkoutScreen
import dev.mishakov.pockethub.ui.workout.workoutCount
import dev.mishakov.pockethub.workout.MAX_WORKOUT_SETS
import dev.mishakov.pockethub.workout.WorkoutBinding
import dev.mishakov.pockethub.workout.WorkoutCloud
import dev.mishakov.pockethub.workout.WorkoutCloudTestHooks
import dev.mishakov.pockethub.workout.WorkoutConsent
import dev.mishakov.pockethub.workout.WorkoutDraft
import dev.mishakov.pockethub.workout.WorkoutEndpoint
import dev.mishakov.pockethub.workout.WorkoutRow
import dev.mishakov.pockethub.workout.StandardExercise
import dev.mishakov.pockethub.workout.WorkoutStore
import java.io.File
import java.net.UnknownHostException
import java.time.LocalDate
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class WorkoutJournalUiTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val app get() = instrumentation.targetContext
    private fun tag(value: String) = compose.onNodeWithTag(value)
    private fun waitFor(value: String) = compose.waitUntil(10_000) {
        compose.onAllNodes(hasTestTag(value)).fetchSemanticsNodes().isNotEmpty()
    }
    private fun input(tag: String, text: String) {
        val node = compose.onNodeWithTag(tag).performScrollTo()
        node.performTextClearance()
        node.performTextInput(text)
    }
    private fun field(tag: String) =
        compose.onNodeWithTag(tag).fetchSemanticsNode().config[SemanticsProperties.EditableText].text
    private fun back() = compose.onNodeWithContentDescription("Назад").performClick()

    private fun toggleModule(enabled: Boolean) {
        compose.onNodeWithContentDescription("Настройки").performClick()
        tag("settings-workout").performScrollTo().performClick()
        val toggle = tag("settings-workout-enabled")
        if (enabled) toggle.assertIsOff().performClick().assertIsOn()
        else toggle.assertIsOn().performClick().assertIsOff()
        back()
        back()
    }

    private fun finishSyntheticRun() {
        PocketHubModule.setEnabled(app, PocketHubModule.WORKOUT, false)
        val fixtureBackup = File(app.noBackupFilesDir, "workouts-v1.json.before-per-set-weight")
        if (fixtureBackup.exists()) assertTrue(fixtureBackup.delete())
        // The last test can finish just before the runner exits. A synchronous barrier on
        // the same preferences waits for setEnabled's apply() before the compact process starts.
        val preferences = app.getSharedPreferences("pockethub-modules", Context.MODE_PRIVATE)
        assertTrue(preferences.edit().commit())
        assertFalse(PocketHubModule.isEnabled(app, PocketHubModule.WORKOUT))
    }

    private fun openJournal() {
        compose.onNodeWithText("Дневник тренировок").performScrollTo().performClick()
        waitFor("workout-new")
    }

    @Test
    fun optInRecordRecreateCopyEditDeleteAndReenableWithHistory() {
        // Only a clean instrumentation profile; never replace an existing journal.
        val file = File(app.noBackupFilesDir, "workouts-v1.json")
        assertFalse(file.exists())
        assertFalse(PocketHubModule.isEnabled(app, PocketHubModule.WORKOUT))
        val timers = PocketHubModule.isEnabled(app, PocketHubModule.TIMERS)
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                compose.onNodeWithText("Дневник тренировок").assertDoesNotExist()
                toggleModule(true)
                openJournal()
                tag("workout-empty").assertIsDisplayed()
                tag("workout-count").assertTextEquals("0 тренировок")
                tag("workout-exercise-identity").assertDoesNotExist()
                tag("workout-new").performClick()
                tag("workout-copy").assertDoesNotExist()
                tag("workout-save").performClick()
                tag("workout-error").assertIsDisplayed()
                assertFalse(file.exists())

                input("workout-name-0", "Движение А")
                input("workout-reps-0-0", "9")
                input("workout-weight-0-0", "4,25")
                tag("workout-add-set-0").performScrollTo().performClick()
                tag("workout-reps-0-1").assertIsFocused()
                input("workout-reps-0-1", "6")
                scenario.recreate()
                waitFor("workout-weight-0-0")
                assertEquals("4,25", field("workout-weight-0-0"))
                assertEquals("6", field("workout-reps-0-1"))
                capture("workout-entry")
                tag("workout-add-row").performScrollTo().performClick()
                input("workout-name-1", "Движение Б")
                input("workout-reps-1-0", "4")
                tag("workout-save").assertIsDisplayed().performClick()
                waitFor("workout-open-0")
                val original = runBlocking { WorkoutStore(app).load() }.single()
                assertEquals(2, original.entries.size)
                assertEquals(listOf(9, 6), original.entries[0].sets.map { it.reps })
                assertTrue(original.entries[0].sets.all { it.weightGrams == 4250 })

                tag("workout-new").performClick()
                assertEquals("", field("workout-name-0"))
                tag("workout-copy").performScrollTo().performClick()
                assertEquals("Движение А", field("workout-name-0"))
                assertEquals("Движение Б", field("workout-name-1"))
                assertEquals("", field("workout-reps-0-0"))
                tag("workout-reps-0-0").assertIsNotFocused()
                tag("workout-reps-0-1").assertDoesNotExist()
                assertEquals("", field("workout-weight-0-0"))
                tag("workout-remove-row-1").performScrollTo().performClick()
                input("workout-reps-0-0", "14")
                tag("workout-save").performClick()
                waitFor("workout-open-0")
                val sameDay = runBlocking { WorkoutStore(app).load() }
                assertEquals(2, sameDay.size)
                assertEquals(sameDay[0].localDate, sameDay[1].localDate)
                assertEquals(original, sameDay[1])

                tag("workout-open-0").performClick()
                input("workout-reps-0-0", "15")
                back()
                compose.onNodeWithText("Остаться").performClick()
                tag("workout-save").performClick()
                waitFor("workout-open-0")
                compose.onNodeWithText("Движение А: 15").assertExists()
                tag("workout-count").assertTextEquals("2 тренировки")
                capture("workout-history")
                tag("workout-delete-0").performClick()
                compose.onNodeWithText("Отмена").performClick()
                assertEquals(2, runBlocking { WorkoutStore(app).load() }.size)
                tag("workout-delete-0").performClick()
                tag("workout-confirm-delete").performClick()
                compose.waitUntil(10_000) {
                    compose.onAllNodes(hasText("Движение А: 15")).fetchSemanticsNodes().isEmpty()
                }
                tag("workout-count").assertTextEquals("1 тренировка")
                back()
                toggleModule(false)
                compose.onNodeWithText("Дневник тренировок").assertDoesNotExist()
                assertEquals(listOf(original), runBlocking { WorkoutStore(app).load() })
                toggleModule(true)
                openJournal()
                tag("workout-open-0").performClick()
                assertEquals("Движение Б", field("workout-name-1"))
                assertEquals("4,25", field("workout-weight-0-0"))
                assertEquals(timers, PocketHubModule.isEnabled(app, PocketHubModule.TIMERS))
            }
        } finally {
            finishSyntheticRun()
            file.delete()
        }
    }

    private fun keyboardTop(scenario: ActivityScenario<MainActivity>): Int {
        var top = 0
        scenario.onActivity { screen ->
            val root = screen.window.decorView
            val insets = ViewCompat.getRootWindowInsets(root)
            if (insets?.isVisible(WindowInsetsCompat.Type.ime()) == true) {
                top = root.height - insets.getInsets(WindowInsetsCompat.Type.ime()).bottom
            }
        }
        return top
    }

    private fun tap(id: String) = tag(id).performScrollTo().assertIsDisplayed().performTouchInput { click() }

    // Inject a real key: performTextInput could focus the field itself and hide the regression.
    private fun addAndType(scenario: ActivityScenario<MainActivity>, row: Int, position: Int, digit: Int) {
        tap("workout-add-set-$row")
        val id = "workout-reps-$row-$position"
        val cell = tag(id)
        // Do not scroll, click or request focus on the new cell.
        compose.waitUntil(15_000) {
            val node = cell.fetchSemanticsNode()
            val bounds = node.boundsInWindow
            val top = keyboardTop(scenario)
            top > 0 && node.config[SemanticsProperties.Focused] &&
                bounds.height + 2 >= node.size.height && bounds.bottom <= top + 1
        }
        cell.assertIsDisplayed().assertIsFocused()
        assertEquals("", field(id))
        assertEquals(TextRange.Zero, cell.fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange])
        instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_0 + digit)
        compose.waitUntil(5_000) { field(id) == digit.toString() }
        cell.assertIsFocused()
        assertEquals(TextRange(1), cell.fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange])
    }

    @Test
    fun addedSetTakesInputAcrossWrappedRowsAndNeverStealsItBack() {
        val file = File(app.noBackupFilesDir, "workouts-v1.json")
        assertFalse(file.exists())
        assertFalse(PocketHubModule.isEnabled(app, PocketHubModule.WORKOUT))
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                toggleModule(true)
                openJournal()
                tag("workout-new").performClick()
                tag("workout-reps-0-0").assertIsNotFocused()
                input("workout-name-0", "Пример")
                input("workout-weight-0-0", "2,5")
                tap("workout-reps-0-0").performTextInput("8")
                compose.waitUntil(15_000) { keyboardTop(scenario) > 0 }
                addAndType(scenario, 0, 1, 7)
                addAndType(scenario, 0, 2, 6)
                addAndType(scenario, 0, 3, 5)
                addAndType(scenario, 0, 4, 4)
                assertEquals(listOf("8", "7", "6", "5", "4"), (0..4).map { field("workout-reps-0-$it") })
                assertEquals("2,5", field("workout-weight-0-0"))
                capture("workout-focus-wrapped")

                tap("workout-add-row")
                input("workout-name-1", "Пример")
                tap("workout-reps-1-0").performTextInput("3")
                addAndType(scenario, 1, 1, 2)
                addAndType(scenario, 0, 5, 1)
                assertEquals("2", field("workout-reps-1-1"))
                tag("workout-reps-1-1").assertIsNotFocused()
                instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_TAB)
                tag("workout-reps-0-5").assertIsNotFocused()

                tap("workout-reps-1-0").assertIsFocused()
                compose.waitUntil(15_000) { keyboardTop(scenario) > 0 }
                instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
                compose.waitUntil(10_000) { keyboardTop(scenario) == 0 }
                compose.onNodeWithText("Выйти без сохранения?").assertDoesNotExist()
                tag("workout-reps-0-5").assertIsNotFocused()
                tap("workout-remove-row-0")
                assertEquals("3", field("workout-reps-0-0"))
                assertEquals("2", field("workout-reps-0-1"))
                addAndType(scenario, 0, 2, 9)
                scenario.recreate()
                waitFor("workout-reps-0-2")
                assertEquals("9", field("workout-reps-0-2"))
                tag("workout-reps-0-2").assertIsNotFocused()
            }
        } finally {
            finishSyntheticRun()
            assertFalse(file.exists())
        }
    }

    @Test
    fun openingFullExerciseDoesNotFocusOrAppendPastLimit() {
        val file = File(app.noBackupFilesDir, "workouts-v1.json")
        assertFalse(file.exists())
        assertFalse(PocketHubModule.isEnabled(app, PocketHubModule.WORKOUT))
        try {
            val row = WorkoutRow("Пример", List(MAX_WORKOUT_SETS) { "12" })
            val saved = runBlocking { WorkoutStore(app).save(WorkoutDraft(rows = listOf(row))) }
            PocketHubModule.setEnabled(app, PocketHubModule.WORKOUT, true)
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                openJournal()
                tag("workout-open-0").performClick()
                val last = MAX_WORKOUT_SETS - 1
                tag("workout-reps-0-$last").assertIsNotFocused()
                tag("workout-add-set-0").assertIsNotEnabled()
                tap("workout-add-set-0")
                tag("workout-reps-0-$MAX_WORKOUT_SETS").assertDoesNotExist()
                tag("workout-reps-0-$last").assertIsNotFocused()
                assertEquals("12", field("workout-reps-0-$last"))
                tap("workout-remove-set-0")
                tag("workout-remove-set-0-0").performClick()
                tag("workout-reps-0-$last").assertDoesNotExist()
                addAndType(scenario, 0, last, 8)
                tag("workout-add-set-0").assertIsNotEnabled()
                assertEquals("12", field("workout-reps-0-${last - 1}"))
            }
            assertEquals(saved, runBlocking { WorkoutStore(app).load() })
        } finally {
            finishSyntheticRun()
            file.delete()
        }
    }

    @Test fun removesMiddleSetCompactsAndCancelsWithoutSaving() {
        val file = File(app.noBackupFilesDir, "workouts-v1.json")
        assertFalse(file.exists())
        try {
            val first = WorkoutRow("Пример", listOf("8", "14", "22"), weightsBySet = listOf("8", "12,125", "16"))
            val neighbor = WorkoutRow("Другое", listOf("31"))
            val original = runBlocking { WorkoutStore(app).save(WorkoutDraft(rows = listOf(first, neighbor))) }
            PocketHubModule.setEnabled(app, PocketHubModule.WORKOUT, true)
            ActivityScenario.launch(MainActivity::class.java).use {
                openJournal()
                tag("workout-open-0").performClick()
                tap("workout-remove-set-0")
                tag("workout-remove-set-0-1").performClick()
                assertEquals("8", field("workout-reps-0-0"))
                assertEquals("22", field("workout-reps-0-1"))
                assertEquals("8", field("workout-weight-0-0"))
                assertEquals("16", field("workout-weight-0-1"))
                tag("workout-weight-0-2").assertDoesNotExist()
                tag("workout-reps-0-2").assertDoesNotExist()
                assertEquals("31", field("workout-reps-1-0"))
                back()
                compose.onNodeWithText("Выйти", useUnmergedTree = false).performClick()
                waitFor("workout-open-0")
                assertEquals(original, runBlocking { WorkoutStore(app).load() })

                tag("workout-open-0").performClick()
                tap("workout-remove-set-0")
                tag("workout-remove-set-0-1").performClick()
                tag("workout-save").performClick()
                waitFor("workout-open-0")
                val saved = runBlocking { WorkoutStore(app).load() }.single()
                assertEquals(original.single().id, saved.id)
                assertEquals(listOf(8, 22), saved.entries[0].sets.map { set -> set.reps })
                assertEquals(listOf(8000, 16000), saved.entries[0].sets.map { set -> set.weightGrams })
                assertEquals(original.single().entries[1], saved.entries[1])
            }
        } finally {
            finishSyntheticRun()
            // This test saves an edited synthetic record; clean it only after assertions.
            if (file.exists()) assertTrue(file.delete())
            assertFalse(file.exists())
        }
    }

    @Test fun individualSetWeightsStayIndependentAndRepeatCopiesMixedLoads() {
        val file = File(app.noBackupFilesDir, "workouts-v1.json")
        assertFalse(file.exists())
        try {
            val row = WorkoutRow("Приседания", listOf("12", "10", "8"), weightsBySet = listOf("8", "12", "16"))
            val original = runBlocking { WorkoutStore(app).save(WorkoutDraft(rows = listOf(row))) }.single()
            PocketHubModule.setEnabled(app, PocketHubModule.WORKOUT, true)
            ActivityScenario.launch(MainActivity::class.java).use {
                openJournal()
                tag("workout-new").performClick()
                tap("workout-repeat")
                assertEquals("8", field("workout-weight-0-0"))
                assertEquals("12", field("workout-weight-0-1"))
                assertEquals("16", field("workout-weight-0-2"))
                tap("workout-add-set-0")
                assertEquals("16", field("workout-weight-0-3"))
                input("workout-weight-0-1", "12,125")
                assertEquals("16", field("workout-weight-0-2"))
                tag("workout-weight-0-3").performScrollTo().performTextClearance()
                tap("workout-add-set-0")
                assertEquals("", field("workout-weight-0-4"))
                assertEquals(original, runBlocking { WorkoutStore(app).load() }.single())
            }
        } finally {
            finishSyntheticRun()
            if (file.exists()) assertTrue(file.delete())
        }
    }

    @Test fun androidKeystoreConsentSurvivesReopeningButNotReplacingAnAccount() {
        val original = WorkoutConsent.epoch("synthetic-device", "fixture-one")
        assertEquals(64, original.length)
        assertEquals(original, WorkoutConsent.epoch("synthetic-device", "fixture-one"))
        assertFalse(original == WorkoutConsent.epoch("synthetic-device", "fixture-two"))
        assertFalse(original == WorkoutConsent.epoch("synthetic-other", "fixture-one"))
    }

    @Test fun narrowHeadersKeepFullPaneNamesAndCloudControlsInRussianAndEnglish() {
        var taps = 0
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                activity.setContent {
                    PocketHubTheme {
                        CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 1.3f)) {
                            Column(Modifier.width(280.dp).padding(top = 40.dp)) {
                                for (title in listOf("Дневник тренировок", "Workout journal")) {
                                    WorkoutHistoryHeader(title, true, {}, {}) {
                                        WorkoutCloudButton(JournalCloud.OFF, true) { taps++ }
                                    }
                                }
                            }
                        }
                    }
                }
            }
            for (name in listOf("Дневник тренировок", "Workout journal")) {
                compose.onNode(SemanticsMatcher.expectValue(SemanticsProperties.PaneTitle, name)).assertIsDisplayed()
            }
            for ((index, name) in listOf("Дневник тренировок", "Workout journal").withIndex()) {
                val title = compose.onNodeWithText(name).assertIsDisplayed().fetchSemanticsNode()
                val layouts = mutableListOf<TextLayoutResult>()
                val measure = title.config[SemanticsActions.GetTextLayoutResult]
                compose.runOnIdle { assertTrue(measure.action!!.invoke(layouts)) }
                assertFalse(layouts.single().hasVisualOverflow)
                compose.onAllNodes(hasTestTag("workout-cloud"))[index].assertIsDisplayed().performClick()
            }
            compose.onNodeWithText("Облако").assertDoesNotExist()
            compose.onNodeWithText("Cloud").assertDoesNotExist()
            compose.waitForIdle()
            assertEquals(2, taps)
        }
    }

    private fun awaitCloud(label: String) {
        val badge = hasTestTag("workout-cloud") and SemanticsMatcher.expectValue(
            SemanticsProperties.StateDescription, label)
        compose.waitUntil(10_000) { compose.onAllNodes(badge).fetchSemanticsNodes().size == 1 }
    }

    @Test fun compactHistoryKeepsFullTitleAndTouchTargetsInBothThemesAndLargeText() {
        val file = File(app.noBackupFilesDir, "workouts-v1.json")
        assertFalse(file.exists())
        assertFalse(PocketHubModule.isEnabled(app, PocketHubModule.WORKOUT))
        assertEquals("11 тренировок", workoutCount(11))
        assertEquals("21 тренировка", workoutCount(21))
        assertEquals("102 тренировки", workoutCount(102))
        try {
            val store = WorkoutStore(app)
            runBlocking {
                for (day in listOf(14, 17)) store.save(WorkoutDraft(localDate = LocalDate.of(2026, 12, day),
                    rows = listOf(
                        WorkoutRow("Отжимания", listOf("8", "7", "7")),
                        WorkoutRow("Подтягивания", listOf("2", "2", "1")),
                        WorkoutRow("Приседания", listOf("12", "10", "8"), weightsBySet = listOf("8", "12", "16"))
                    )))
            }
            val mode = mutableStateOf(false to 1f)
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity { activity ->
                    activity.setContent {
                        val (dark, scale) = mode.value
                        PocketHubTheme(dark = dark) {
                            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, scale)) {
                                WorkoutScreen(onBack = {})
                            }
                        }
                    }
                }
                waitFor("workout-new")
                awaitCloud("Синхронизация выключена")
                for ((dark, scale) in listOf(false to 1f, true to 1f, false to 1.6f, true to 2f)) {
                    compose.runOnIdle { mode.value = dark to scale }
                    compose.waitForIdle()
                    val title = tag("workout-heading").assertIsDisplayed().assertTextEquals("Дневник тренировок")
                        .fetchSemanticsNode()
                    val result = mutableListOf<TextLayoutResult>()
                    val measure = title.config[SemanticsActions.GetTextLayoutResult]
                    compose.runOnIdle { assertTrue(measure.action!!.invoke(result)) }
                    assertFalse(result.single().hasVisualOverflow)
                    val cloud = tag("workout-cloud").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
                    val menu = tag("workout-more").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
                    val add = tag("workout-new").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
                    assertTrue(cloud.right <= menu.left)
                    assertTrue(title.boundsInRoot.right <= cloud.left || title.boundsInRoot.top >= cloud.bottom)
                    assertTrue(title.boundsInRoot.bottom <= add.top)
                    val min = (48 * app.resources.displayMetrics.density + 0.5f).toInt()
                    assertTrue(cloud.width >= min && cloud.height >= min && menu.width >= min && menu.height >= min)
                    tag("workout-count").assertIsDisplayed().assertTextEquals("2 тренировки")
                    tag("workout-open-0").assertIsDisplayed()
                    tag("workout-sync-now").assertDoesNotExist()
                    tag("workout-sync-message").assertDoesNotExist()
                    tag("workout-exercise-identity").assertDoesNotExist()
                    val theme = if (dark) "dark" else "light"
                    capture(if (scale == 1f) "workout-history-$theme" else "workout-large-$theme")
                }
                tag("workout-cloud").performClick()
                tag("workout-sync-now").performScrollTo().assertIsDisplayed().assertIsNotEnabled()
                tag("workout-cloud-settings").performScrollTo().assertIsDisplayed()
                compose.onNodeWithContentDescription("Закрыть").performScrollTo().performClick()
                tag("workout-more").performClick()
                tag("workout-exercise-identity").assertIsDisplayed()
                capture("workout-more-large")
            }
        } finally {
            finishSyntheticRun()
            if (file.exists()) assertTrue(file.delete())
        }
    }

    @Test fun workoutCloudIsOptInPreviewsMergesAndResolvesWithoutRealCredentials() {
        val file = File(app.noBackupFilesDir, "workouts-v1.json")
        val backup = File(file.path + ".before-sync")
        val module = PocketHubModule.WORKOUT
        assertFalse(file.exists())
        assertFalse(backup.exists())
        assertFalse(PocketHubModule.isEnabled(app, module))
        val space = "00000000-0000-4000-8000-000000000001"
        val workout = "00000000-0000-4000-8000-000000000002"
        val event = "00000000-0000-4000-8000-000000000010"
        val filename = "phw1-" + event + ".json"
        val files = java.util.concurrent.ConcurrentHashMap<String, String>()
        files[filename] = """{"schemaVersion":1,"spaceId":"$space","eventId":"$event","workoutId":"$workout","parents":[],"workout":{"id":"$workout","localDate":"2026-02-01","updatedAtUtc":"2026-02-01T04:05:06Z","entries":[{"exerciseId":"00000000-0000-4000-8000-000000000003","nameAtTime":"С устройства Б","sets":[{"reps":4,"weightGrams":null}]}],"restSeconds":90}}"""
        val reads = java.util.concurrent.atomic.AtomicInteger()
        val pause = AtomicReference<CompletableDeferred<Unit>?>(null)
        val failure = AtomicReference<Exception?>(null)
        val parent = object : ImmutableObjectStore {
            override suspend fun listNames(): List<String> = error("No reminder listing")
            override suspend fun createIfAbsent(name: String, content: String): Unit = error("No writes to parent")
            override suspend fun read(name: String): String {
                reads.incrementAndGet()
                pause.get()?.await()
                failure.get()?.let { throw it }
                assertEquals(SyncSpaceIdentity.OBJECT_NAME, name)
                return SyncSpaceIdentity(space).encode()
            }
        }
        val folder = object : WorkoutDirectory {
            override suspend fun listNames() = files.keys.toList()
            override suspend fun listIfPresent() = listNames()
            override suspend fun createFolder(): Unit = error("Already exists")
            override suspend fun read(name: String) = files.getValue(name)
            override suspend fun createIfAbsent(name: String, content: String) {
                files.putIfAbsent(name, content)
            }
        }
        val local = WorkoutStore(file)
        val cloud = WorkoutCloud(local) { WorkoutEndpoint(WorkoutBinding(space, "a", "initial"),
            "Облако для теста", parent, folder) { true } }
        try {
            WorkoutCloudTestHooks.factory = { cloud }
            runBlocking {
                local.save(WorkoutDraft(id = java.util.UUID.fromString(workout),
                    rows = listOf(WorkoutRow("С устройства А", listOf("7")))))
            }
            ActivityScenario.launch(MainActivity::class.java).use {
                toggleModule(true)
                openJournal()
                tag("workout-sync-now").assertDoesNotExist()
                awaitCloud("Синхронизация выключена")
                tag("workout-cloud").performClick()
                tag("workout-cloud-status").assertTextEquals("Синхронизация выключена")
                tag("workout-last-sync").assertDoesNotExist()
                tag("workout-sync-now").assertIsNotEnabled()
                assertEquals(0, reads.get())
                capture("workout-cloud-off")
                tag("workout-cloud-settings").performScrollTo().performClick()
                fun toggle() = tag("workout-sync-toggle").performScrollTo()
                compose.waitUntil(10_000) {
                    compose.onAllNodes(hasTestTag("workout-sync-toggle")).fetchSemanticsNodes()
                        .firstOrNull()?.config?.contains(SemanticsProperties.Disabled) == false
                }
                toggle().assertIsOff().performClick()
                waitFor("workout-sync-confirm")
                assertEquals(1, files.size)
                capture("workout-cloud-preview")
                compose.onNodeWithText("Отмена").performClick()
                toggle().assertIsOff().performClick()
                waitFor("workout-sync-confirm")
                tag("workout-sync-confirm").performClick()
                waitFor("workout-conflicts")
                toggle().assertIsOn()
                assertEquals(2, files.size)
                back()
                waitFor("workout-new")
                awaitCloud("Нужно выбрать версию")
                tag("workout-cloud").performClick()
                tag("workout-last-sync").assertDoesNotExist()
                tag("workout-conflicts").performScrollTo().assertIsDisplayed()
                tag("workout-cloud-settings").performScrollTo().performClick()
                waitFor("workout-conflicts")
                tag("workout-conflicts").performScrollTo().performClick()
                waitFor("workout-variant-0")
                tag("workout-variant-0").performScrollTo().performClick()
                capture("workout-cloud-conflict")
                tag("workout-resolve").performClick()
                compose.waitUntil(10_000) {
                    files.size == 3 && compose.onAllNodes(hasTestTag("workout-conflicts")).fetchSemanticsNodes().isEmpty()
                }
                assertEquals(1, runBlocking { local.load() }.size)
                back()
                waitFor("workout-new")
                awaitCloud("Синхронизация завершена")
                val initialReads = reads.get()
                tag("workout-cloud").performClick()
                tag("workout-last-sync").assertIsDisplayed()
                tag("workout-cloud-status").assertTextEquals("Синхронизация завершена")
                assertEquals(initialReads, reads.get())
                capture("workout-cloud-ok")
                val gate = CompletableDeferred<Unit>()
                pause.set(gate)
                try {
                    tag("workout-sync-now").performScrollTo().performClick()
                    awaitCloud("Идёт синхронизация…")
                    tag("workout-sync-now").assertIsNotEnabled()
                    tag("workout-cloud-status").assertTextEquals("Идёт синхронизация…")
                    capture("workout-cloud-running")
                    compose.onNodeWithContentDescription("Закрыть").performClick()
                    awaitCloud("Идёт синхронизация…")
                    compose.waitUntil(10_000) { reads.get() > initialReads }
                    tag("workout-cloud").performClick()
                    assertEquals(initialReads + 1, reads.get())
                    tag("workout-sync-now").assertIsNotEnabled()
                } finally {
                    pause.set(null)
                    gate.complete(Unit)
                }
                awaitCloud("Синхронизация завершена")
                val receipt = tag("workout-last-sync").fetchSemanticsNode().config[SemanticsProperties.Text]
                failure.set(UnknownHostException("synthetic-offline"))
                tag("workout-sync-now").performScrollTo().performClick()
                awaitCloud("Облако недоступно")
                tag("workout-cloud-status").assertTextEquals("Облако недоступно")
                tag("workout-sync-message").assertTextEquals("Не удалось подключиться к облаку. Проверьте сеть и повторите.")
                capture("workout-cloud-unavailable")
                failure.set(IllegalArgumentException("synthetic-private-value"))
                tag("workout-sync-now").performScrollTo().performClick()
                awaitCloud("Ошибка синхронизации")
                tag("workout-sync-message").assertTextEquals("Проверьте формат и размер данных в облаке. Обмен остановлен.")
                assertEquals(receipt, tag("workout-last-sync").fetchSemanticsNode().config[SemanticsProperties.Text])
                capture("workout-cloud-error")
                failure.set(null)
                tag("workout-sync-now").performScrollTo().performClick()
                awaitCloud("Синхронизация завершена")
                tag("workout-cloud-settings").performScrollTo().performClick()
                waitFor("workout-sync-toggle")
                waitFor("workout-sync-now")
                toggle().assertIsOn().performClick()
                compose.waitUntil(10_000) {
                    compose.onAllNodes(hasTestTag("workout-sync-now")).fetchSemanticsNodes().isEmpty()
                }
                toggle().assertIsOff()
                assertEquals(3, files.size)
                assertFalse(runBlocking { cloud.status() }.enabled)
            }
        } finally {
            WorkoutCloudTestHooks.factory = null
            finishSyntheticRun()
            file.delete()
            backup.delete()
        }
    }

    private fun capture(name: String) {
        val args = InstrumentationRegistry.getArguments()
        if (args.getString("captureScreenshots") != "true") return
        compose.waitForIdle()
        val image = requireNotNull(instrumentation.uiAutomation.takeScreenshot())
        try {
            val directory = requireNotNull(app.getExternalFilesDir(args.getString("screenshotDirectory") ?: "screenshots"))
            File(directory, "$name.png").outputStream().use {
                check(image.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
        } finally {
            image.recycle()
        }
    }
    @Test fun explicitStandardAndReviewedAliasSurviveWithoutRewritingWorkouts() {
        val file = File(app.noBackupFilesDir, "workouts-v1.json")
        val before = File(app.noBackupFilesDir, "workouts-v1.json.before-aliases")
        val aliases = File(app.noBackupFilesDir, "exercise-aliases-v1-local.json")
        assertFalse(file.exists() || before.exists() || aliases.exists())
        val canonical = StandardExercise.PUSH_UP.id
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                toggleModule(true)
                openJournal()
                tag("workout-new").performClick()
                input("workout-name-0", "Отжимания")
                input("workout-reps-0-0", "7")
                tag("workout-save").performClick()
                waitFor("workout-open-0")
                val legacy = runBlocking { WorkoutStore(app).load() }.single().entries.single().exerciseId.toString()
                assertFalse(legacy == canonical)
                tag("workout-new").performClick()
                tag("workout-standard-0").performScrollTo().performClick()
                tag("workout-standard-push-up").performClick()
                input("workout-reps-0-0", "10")
                tag("workout-save").performClick()
                compose.waitUntil(10_000) { compose.onAllNodes(hasTestTag("workout-open-1")).fetchSemanticsNodes().isNotEmpty() }
                val original = file.readBytes()
                val records = runBlocking { WorkoutStore(app).load() }
                assertEquals(setOf(legacy, canonical), records.map { it.entries.single().exerciseId.toString() }.toSet())

                tag("workout-exercise-identity").assertDoesNotExist()
                compose.onNodeWithContentDescription("Меню дневника").performClick()
                tag("workout-exercise-identity").assertIsDisplayed().performClick()
                waitFor("workout-exercise-identity-panel")
                val list = tag("workout-exercise-identity-panel")
                val source = "workout-exercise-identity-" + legacy
                val target = "workout-exercise-identity-" + canonical
                list.performScrollToNode(hasTestTag(source))
                tag(source).performClick()
                list.performScrollToNode(hasTestTag(target))
                tag(target).performClick()
                tag("workout-exercise-identity-confirm").assertIsDisplayed()
                assertFalse(aliases.exists() || before.exists())
                compose.onNodeWithText("Отмена").performClick()
                assertFalse(aliases.exists() || before.exists())
                tag(target).performClick()
                tag("workout-exercise-identity-confirm").performClick()
                compose.waitUntil(10_000) { aliases.isFile }
                assertTrue(before.readBytes().contentEquals(original))
                assertTrue(file.readBytes().contentEquals(original))
                val linked = hasTestTag(source) and hasText("→ Отжимания", substring = true)
                fun awaitVisibleLink() {
                    compose.waitUntil(timeoutMillis = 10_000) {
                        compose.onAllNodes(linked).fetchSemanticsNodes().isNotEmpty()
                    }
                    tag("workout-exercise-identity-panel").performScrollToNode(linked)
                    compose.onNode(linked).assertIsDisplayed()
                }
                // Durable file creation can precede the UI returning from its target picker.
                awaitVisibleLink()
                scenario.recreate()
                waitFor("workout-exercise-identity-panel")
                awaitVisibleLink()
            }
        } finally {
            finishSyntheticRun()
            aliases.delete()
            before.delete()
            file.delete()
        }
    }

}
