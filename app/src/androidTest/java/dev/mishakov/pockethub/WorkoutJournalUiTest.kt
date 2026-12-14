package dev.mishakov.pockethub

import android.graphics.Bitmap
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.mishakov.pockethub.modules.PocketHubModule
import dev.mishakov.pockethub.workout.WorkoutStore
import java.io.File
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
                tag("workout-new").performClick()
                tag("workout-copy").assertDoesNotExist()
                tag("workout-save").performClick()
                tag("workout-error").assertIsDisplayed()
                assertFalse(file.exists())

                input("workout-name-0", "Движение А")
                input("workout-reps-0-0", "9")
                tag("workout-add-set-0").performScrollTo().performClick()
                input("workout-reps-0-1", "6")
                input("workout-weight-0", "4,25")
                scenario.recreate()
                waitFor("workout-weight-0")
                assertEquals("4,25", field("workout-weight-0"))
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
                tag("workout-reps-0-1").assertDoesNotExist()
                assertEquals("", field("workout-weight-0"))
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
                capture("workout-history")
                tag("workout-delete-0").performClick()
                compose.onNodeWithText("Отмена").performClick()
                assertEquals(2, runBlocking { WorkoutStore(app).load() }.size)
                tag("workout-delete-0").performClick()
                tag("workout-confirm-delete").performClick()
                compose.waitUntil(10_000) {
                    compose.onAllNodes(hasText("Движение А: 15")).fetchSemanticsNodes().isEmpty()
                }
                back()
                toggleModule(false)
                compose.onNodeWithText("Дневник тренировок").assertDoesNotExist()
                assertEquals(listOf(original), runBlocking { WorkoutStore(app).load() })
                toggleModule(true)
                openJournal()
                tag("workout-open-0").performClick()
                assertEquals("Движение Б", field("workout-name-1"))
                assertEquals("4,25", field("workout-weight-0"))
                assertEquals(timers, PocketHubModule.isEnabled(app, PocketHubModule.TIMERS))
            }
        } finally {
            PocketHubModule.setEnabled(app, PocketHubModule.WORKOUT, false)
            file.delete()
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
}
