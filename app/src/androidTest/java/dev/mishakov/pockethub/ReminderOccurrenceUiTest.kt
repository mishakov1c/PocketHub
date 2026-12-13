package dev.mishakov.pockethub

import android.Manifest
import android.content.Context
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.mishakov.pockethub.data.ReminderDatabase
import dev.mishakov.pockethub.data.ReminderEntity
import dev.mishakov.pockethub.data.ReminderRepository
import dev.mishakov.pockethub.data.SnoozeIntervalStore
import dev.mishakov.pockethub.model.OccurrenceState
import dev.mishakov.pockethub.model.ReminderDates
import dev.mishakov.pockethub.model.SnoozeIntervals
import java.time.LocalDate
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ReminderOccurrenceUiTest {
    @get:Rule val compose = createEmptyComposeRule()

    private val context: Context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val database get() = ReminderDatabase.getInstance(context)
    private val reminders get() = ReminderRepository(database)
    private val snoozeStore get() = SnoozeIntervalStore.get(context)
    private lateinit var activity: ActivityScenario<MainActivity>
    private val fixtureIds = listOf("ui-occ-move", "ui-occ-skip", "ui-occ-undo")

    @Before
    fun prepare() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.uiAutomation.grantRuntimePermission(
            context.packageName, Manifest.permission.POST_NOTIFICATIONS
        )
        snoozeStore.restoreDefaults()
        runBlocking {
            fixtureIds.forEach {
                reminders.delete(it)
            }
        }
    }

    @After
    fun cleanUp() {
        if (::activity.isInitialized) activity.close()
        snoozeStore.restoreDefaults()
        runBlocking { fixtureIds.forEach { reminders.delete(it) } }
    }

    @Test
    fun undoClosedTaskFromTodayDoesNotChangeTheDailySchedule() {
        val due = LocalDate.now().atTime(12, 0)
        val time = ReminderDates.formatStorage(due)
        val id = "ui-occ-undo"
        seed(ReminderEntity(id, "UI возврат дела", time, "daily", true, null, null))
        val action = runBlocking {
            val repository = dev.mishakov.pockethub.data.ReminderOccurrenceRepository(database)
            assertTrue(repository.complete(id, listOf(time), time).applied)
            database.occurrenceDao().getForSeries(id).single()
        }
        activity = ActivityScenario.launch(MainActivity::class.java)
        fun click(tag: String) {
            compose.waitUntil(5_000) { compose.onAllNodes(hasTestTag(tag)).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag(tag).performScrollTo().performClick()
        }
        click("home-tab-0")
        click("home-closed")
        click("home-restore-${action.id}")
        compose.waitUntil(5_000) {
            !ReminderRepository.mutationLock.isLocked &&
                compose.onAllNodes(hasTestTag("home-done-$id-$due")).fetchSemanticsNodes().isNotEmpty()
        }
        assertEquals(time, runBlocking { database.reminderDao().getById(id)?.dueLocal })
    }

    @Test
    fun settingsEditAndRestoreSnoozeIntervals() {
        activity = ActivityScenario.launch(MainActivity::class.java)
        compose.onNodeWithContentDescription("Настройки").performClick()
        compose.onNodeWithTag("snooze-intervals").performScrollTo().performClick()
        compose.onNodeWithTag("snooze-add-input").performTextInput("25")
        compose.onNodeWithTag("snooze-add").performClick()
        compose.onNodeWithTag("snooze-done").performClick()
        assertTrue(25 in snoozeStore.intervals())

        compose.onNodeWithTag("snooze-intervals").performScrollTo().performClick()
        compose.onNodeWithTag("snooze-restore").performClick()
        compose.onNodeWithTag("snooze-done").performClick()
        assertEquals(SnoozeIntervals.DEFAULTS, snoozeStore.intervals())
    }

    @Test
    fun moveActionFromTheListKeepsTheSeriesSchedule() {
        val due = LocalDate.now().atTime(12, 0)
        seed(
            ReminderEntity(
                "ui-occ-move", "UI перенос", ReminderDates.formatStorage(due),
                "daily", true, null, null
            )
        )
        openReminders("UI перенос")
        compose.onNodeWithTag("occurrence-actions-ui-occ-move", useUnmergedTree = true).performClick()
        compose.waitUntil(5_000) {
            compose.onAllNodes(hasTestTag("occurrence-move")).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag("occurrence-move").performClick()
        compose.onNodeWithTag("date-tomorrow").performClick()
        compose.onNodeWithText("Готово").performClick()
        compose.onNodeWithText("Готово").performClick()

        compose.waitUntil(5_000) {
            runBlocking { database.occurrenceDao().getForSeries("ui-occ-move").isNotEmpty() }
        }
        val stored = runBlocking { database.occurrenceDao().getForSeries("ui-occ-move").single() }
        assertEquals(OccurrenceState.MOVED.key, stored.state)
        assertNotNull(stored.effectiveLocal)
        assertEquals(
            "daily",
            runBlocking { database.reminderDao().getById("ui-occ-move")?.repeat }
        )
        assertEquals(
            ReminderDates.formatStorage(due),
            runBlocking { database.reminderDao().getById("ui-occ-move")?.dueLocal }
        )
    }

    @Test
    fun skipActionClosesASingleOnceOnlyOccurrenceWithoutADialog() {
        val due = LocalDate.now().plusDays(1).atTime(12, 0)
        seed(
            ReminderEntity(
                "ui-occ-skip", "UI пропуск", ReminderDates.formatStorage(due),
                "once", true, null, null
            )
        )
        openReminders("UI пропуск")
        compose.onNodeWithTag("occurrence-actions-ui-occ-skip", useUnmergedTree = true).performClick()
        compose.waitUntil(5_000) {
            compose.onAllNodes(hasTestTag("occurrence-skip")).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag("occurrence-skip").performClick()

        compose.waitUntil(5_000) {
            runBlocking { database.occurrenceDao().getForSeries("ui-occ-skip").isNotEmpty() }
        }
        val stored = runBlocking { database.occurrenceDao().getForSeries("ui-occ-skip").single() }
        assertEquals(OccurrenceState.SKIPPED.key, stored.state)
        assertFalse(runBlocking { database.reminderDao().getById("ui-occ-skip")!!.active })
    }

    private fun seed(item: ReminderEntity) = runBlocking { reminders.save(item) }

    private fun openReminders(title: String) {
        activity = ActivityScenario.launch(MainActivity::class.java)
        compose.onNodeWithText("Напоминания").performClick()
        compose.waitUntil(5_000) {
            compose.onAllNodes(hasTestTag("reminder-list")).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag("reminder-list").performScrollToNode(hasText(title))
    }
}
