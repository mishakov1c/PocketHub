package dev.mishakov.pockethub

import android.Manifest
import android.content.Context
import android.graphics.Bitmap
import java.io.File
import androidx.compose.ui.test.isDisplayed
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.test.click
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.mishakov.pockethub.data.ReminderDatabase
import dev.mishakov.pockethub.data.ReminderEntity
import dev.mishakov.pockethub.data.ReminderOccurrenceEntity
import dev.mishakov.pockethub.data.ReminderRepository
import dev.mishakov.pockethub.data.SnoozeIntervalStore
import dev.mishakov.pockethub.model.OccurrenceState
import dev.mishakov.pockethub.model.ReminderDates
import dev.mishakov.pockethub.model.ReminderOccurrenceIdentity
import dev.mishakov.pockethub.model.SnoozeIntervals
import java.time.LocalDate
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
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
    private val fixtureIds = listOf("ui-occ-move", "ui-occ-skip", "ui-occ-undo", "ui-home-star", "ui-home-slots")
    private val homePrefs get() = context.getSharedPreferences("home_reminders", Context.MODE_PRIVATE)
    private var originalStars = false
    private var originalAgenda: String? = null
    private val restartId = "ui-once-" + java.util.UUID.randomUUID()

    private fun capture(name: String) {
        if (InstrumentationRegistry.getArguments().getString("captureScreenshots") != "true") return
        compose.waitForIdle()
        val image = requireNotNull(InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot())
        try {
            val folder = InstrumentationRegistry.getArguments().getString("screenshotDirectory") ?: "screenshots"
            val directory = requireNotNull(context.getExternalFilesDir(folder))
            File(directory, "$name.png").outputStream().use {
                check(image.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
        } finally {
            image.recycle()
        }
    }

    @Before
    fun prepare() {
        context.getSharedPreferences("reminder_list_ui", Context.MODE_PRIVATE).edit().clear().commit()
        originalStars = homePrefs.getBoolean("stars", false)
        originalAgenda = homePrefs.getString("agenda_view", null)
        homePrefs.edit().remove("agenda_view").remove("overdue_collapsed").remove("upcoming_collapsed").commit()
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
        homePrefs.edit().putBoolean("stars", originalStars).putString("agenda_view", originalAgenda)
            .remove("overdue_collapsed").remove("upcoming_collapsed").commit()
        snoozeStore.restoreDefaults()
        runBlocking { fixtureIds.forEach { reminders.delete(it) } }
    }

    @Test
    fun emptyOverdueSectionDisappearsAndReturnsInTodayAndBothWeekSurfaces() {
        val today = LocalDate.now()
        val now = java.time.LocalDateTime.now()
        // Keep an upcoming item visible in Today except in the final minutes of the day.
        // The fixed-clock native renderer independently covers that branch deterministically.
        val upcoming = today.atTime(23, 59).takeIf { it > now.plusMinutes(2) } ?: today.plusDays(1).atTime(9, 0)
        val overdue = today.minusDays(1).atTime(12, 0)
        val futureId = "ui-empty-overdue-future"
        val pastIds = (0..2).map { "ui-empty-overdue-past-$it" }
        val ids = listOf(futureId) + pastIds
        val upcomingToday = upcoming.toLocalDate() == today
        fun noOverdue() {
            compose.waitUntil(5_000) {
                compose.onAllNodes(hasText("Просроченные", substring = true)).fetchSemanticsNodes().isEmpty()
            }
            compose.onNodeWithText("Просроченные", substring = true).assertDoesNotExist()
        }
        fun futureToday() {
            if (upcomingToday) {
                compose.onNodeWithText("Сегодня · 1").assertExists()
                compose.onNodeWithTag("home-group-upcoming").assertExists()
                compose.onNodeWithTag("home-count-upcoming", useUnmergedTree = true).assertTextEquals("1")
                awaitTag("home-actions-$futureId-$upcoming")
            } else {
                compose.onNodeWithText("Сегодня · 0").assertExists()
                compose.onNodeWithText("На сегодня дел нет").assertExists()
            }
        }
        fun exercise(index: Int, week: Boolean) {
            noOverdue()
            if (!week) futureToday()
            else if (dev.mishakov.pockethub.ui.home.weekMonday(upcoming.toLocalDate()) ==
                dev.mishakov.pockethub.ui.home.weekMonday(today)) awaitTag("home-actions-$futureId-$upcoming")
            if (index < 2) compose.onNodeWithTag("home-tab-0").performScrollTo()
            else compose.onNodeWithTag("week-range").performScrollTo()
            capture("empty-overdue-$index-before")
            val id = pastIds[index]
            seed(ReminderEntity(id, "Проверка просрочки", ReminderDates.formatStorage(overdue), "once", true, null, null))
            awaitTag("home-done-$id-$overdue")
            if (week) compose.onNodeWithText("Просроченные · 1").performScrollTo().assertIsDisplayed()
            else {
                compose.onNodeWithTag("home-group-overdue").performScrollTo().assertIsDisplayed()
                compose.onNodeWithTag("home-count-overdue", useUnmergedTree = true).assertTextEquals("1")
            }
            capture("empty-overdue-$index-open")
            tap("home-done-$id-$overdue")
            noOverdue()
            compose.onNodeWithTag("home-done-$id-$overdue").assertDoesNotExist()
            if (!week) futureToday()
            else if (dev.mishakov.pockethub.ui.home.weekMonday(upcoming.toLocalDate()) ==
                dev.mishakov.pockethub.ui.home.weekMonday(today)) awaitTag("home-actions-$futureId-$upcoming")
            if (index < 2) compose.onNodeWithTag("home-tab-0").performScrollTo()
            else compose.onNodeWithTag("week-range").performScrollTo()
            capture("empty-overdue-$index-after")
        }
        try {
            runBlocking { ids.forEach { reminders.delete(it) } }
            seed(ReminderEntity(futureId, "Предстоящее дело", ReminderDates.formatStorage(upcoming), "once", true, null, null))
            activity = ActivityScenario.launch(MainActivity::class.java)
            tap("home-tab-0")
            exercise(0, false)
            tap("home-tab-1")
            exercise(1, true)
            compose.onNodeWithText("Напоминания").performScrollTo().performClick()
            awaitTag("reminder-mode-1")
            compose.onNodeWithTag("reminder-mode-1").assertIsDisplayed().performClick()
            exercise(2, true)
            assertTrue(runBlocking { database.reminderDao().getById(futureId)!!.active })
            assertTrue(runBlocking { database.occurrenceDao().getForSeries(futureId).isEmpty() })
        } finally {
            if (::activity.isInitialized) activity.close()
            runBlocking { ids.forEach { reminders.delete(it) } }
        }
    }

    @Test
    fun todayShowsCarriedAndUpcomingTasksAndOneAddButton() {
        val today = LocalDate.now()
        val labels = listOf("Позвонить в сервис", "Книга 10 мин", "Зарядка", "Чай", "Купить молоко", "Книга 10 мин")
        val slots = listOf(today.minusDays(1).atTime(17, 0), today.atStartOfDay(), today.atTime(15, 0),
            today.atTime(12, 0), today.atTime(18, 0), today.minusDays(1).atTime(18, 0))
        val ids = labels.indices.map { "today-plan-$it" }
        try {
            labels.forEachIndexed { index, title ->
                val stamp = ReminderDates.formatStorage(slots[index])
                val item = ReminderEntity(ids[index], title, stamp, if (index == 2) "daily" else "once",
                    active = true, repeatDay = null, repeatMonth = null)
                seed(item)
                if (index == 3 || index == 5) runBlocking {
                    val effective = today.atTime(if (index == 3) 15 else 19, if (index == 3) 30 else 0)
                    database.occurrenceDao().save(ReminderOccurrenceEntity(ReminderOccurrenceIdentity.id(item.id, slots[index]),
                        item.id, stamp, if (index == 3) "snoozed" else "moved", ReminderDates.formatStorage(effective)))
                }
            }
            activity = ActivityScenario.launch(MainActivity::class.java)
            tap("home-tab-0")
            compose.onNodeWithTag("home-add").assertExists()
            ids.forEachIndexed { index, id -> awaitTag("home-done-$id-${slots[index]}") }
            compose.onNodeWithTag("home-done-${ids.last()}-${slots.last()}").performScrollTo()
            capture("today-plan")
            tap("home-more-${ids[2]}-${slots[2]}")
            awaitTag("home-delete")
            compose.onNodeWithTag("occurrence-day").assertDoesNotExist()
            capture("today-menu")
        } finally {
            runBlocking { ids.forEach { reminders.delete(it) } }
        }
    }

    @Test
    fun closedTaskIsHiddenWithoutHistoryAndDailyScheduleIsIntact() {
        val due = LocalDate.now().atTime(12, 0)
        val time = ReminderDates.formatStorage(due)
        val id = "ui-occ-undo"
        seed(ReminderEntity(id, "UI возврат дела", time, "daily", true, null, null))
        val action = runBlocking {
            val repository = dev.mishakov.pockethub.data.ReminderOccurrenceRepository(database)
            assertTrue(repository.complete(id, listOf(time), time).applied)
            database.occurrenceDao().getForSeries(id).single()
        }
        // Home omits the whole card if the last non-favorite task is closed.
        // Keep a real open slot on screen so the absence checks are meaningful.
        val open = due.plusHours(1)
        seed(ReminderEntity("ui-occ-move", "UI открытое дело", ReminderDates.formatStorage(open),
            "daily", true, null, null))
        activity = ActivityScenario.launch(MainActivity::class.java)
        tap("home-tab-0")
        awaitTag("home-done-ui-occ-move-$open")
        compose.onNodeWithTag("home-done-ui-occ-move-$open").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("home-actions-$id-$due").assertDoesNotExist()
        compose.onNodeWithText("UI возврат дела").assertDoesNotExist()
        compose.onNodeWithTag("home-closed").assertDoesNotExist()
        compose.onNodeWithTag("home-restore-${action.id}").assertDoesNotExist()
        compose.onNodeWithTag("home-done-$id-$due").assertDoesNotExist()
        compose.onNodeWithText("Выполнено", substring = true).assertDoesNotExist()
        assertEquals(action, runBlocking { database.occurrenceDao().getForSeries(id).single() })
        val series = runBlocking { requireNotNull(database.reminderDao().getById(id)) }
        assertEquals(time, series.dueLocal!!)
        assertEquals("daily", series.repeat)
        assertTrue(series.active)
    }

    @Test
    fun completedOnceNeedsDifferentFutureDeadlineAndKeepsFavorite() {
        val today = LocalDate.now()
        val due = ReminderDates.formatStorage(today.atTime(12, 0))
        val title = "Забрать заказ"
        val nextId = java.security.MessageDigest.getInstance("SHA-256")
            .digest("restart:$restartId".toByteArray()).take(16).joinToString("") { "%02x".format(it) }
        try {
            seed(ReminderEntity(restartId, title, due, "once", true, null, null, favorite = true))
            val planned = today.atTime(17, 30)
            seed(ReminderEntity("ui-occ-move", "Позвонить в мастерскую",
                ReminderDates.formatStorage(planned), "daily", true, null, null))
            runBlocking {
                val repository = dev.mishakov.pockethub.data.ReminderOccurrenceRepository(database)
                assertTrue(repository.complete(restartId, listOf(due), due).applied)
            }
            activity = ActivityScenario.launch(MainActivity::class.java)
            tap("home-tab-0")
            awaitTag("home-actions-ui-occ-move-$planned")
            compose.onNodeWithText(title).assertDoesNotExist()
            capture("PocketHub-Today")
            compose.onNodeWithText("Напоминания").performScrollTo().performClick()
            awaitTag("reminder-list")
            compose.onNodeWithTag("reminder-list").performScrollToNode(hasText(title))
            compose.onNodeWithText("Выключено").assertIsDisplayed()
            capture("PocketHub-List")
            compose.onNodeWithTag("reminder-menu-$restartId", useUnmergedTree = true).performClick()
            compose.onNodeWithText("Включить").performClick()
            awaitTag("reminder-title")
            compose.onNodeWithText("Назначить новый срок").assertIsDisplayed()
            compose.onNodeWithText("Сохранить").assertIsDisplayed().assertIsNotEnabled()
            compose.onNodeWithText(dev.mishakov.pockethub.data.NEW_DEADLINE_REQUIRED).assertExists()
            assertNotNull(runBlocking { reminders.dao.getById(restartId) })
            tap("setting-Дата")
            compose.onNodeWithTag("date-tomorrow").performClick()
            compose.onNodeWithText("Готово").performClick()
            compose.onNodeWithText("Сохранить").assertIsDisplayed()
            capture("PocketHub-Restart")
            compose.onNodeWithText("Сохранить").performClick()
            awaitTag("reminder-list")
            val saved = runBlocking { requireNotNull(reminders.dao.getById(nextId)) }
            assertEquals(title, saved.title)
            assertEquals(ReminderDates.formatStorage(today.plusDays(1).atTime(12, 0)), saved.dueLocal!!)
            assertTrue(saved.favorite && saved.active)
            assertNull(runBlocking { reminders.dao.getById(restartId) })
            assertTrue(runBlocking { database.occurrenceDao().getForSeries(restartId).isEmpty() })
        } finally {
            runBlocking {
                reminders.delete(restartId)
                reminders.delete(nextId)
            }
        }
    }

    @Test
    fun homePlusCreatesInTheSharedEditorAndReturnsHome() {
        val title = "UI создание с главной " + System.nanoTime()
        activity = ActivityScenario.launch(MainActivity::class.java)
        try {
            tap("home-add")
            compose.onNodeWithText("Новое напоминание").assertIsDisplayed()
            compose.onNodeWithTag("reminder-title").performTextInput(title)
            compose.onNodeWithTag("reminder-title").performImeAction()
            tap("setting-Дата")
            compose.onNodeWithTag("date-tomorrow").performClick()
            compose.onNodeWithText("Готово").performClick()
            compose.onNodeWithText("Сохранить").assertIsDisplayed().performClick()
            awaitTag("home-add")
            compose.onNodeWithTag("reminder-list").assertDoesNotExist()
            val item = runBlocking { reminders.dao.getAllForBackup().single { it.title == title } }
            assertTrue(item.active)
            assertEquals(ReminderDates.formatStorage(LocalDate.now().plusDays(1).atTime(9, 0)), item.dueLocal!!)
        } finally {
            runBlocking {
                reminders.dao.getAllForBackup().filter { it.title == title }.forEach { reminders.delete(it.id) }
            }
        }
    }

    @Test
    fun homeWeekEditsLegacyFavoriteThenSkipAndDeleteThroughList() {
        val id = "ui-home-star"
        val due = LocalDate.now().plusDays(2).atTime(12, 0)
        val time = ReminderDates.formatStorage(due)
        seed(ReminderEntity(id, "UI избранное", time, "once", true, null, null, favorite = true))
        activity = ActivityScenario.launch(MainActivity::class.java)
        showWeekDay(due.toLocalDate())
        tap("home-actions-$id-$due")
        awaitTag("home-edit")
        compose.onNodeWithTag("occurrence-snooze").assertExists()
        tap("home-edit")
        compose.onNodeWithTag("reminder-title").performTextClearance()
        compose.onNodeWithTag("reminder-title").performTextInput("UI новое название")
        compose.onNodeWithTag("reminder-title").performImeAction()
        compose.onNodeWithText("Сохранить").assertIsDisplayed().performClick()
        awaitTag("home-actions-$id-$due")
        val edited = runBlocking { database.reminderDao().getById(id)!! }
        assertEquals("UI новое название", edited.title)
        assertEquals(time, edited.dueLocal!!)
        assertTrue(edited.favorite)

        tap("home-actions-$id-$due")
        tap("occurrence-skip")
        compose.waitUntil(5_000) {
            compose.onAllNodes(hasTestTag("home-actions-$id-$due")).fetchSemanticsNodes().isEmpty()
        }
        val exception = runBlocking { database.occurrenceDao().getForSeries(id).single() }
        assertEquals(time, exception.originalSlot)
        assertEquals(OccurrenceState.SKIPPED.key, exception.state)
        assertTrue(runBlocking { database.reminderDao().getById(id)!!.favorite })
        compose.onNodeWithText("Напоминания").performScrollTo().performClick()
        tap("reminder-tab-DISABLED")
        awaitTag("reminder-menu-$id")
        compose.onNodeWithTag("reminder-menu-$id").performClick()
        compose.onNodeWithText("Удалить").performClick()
        compose.onNodeWithText("Удалить напоминание?").assertIsDisplayed()
        compose.onNodeWithText("Отмена").performClick()
        assertNotNull(runBlocking { database.reminderDao().getById(id) })
        compose.onNodeWithTag("reminder-menu-$id").performClick()
        compose.onNodeWithText("Удалить").performClick()
        compose.onNodeWithText("Удалить").performClick()
        compose.waitUntil(5_000) {
            runBlocking { database.reminderDao().getById(id) == null }
        }
        assertTrue(runBlocking { database.occurrenceDao().getForSeries(id).isEmpty() })
    }

    @Test
    fun todayDisplaysAllOpenHourlySlotsAndCompletesTheSelectedOne() {
        val id = "ui-home-slots"
        val day = LocalDate.now()
        val anchor = day.minusDays(1).atStartOfDay()
        val first = day.atStartOfDay()
        val second = first.plusHours(2)
        val third = first.plusHours(4)
        seed(ReminderEntity(id, "UI hourly open slots", ReminderDates.formatStorage(anchor),
            "hourly", true, null, null, hourInterval = 2,
            lastHandledLocal = ReminderDates.formatStorage(first)))
        activity = ActivityScenario.launch(MainActivity::class.java)
        tap("home-tab-0")
        awaitTag("home-done-$id-$first")
        awaitTag("home-done-$id-$second")
        awaitTag("home-done-$id-$third")
        compose.onNodeWithTag("home-done-$id-$anchor").assertDoesNotExist()
        tap("home-done-$id-$first")
        compose.waitUntil(5_000) {
            compose.onAllNodes(hasTestTag("home-done-$id-$first")).fetchSemanticsNodes().isEmpty()
        }
        awaitTag("home-done-$id-$second")
        awaitTag("home-done-$id-$third")
        val closed = runBlocking { database.occurrenceDao().getForSeries(id) }
        assertEquals(OccurrenceState.COMPLETED, closed.single().stateValue())
        assertEquals(ReminderDates.formatStorage(first), closed.single().originalSlot)
    }

    @Test
    fun homeMovesTheSelectedOriginalSlotEvenWhenTwoOccurrencesHaveTheSameTime() {
        val day = LocalDate.now()
        val id = "ui-home-slots"
        val first = day.minusDays(2).atStartOfDay()
        val second = day.minusDays(1).atStartOfDay()
        val anchor = ReminderDates.formatStorage(first)
        val effective = ReminderDates.formatStorage(day.atStartOfDay())
        seed(ReminderEntity(id, "UI два срабатывания", anchor, "daily", true, null, null, lastHandledLocal = effective))
        runBlocking {
            for (slot in listOf(first, second)) {
                database.occurrenceDao().save(ReminderOccurrenceEntity(
                    id = ReminderOccurrenceIdentity.id(id, slot), seriesId = id,
                    originalSlot = ReminderDates.formatStorage(slot), state = OccurrenceState.MOVED.key,
                    effectiveLocal = effective, deliveredLocal = effective
                ))
            }
        }
        activity = ActivityScenario.launch(MainActivity::class.java)
        tap("home-tab-0")
        awaitTag("home-done-$id-$first")
        awaitTag("home-done-$id-$second")
        compose.onNodeWithTag("home-snooze-$id-$second").assertDoesNotExist()
        compose.onNodeWithTag("home-actions-$id-$second").performScrollTo()
        capture("today-coincidence")
        tap("home-actions-$id-$second")
        awaitTag("occurrence-move")
        if (java.time.LocalDateTime.now().plusMinutes(31).toLocalDate() == day) {
            awaitTag("occurrence-snooze")
        }
        compose.onNodeWithTag("home-favorite").assertDoesNotExist()
        compose.onNodeWithTag("home-disable").assertExists()
        compose.onNodeWithTag("occurrence-day").assertExists()
        capture("today-coincidence-menu")
        tap("occurrence-details")
        compose.onNodeWithText("Сведения о напоминании").assertIsDisplayed()
        compose.onNodeWithText("Исходное: " + ReminderDates.formatDisplay(ReminderDates.formatStorage(second)))
            .assertIsDisplayed()
        compose.onNodeWithText("Текущее: " + ReminderDates.formatDisplay(effective)).assertIsDisplayed()
        compose.onNodeWithText("Назад").performClick()
        tap("occurrence-move")
        compose.onNodeWithTag("date-tomorrow").performClick()
        setMoveTime(0, 0)
        compose.onNodeWithTag("move-save").assertIsEnabled().performClick()
        awaitTag("move-confirm")
        compose.onNodeWithTag("move-confirm").performClick()
        val target = ReminderDates.formatStorage(day.plusDays(1).atStartOfDay())
        compose.waitUntil(5_000) {
            !ReminderRepository.mutationLock.isLocked &&
                compose.onAllNodes(hasTestTag("move-save")).fetchSemanticsNodes().isEmpty() &&
                runBlocking { database.occurrenceDao().getById(ReminderOccurrenceIdentity.id(id, second))?.effectiveLocal == target }
        }
        val stored = runBlocking { database.occurrenceDao().getForSeries(id) }
        assertEquals(2, stored.size)
        assertEquals(effective, stored.first().effectiveLocal)
        assertEquals(ReminderDates.formatStorage(second), stored.last().originalSlot)
        assertEquals(target, stored.last().effectiveLocal)
        assertEquals(anchor, runBlocking { database.reminderDao().getById(id)?.dueLocal })
    }

    private fun awaitTag(tag: String) {
        compose.waitUntil(5_000) { compose.onAllNodes(hasTestTag(tag)).fetchSemanticsNodes().isNotEmpty() }
    }

    private var landscapeNavProbe = 0

    private fun tap(tag: String) {
        awaitTag(tag)
        val target = compose.onNodeWithTag(tag).performScrollTo().assertIsDisplayed()
        val isHomeNavigation = tag in setOf("week-next", "week-previous", "week-current") ||
            tag.startsWith("home-actions-") || tag.startsWith("home-more-") ||
            tag.startsWith("home-done-") || tag.startsWith("week-add-") || tag.startsWith("week-toggle-")
        if (!isHomeNavigation || compose.onAllNodes(hasTestTag("home-pinned-tabs")).fetchSemanticsNodes().isEmpty()) {
            target.performClick()
            return
        }
        // ScrollTo brings a Compose node into the viewport but knows nothing
        // about the new, intentionally overlapping pinned Today/Week header.
        // Never inject a tap into a hidden part of an underlying action. Verify
        // its physical geometry; if needed, reveal it using an ordinary swipe.
        val pinned = compose.onNodeWithTag("home-pinned-tabs")
        val scroll = compose.onNodeWithTag("home-scroll")
        val landscape = InstrumentationRegistry.getArguments().getString("weekLandscape") == "true"
        val isDateNav = tag in setOf("week-next", "week-previous", "week-current")
        val probe = if (landscape && isDateNav) ++landscapeNavProbe else 0
        fun geometry(): Pair<Float, Float> =
            target.fetchSemanticsNode().boundsInRoot.top to pinned.fetchSemanticsNode().boundsInRoot.bottom
        fun record(stage: String, swipes: Int) {
            if (probe == 0) return
            val (top, bottom) = geometry()
            val directory = requireNotNull(context.getExternalFilesDir(
                InstrumentationRegistry.getArguments().getString("screenshotDirectory") ?: "screenshots"))
            File(directory, "week-navigation-bounds.txt").appendText(
                "$probe $tag $stage: actionTop=$top pinnedBottom=$bottom swipes=$swipes\n")
            android.os.SystemClock.sleep(250)
            capture("week-navigation-$probe-$stage")
        }
        record("before", 0)
        var swipes = 0
        while (geometry().let { (top, bottom) -> top < bottom - 1f } && swipes < 5) {
            scroll.performTouchInput { swipeDown() }
            compose.waitForIdle()
            target.performScrollTo().assertIsDisplayed()
            swipes++
        }
        record("visible", swipes)
        val (top, bottom) = geometry()
        assertTrue("Action $tag must be fully visible below pinned tabs: top=$top bottom=$bottom", top >= bottom - 1f)
        target.performTouchInput { click(center) }
    }

    @Test
    fun deliveryDiagnosticsOpenAndSwitchViewsWithoutRunningATest() {
        activity = ActivityScenario.launch(MainActivity::class.java)
        compose.onNodeWithContentDescription("Настройки").performClick()
        tap("settings-reminders")
        tap("settings-notification-diagnostics")
        awaitTag("delivery-summary")
        compose.onNodeWithText("Личные списки").assertIsDisplayed()
        compose.onNodeWithTag("delivery-toggle").performClick()
        awaitTag("delivery-clear")
        compose.onNodeWithTag("delivery-clear").performClick()
        compose.onNodeWithText("Отмена").performClick()
        compose.onNodeWithTag("delivery-toggle").performClick()
        awaitTag("delivery-summary")
        compose.onNodeWithTag("delivery-summary").performScrollToNode(hasTestTag("delivery-test"))
        compose.onNodeWithTag("delivery-test").assertIsDisplayed()
    }

    @Test
    fun settingsEditAndRestoreSnoozeIntervals() {
        activity = ActivityScenario.launch(MainActivity::class.java)
        compose.onNodeWithContentDescription("Настройки").performClick()
        compose.onNodeWithTag("settings-reminders").performScrollTo().performClick()
        compose.onNodeWithTag("settings-notification-diagnostics").performScrollTo().assertIsDisplayed()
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
    fun singleMoveFormValidatesTimeAndCancelsWithoutEditing() {
        val compact = InstrumentationRegistry.getArguments().getString("moveCompact") == "true"
        val suffix = if (compact) "-320" else ""
        val id = "ui-occ-move"
        val due = LocalDate.now().atStartOfDay()
        val stamp = ReminderDates.formatStorage(due)
        seed(ReminderEntity(id, "Позвонить в мастерскую", stamp, "daily", true, null, null,
            lastHandledLocal = stamp))
        val original = runBlocking { database.reminderDao().getById(id) }
        val occurrenceId = ReminderOccurrenceIdentity.id(id, due)
        fun pending() = runBlocking { database.syncDao().pending(1000).filter { it.recordId == occurrenceId } }
        val before = pending()
        activity = ActivityScenario.launch(MainActivity::class.java)
        tap("home-tab-0")
        tap("home-actions-$id-$due")
        awaitTag("occurrence-move")
        compose.onNodeWithTag("occurrence-move-day").assertDoesNotExist()
        compose.onNodeWithText("Перенести…").performScrollTo().assertIsDisplayed()
        capture("move-menu$suffix")
        tap("occurrence-move")
        awaitTag("move-save")
        compose.onNodeWithTag("date-today").assertIsSelected()
        compose.onNodeWithTag("date-calendar").assertIsDisplayed()
        // The new overdue default is today at a future time. Explicitly
        // choose the old midnight to verify the existing rejection path.
        setMoveTime(0, 0)
        compose.onNodeWithTag("hour-wheel-item-0").assertIsSelected()
        compose.onNodeWithTag("minute-wheel-item-0").assertIsSelected()
        compose.onNodeWithTag("move-save").assertIsNotEnabled()
        compose.onNodeWithTag("move-error").assertExists()
        capture("move-dialog$suffix")
        if (android.os.Build.VERSION.SDK_INT >= 29) {
            tap("date-calendar")
            compose.waitForIdle()
            val other = due.toLocalDate().plusDays(8)
            activity.onActivity {
                fun findPicker(view: android.view.View): android.widget.DatePicker? {
                    if (view is android.widget.DatePicker) return view
                    if (view is android.view.ViewGroup) {
                        for (index in 0 until view.childCount) findPicker(view.getChildAt(index))?.let { return it }
                    }
                    return null
                }
                val picker = android.view.inspector.WindowInspector.getGlobalWindowViews()
                    .mapNotNull { findPicker(it) }.single()
                picker.updateDate(other.year, other.monthValue - 1, other.dayOfMonth)
                requireNotNull(picker.rootView.findViewById<android.view.View>(android.R.id.button1)).performClick()
            }
            val dateFormat = java.time.format.DateTimeFormatter.ofPattern("d MMMM yyyy", java.util.Locale.forLanguageTag("ru-RU"))
            compose.onNodeWithTag("picked-date").assertTextEquals(other.format(dateFormat))
            compose.onNodeWithTag("move-save").assertIsEnabled()
            tap("date-today")
            compose.onNodeWithTag("move-save").assertIsNotEnabled()
        }
        tap("time-manual-toggle")
        capture("move-manual$suffix")
        val hour = compose.onNodeWithTag("manual-hour")
        hour.performTextClearance()
        hour.performTextInput("24")
        compose.onNodeWithTag("move-save").assertIsNotEnabled()
        hour.performTextClearance()
        hour.performTextInput("15")
        val minute = compose.onNodeWithTag("manual-minute")
        minute.performTextClearance()
        minute.performTextInput("60")
        compose.onNodeWithTag("move-save").assertIsNotEnabled()
        minute.performTextClearance()
        minute.performTextInput("20")
        // Numeric fields use ImeAction.Default. Return via the real form control.
        compose.onNodeWithTag("time-manual-toggle").assertIsEnabled().performClick()
        compose.onNodeWithTag("hour-wheel-item-15").assertIsSelected()
        compose.onNodeWithTag("minute-wheel-item-20").assertIsSelected()
        tap("date-tomorrow")
        compose.onNodeWithTag("date-tomorrow").assertIsSelected()
        compose.onNodeWithTag("move-save").assertIsEnabled()
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            val ime = android.view.WindowInsets.Type.ime()
            activity.onActivity {
                android.view.inspector.WindowInspector.getGlobalWindowViews()
                    .filter { root -> root.hasWindowFocus() }
                    .forEach { root -> root.windowInsetsController?.hide(ime) }
            }
            compose.waitUntil(10_000) {
                var hidden = false
                activity.onActivity {
                    hidden = android.view.inspector.WindowInspector.getGlobalWindowViews()
                        .none { root -> root.rootWindowInsets?.isVisible(ime) == true }
                }
                hidden
            }
        }
        compose.onNodeWithTag("move-save").assertIsDisplayed()
        capture("move-ready$suffix")
        compose.onNodeWithText("Отмена").performClick()
        compose.onNodeWithTag("move-save").assertDoesNotExist()
        assertEquals(original, runBlocking { database.reminderDao().getById(id) })
        assertTrue(runBlocking { database.occurrenceDao().getForSeries(id).isEmpty() })
        assertEquals(before, pending())
    }

    @Test
    fun moveActionFromTodayKeepsTheSeriesSchedule() {
        val due = LocalDate.now().atTime(12, 0)
        seed(
            ReminderEntity(
                "ui-occ-move", "UI перенос", ReminderDates.formatStorage(due),
                "daily", true, null, null
            )
        )
        activity = ActivityScenario.launch(MainActivity::class.java)
        tap("home-tab-0")
        tap("home-actions-ui-occ-move-$due")
        compose.waitUntil(5_000) {
            compose.onAllNodes(hasTestTag("occurrence-move")).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag("occurrence-move").performClick()
        compose.onNodeWithTag("date-tomorrow").performClick()
        setMoveTime(12, 0)
        compose.onNodeWithTag("move-save").assertIsEnabled().performClick()
        awaitTag("move-confirm")
        compose.onNodeWithTag("move-confirm").performClick()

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
                "once", true, null, null, favorite = true
            )
        )
        activity = ActivityScenario.launch(MainActivity::class.java)
        showWeekDay(due.toLocalDate())
        tap("home-actions-ui-occ-skip-$due")
        compose.waitUntil(5_000) {
            compose.onAllNodes(hasTestTag("occurrence-skip")).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag("occurrence-snooze").assertExists()
        compose.onNodeWithTag("occurrence-move").assertExists()
        compose.onNodeWithTag("occurrence-skip").performClick()

        compose.waitUntil(5_000) {
            runBlocking { database.occurrenceDao().getForSeries("ui-occ-skip").isNotEmpty() }
        }
        val stored = runBlocking { database.occurrenceDao().getForSeries("ui-occ-skip").single() }
        assertEquals(OccurrenceState.SKIPPED.key, stored.state)
        assertFalse(runBlocking { database.reminderDao().getById("ui-occ-skip")!!.active })
    }

    @Test
    fun listSearchAndFiltersCombineAndMenuKeepsDisabledSeriesAccessible() {
        val due = ReminderDates.formatStorage(LocalDate.now().plusDays(2).atTime(12, 0))
        val enabled = ReminderEntity("ui-occ-move", "Утренний звонок", due, "daily", true, null, null)
        val disabled = ReminderEntity("ui-occ-skip", "Вечерний звонок", due, "once", false, null, null, favorite = true)
        seed(enabled)
        seed(disabled)
        openReminders(enabled.title)
        fun tab(name: String) = compose.onNodeWithTag("reminder-tab-$name").performClick()
        compose.onNodeWithText("Все 2").assertIsDisplayed()
        compose.onNodeWithTag("reminder-disabled-group").performClick()
        compose.onNodeWithText(disabled.title).assertDoesNotExist()
        compose.onNodeWithContentDescription("Поиск").performClick()
        val search = compose.onNodeWithTag("reminder-search")
        search.performTextInput("ЗВОН")
        search.performImeAction()
        compose.onNodeWithText(enabled.title).assertIsDisplayed()
        compose.onNodeWithText(disabled.title).assertIsDisplayed()
        compose.onNodeWithTag("reminder-tab-FAVORITES").assertDoesNotExist()
        tab("DISABLED")
        compose.onNodeWithText(disabled.title).assertIsDisplayed().performClick()
        compose.onNodeWithTag("reminder-title").assertIsDisplayed()
        compose.onNodeWithContentDescription("Назад").performClick()
        search.assertIsDisplayed()
        compose.onNodeWithText(enabled.title).assertDoesNotExist()
        search.performTextClearance()
        search.performTextInput("утрен")
        search.performImeAction()
        compose.onNodeWithText("Ничего не найдено").assertIsDisplayed()
        compose.onNodeWithText("Все 2").assertIsDisplayed()
        compose.onNodeWithContentDescription("Очистить поиск").performClick()
        compose.onNodeWithText(disabled.title).assertIsDisplayed()
        compose.onNodeWithContentDescription("Закрыть поиск").performClick()
        search.assertDoesNotExist()
        compose.onNodeWithTag("reminder-menu-${disabled.id}", useUnmergedTree = true).performClick()
        compose.onNodeWithText("Редактировать").assertIsDisplayed()
        compose.onNodeWithText("Удалить").assertIsDisplayed()
        compose.onNodeWithText("Срабатывание…").assertDoesNotExist()
        compose.onNodeWithText("Сведения о напоминании").assertDoesNotExist()
        compose.onNodeWithText("Включить").performClick()
        compose.waitUntil(10_000) { compose.onAllNodes(hasText("Нет выключенных напоминаний")).fetchSemanticsNodes().isNotEmpty() }
        tab("ALL")
        compose.onNodeWithText(enabled.title).assertIsDisplayed()
        compose.onNodeWithText(disabled.title).assertIsDisplayed().performTouchInput { longClick() }
        compose.onNodeWithText("Выключить").performClick()
        compose.waitUntil(10_000) { compose.onAllNodes(hasText("Выключенные 1")).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText(disabled.title).assertDoesNotExist()
        assertTrue(runBlocking { database.reminderDao().getById(disabled.id)!!.favorite })
        tab("DISABLED")
        compose.onNodeWithContentDescription("Поиск").performClick()
        search.performTextInput("звон")
        search.performImeAction()
        compose.onNodeWithContentDescription("Закрыть поиск").performClick()
        compose.onNodeWithContentDescription("Назад").performClick()
        compose.onNodeWithText("Напоминания").performScrollTo().performClick()
        compose.onNodeWithTag("reminder-tab-DISABLED").assertIsSelected()
        search.assertDoesNotExist()
        tab("ALL")
        compose.onNodeWithText(disabled.title).assertDoesNotExist()
        compose.onNodeWithTag("reminder-disabled-group").performClick()
        compose.onNodeWithText(disabled.title).assertIsDisplayed()
    }

    @Test
    fun listKeepsOpenMenuWhenTheSameReminderChangesWhileVisible() {
        val due = ReminderDates.formatStorage(LocalDate.now().plusDays(2).atTime(12, 0))
        val item = ReminderEntity("ui-occ-move", "Открытое меню", due, "daily", true, null, null)
        seed(item)
        openReminders(item.title)
        compose.onNodeWithTag("reminder-menu-${item.id}").performClick()
        compose.onNodeWithText("Выключить").assertIsDisplayed()
        runBlocking { reminders.setActive(item.id, false) }
        compose.waitUntil(10_000) { compose.onAllNodes(hasText("Включить")).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Редактировать").performClick()
        compose.onNodeWithTag("reminder-title").assertIsDisplayed()
        runBlocking { reminders.setFavorite(item.id, true) }
        compose.onNodeWithTag("reminder-title").assertIsDisplayed()
        compose.onNodeWithContentDescription("Назад").performClick()
        compose.onNodeWithTag("reminder-tab-FAVORITES").assertDoesNotExist()
        compose.onNodeWithTag("favorite-${item.id}").assertDoesNotExist()
        assertTrue(runBlocking { database.reminderDao().getById(item.id)!!.favorite })
    }

    private fun showWeekDay(day: LocalDate) {
        tap("home-tab-1")
        val current = dev.mishakov.pockethub.ui.home.weekMonday(LocalDate.now())
        val target = dev.mishakov.pockethub.ui.home.weekMonday(day)
        repeat(java.time.temporal.ChronoUnit.WEEKS.between(current, target).toInt()) { tap("week-next") }
        awaitTag("week-day-$day")
    }

    private fun setMoveTime(hour: Int, minute: Int) {
        tap("time-manual-toggle")
        val hours = compose.onNodeWithTag("manual-hour")
        hours.performTextClearance()
        hours.performTextInput(hour.toString())
        val minutes = compose.onNodeWithTag("manual-minute")
        minutes.performTextClearance()
        minutes.performTextInput(minute.toString().padStart(2, '0'))
        tap("time-manual-toggle")
    }

    @Test
    fun weekInlineNavigationAndMainSectionShareFutureOccurrenceAndCreationDay() {
        val args = InstrumentationRegistry.getArguments()
        val landscape = args.getString("weekLandscape") == "true"
        val suffix = when {
            landscape -> "-landscape"
            args.getString("weekCompact") == "true" -> "-320"
            else -> ""
        }
        val id = "ui-home-star"
        val due = LocalDate.now().plusDays(8).atTime(12, 0)
        val stamp = ReminderDates.formatStorage(due)
        seed(ReminderEntity(id, "Дело следующей недели", stamp, "once", true, null, null, favorite = true))
        // Legacy favorites selection never selects Week.
        homePrefs.edit().putBoolean("stars", true).remove("agenda_view").commit()
        context.getSharedPreferences("reminder_list_ui", Context.MODE_PRIVATE).edit().putString("tab", "FAVORITES").commit()
        val before = runBlocking { database.syncDao().pending(1000) }
        activity = ActivityScenario.launch(MainActivity::class.java)
        if (landscape) activity.onActivity { host ->
            assertTrue(host.resources.configuration.screenWidthDp > host.resources.configuration.screenHeightDp)
        }
        awaitTag("home-tab-0")
        compose.onNodeWithTag("home-tab-0").assertIsSelected()
        tap("home-tab-1")
        compose.onNodeWithTag("week-previous").assertIsNotEnabled()
        val current = dev.mishakov.pockethub.ui.home.weekMonday(LocalDate.now())
        val currentSunday = current.plusDays(6)
        val range = compose.onNodeWithTag("week-range").performScrollTo().assertIsDisplayed().fetchSemanticsNode()
        val layouts = mutableListOf<TextLayoutResult>()
        compose.runOnIdle { assertTrue(range.config[SemanticsActions.GetTextLayoutResult].action!!.invoke(layouts)) }
        assertEquals(1, layouts.single().lineCount)
        assertFalse(layouts.single().hasVisualOverflow)
        capture("week-home-current-top$suffix")
        compose.onNodeWithTag("week-day-$currentSunday").performScrollTo()
        capture("week-home-current$suffix")
        tap("week-next")
        if (dev.mishakov.pockethub.ui.home.weekMonday(due.toLocalDate()) > current.plusWeeks(1)) tap("week-next")
        tap("home-actions-$id-$due")
        compose.onNodeWithTag("home-favorite").assertDoesNotExist()
        tap("occurrence-move")
        val formatter = java.time.format.DateTimeFormatter.ofPattern("d MMMM yyyy", java.util.Locale.forLanguageTag("ru-RU"))
        compose.onNodeWithTag("picked-date").assertTextEquals(due.toLocalDate().format(formatter))
        // Check both the state before accessibility scrolling and after it.
        // Screenshots remain available even when an assertion fails.
        fun selectedWheel(tag: String): List<Int> {
            val props = androidx.compose.ui.semantics.SemanticsProperties
            return compose.onAllNodes(androidx.compose.ui.test.SemanticsMatcher("selected $tag value") { node ->
                props.TestTag in node.config && node.config[props.TestTag].startsWith("$tag-item-") &&
                    props.Selected in node.config && node.config[props.Selected]
            }).fetchSemanticsNodes().map { it.config[props.TestTag].removePrefix("$tag-item-").toInt() }
        }
        capture("week-move-before-scroll$suffix")
        val beforeHour = selectedWheel("hour-wheel")
        val beforeMinute = selectedWheel("minute-wheel")
        compose.onNodeWithTag("hour-wheel").performScrollTo().assertIsDisplayed()
        val afterHour = selectedWheel("hour-wheel")
        val afterMinute = selectedWheel("minute-wheel")
        capture("week-future-move$suffix")
        val wheelState = "before=$beforeHour:$beforeMinute, after=$afterHour:$afterMinute"
        assertEquals(wheelState, listOf(12), beforeHour)
        assertEquals(wheelState, listOf(0), beforeMinute)
        assertEquals(wheelState, listOf(12), afterHour)
        assertEquals(wheelState, listOf(0), afterMinute)
        compose.onNodeWithTag("hour-wheel-item-12").assertIsSelected().assertIsDisplayed()
        compose.onNodeWithTag("minute-wheel-item-0").assertIsSelected().assertIsDisplayed()
        // Future initial date/time must survive switching to manual entry and back.
        tap("time-manual-toggle")
        val manualHour = compose.onNodeWithTag("manual-hour").fetchSemanticsNode()
            .config[androidx.compose.ui.semantics.SemanticsProperties.EditableText].text
        val manualMinute = compose.onNodeWithTag("manual-minute").fetchSemanticsNode()
            .config[androidx.compose.ui.semantics.SemanticsProperties.EditableText].text
        assertEquals("12", manualHour)
        assertEquals("00", manualMinute)
        tap("time-manual-toggle")
        compose.onNodeWithTag("hour-wheel").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("hour-wheel-item-12").assertIsSelected().assertIsDisplayed()
        compose.onNodeWithTag("minute-wheel-item-0").assertIsSelected().assertIsDisplayed()
        compose.onNodeWithText("Отмена").performClick()
        tap("week-add-${due.toLocalDate()}")
        // Wait for the actual visible editor after the navigation animation;
        // the following assertions still require its title and selected day.
        compose.waitUntil(5_000) {
            compose.onNodeWithText("Новое напоминание").isDisplayed()
        }
        compose.onNodeWithText("Новое напоминание").assertIsDisplayed()
        capture("week-day-create$suffix")
        tap("setting-Время")
        compose.onNodeWithTag("hour-wheel-item-9").assertIsSelected()
        compose.onNodeWithText("Отмена").performClick()
        compose.onNodeWithContentDescription("Назад").performClick()
        awaitTag("week-current")
        tap("week-current")
        compose.onNodeWithTag("week-previous").assertIsNotEnabled()
        compose.onNodeWithText("Напоминания").performScrollTo().performClick()
        awaitTag("reminder-tab-ALL")
        compose.onNodeWithTag("reminder-tab-ALL").assertIsSelected()
        compose.onNodeWithTag("reminder-tab-FAVORITES").assertDoesNotExist()
        awaitTag("reminder-mode-1")
        compose.onNodeWithTag("reminder-mode-1").assertIsDisplayed().performClick()
        tap("week-next")
        if (dev.mishakov.pockethub.ui.home.weekMonday(due.toLocalDate()) > current.plusWeeks(1)) tap("week-next")
        awaitTag("home-actions-$id-$due")
        capture("week-reminders$suffix")
        assertEquals(before, runBlocking { database.syncDao().pending(1000) })
        assertTrue(runBlocking { database.occurrenceDao().getForSeries(id).isEmpty() })
        assertTrue(runBlocking { database.reminderDao().getById(id)!!.favorite })

        // Now actually move the same future occurrence from the main Week.
        // A user tap changes the selected wheel item, not the series schedule.
        tap("home-actions-$id-$due")
        tap("occurrence-move")
        compose.onNodeWithTag("hour-wheel").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("hour-wheel-item-12").assertIsSelected().assertIsDisplayed()
        // On the short landscape viewport, reveal the bottom of the wheel
        // by scrolling the outer form; then use real keyboard and touch input.
        if (landscape) {
            compose.onNodeWithTag("time-manual-toggle").performScrollTo().assertIsDisplayed()
            val wheel = compose.onNodeWithTag("hour-wheel")
            wheel.performSemanticsAction(SemanticsActions.RequestFocus)
            wheel.performKeyInput { keyDown(Key.DirectionDown); keyUp(Key.DirectionDown) }
            compose.onNodeWithTag("hour-wheel-item-13").assertIsSelected()
            wheel.performKeyInput { keyDown(Key.DirectionUp); keyUp(Key.DirectionUp) }
            compose.onNodeWithTag("hour-wheel-item-12").assertIsSelected()
            compose.onNodeWithTag("time-manual-toggle").performScrollTo().assertIsDisplayed()
        }
        compose.onNodeWithTag("hour-wheel-item-13").assertIsDisplayed().performClick()
        compose.onNodeWithTag("hour-wheel-item-13").assertIsSelected()
        compose.onNodeWithTag("minute-wheel-item-1").assertIsDisplayed().performClick()
        compose.onNodeWithTag("minute-wheel-item-1").assertIsSelected()
        compose.onNodeWithTag("move-save").assertIsEnabled().performClick()
        compose.waitUntil(5_000) { runBlocking { database.occurrenceDao().getForSeries(id).isNotEmpty() } }
        val moved = runBlocking { database.occurrenceDao().getForSeries(id).single() }
        assertEquals(OccurrenceState.MOVED.key, moved.state)
        assertEquals(due, moved.originalDateTime())
        assertEquals(due.withHour(13).withMinute(1), moved.effectiveDateTime())
        assertEquals(ReminderOccurrenceIdentity.id(id, due), moved.id)
        assertEquals(stamp, runBlocking { database.reminderDao().getById(id)!!.dueLocal!! })
        assertTrue(runBlocking { database.reminderDao().getById(id)!!.favorite })
    }

    @Test
    fun weekDayGroupsRetainExpansionThroughAddMoveRefreshAndBothSurfaces() {
        val suffix = if (InstrumentationRegistry.getArguments().getString("groupCompact") == "true") "-320" else ""
        val day = dev.mishakov.pockethub.ui.home.weekMonday(LocalDate.now()).plusWeeks(1).plusDays(1)
        val other = day.plusDays(1)
        val empty = other.plusDays(2)
        val first = day.atTime(10, 0)
        val movedSlot = other.atTime(12, 0)
        val fixture = listOf(ReminderEntity("ui-week-group-first", "Первое дело", ReminderDates.formatStorage(first), "once", true, null, null),
            ReminderEntity("ui-week-group-move", "Перенести дело", ReminderDates.formatStorage(movedSlot), "once", true, null, null)) +
            (0..11).map { i -> ReminderEntity("ui-week-group-heavy-$i", "Дело ${i + 1}",
                ReminderDates.formatStorage(other.atTime(13, i)), "once", true, null, null) }
        val addedTitle = "Добавлено в свёрнутый день · UI"
        fun count(date: LocalDate, n: Int) {
            compose.waitUntil(5_000) {
                compose.onAllNodes(hasTestTag("week-count-$date") and hasText(if (n == 0) "Нет дел" else n.toString()),
                    useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
            }
        }
        fun state(date: LocalDate, expanded: Boolean) {
            awaitTag("week-toggle-$date")
            val node = compose.onNodeWithTag("week-toggle-$date").fetchSemanticsNode()
            assertEquals(if (expanded) "Развёрнуто" else "Свёрнуто",
                node.config[androidx.compose.ui.semantics.SemanticsProperties.StateDescription])
            compose.onNodeWithTag("week-arrow-$date", useUnmergedTree = true).assertExists()
        }
        fun noArrow(date: LocalDate) {
            count(date, 0)
            compose.onNodeWithTag("week-toggle-$date").assertDoesNotExist()
            compose.onNodeWithTag("week-arrow-$date", useUnmergedTree = true).assertDoesNotExist()
            compose.onNodeWithTag("week-add-$date").assertExists()
        }
        val firstTag = "home-actions-${fixture.first().id}-$first"
        val moveTag = "home-actions-${fixture[1].id}-$movedSlot"
        try {
            runBlocking { fixture.forEach { reminders.save(it) } }
            activity = ActivityScenario.launch(MainActivity::class.java)
            showWeekDay(day)
            state(day, true); state(other, true); count(day, 1); count(other, 13); noArrow(empty)
            compose.onNodeWithTag(firstTag).assertExists()
            compose.onNodeWithTag("week-day-$day").performScrollTo().assertIsDisplayed()
            capture("week-groups-home-expanded$suffix")
            tap("week-toggle-$day")
            state(day, false); count(day, 1); state(other, true)
            compose.onNodeWithTag(firstTag).assertDoesNotExist()
            compose.onNodeWithTag("week-add-$day").assertExists()
            capture("week-groups-home-collapsed$suffix")
            // The sibling plus opens the actual editor and must not toggle.
            tap("week-add-$day")
            compose.onNodeWithText("Новое напоминание").assertIsDisplayed()
            compose.onNodeWithTag("reminder-title").performTextInput(addedTitle)
            compose.onNodeWithTag("reminder-title").performImeAction()
            compose.onNodeWithText("Сохранить").assertIsDisplayed().performClick()
            count(day, 2); state(day, false)
            val added = runBlocking { database.reminderDao().getAllForBackup().single { it.title == addedTitle } }
            assertEquals(ReminderDates.formatStorage(day.atTime(9, 0)), added.dueLocal!!)
            compose.onNodeWithTag("home-actions-${added.id}-${day.atTime(9, 0)}").assertDoesNotExist()
            // Transfer an occurrence from expanded day to the collapsed day
            // through the real shared move dialog, without altering original slot.
            tap(moveTag); tap("occurrence-move"); tap("date-calendar")
            compose.waitForIdle()
            activity.onActivity {
                fun findPicker(view: android.view.View): android.widget.DatePicker? {
                    if (view is android.widget.DatePicker) return view
                    if (view is android.view.ViewGroup) for (index in 0 until view.childCount)
                        findPicker(view.getChildAt(index))?.let { return it }
                    return null
                }
                val picker = android.view.inspector.WindowInspector.getGlobalWindowViews().mapNotNull { findPicker(it) }.single()
                picker.updateDate(day.year, day.monthValue - 1, day.dayOfMonth)
                requireNotNull(picker.rootView.findViewById<android.view.View>(android.R.id.button1)).performClick()
            }
            compose.onNodeWithTag("move-save").assertIsEnabled().performClick()
            count(day, 3); count(other, 12); state(day, false); state(other, true)
            compose.onNodeWithTag(moveTag).assertDoesNotExist()
            val moved = runBlocking { database.occurrenceDao().getForSeries(fixture[1].id).single() }
            assertEquals(day.atTime(12, 0), moved.effectiveDateTime())
            assertEquals(movedSlot, moved.originalDateTime())
            assertEquals(ReminderDates.formatStorage(movedSlot), runBlocking { database.reminderDao().getById(fixture[1].id)!!.dueLocal!! })
            tap("week-toggle-$day"); state(day, true); compose.onNodeWithTag(moveTag).assertExists()
            tap("week-toggle-$day"); state(day, false)
            // External Room emission is the same observed refresh used after
            // a sync apply. No real cloud account is touched in this test.
            runBlocking { database.reminderDao().save(fixture.first().copy(title = "Обновлённое дело")) }
            count(day, 3); state(day, false)
            tap("home-tab-0"); tap("home-tab-1"); state(day, false)
            activity.recreate(); state(day, false)
            // Main reminders uses the same component and local presentation state.
            compose.onNodeWithText("Напоминания").performScrollTo().performClick()
            awaitTag("reminder-mode-1")
            compose.onNodeWithTag("reminder-mode-1").assertIsDisplayed().performClick()
            tap("week-next"); count(day, 3); state(day, true); state(other, true); noArrow(empty)
            compose.onNodeWithTag("week-day-$day").performScrollTo().assertIsDisplayed()
            capture("week-groups-list-expanded$suffix")
            tap("week-toggle-$day"); state(day, false); count(day, 3)
            compose.onNodeWithTag(moveTag).assertDoesNotExist()
            capture("week-groups-list-collapsed$suffix")
            val last = fixture.last()
            compose.onNodeWithTag("home-actions-${last.id}-${other.atTime(13, 11)}").performScrollTo().assertIsDisplayed()
            val range = compose.onNodeWithTag("reminder-week").fetchSemanticsNode()
                .config[androidx.compose.ui.semantics.SemanticsProperties.VerticalScrollAxisRange]
            val scroll = compose.runOnIdle { range.value() }
            assertTrue(scroll > 0f)
            runBlocking { database.reminderDao().save(fixture.first().copy(title = "Повторная загрузка")) }
            compose.waitForIdle()
            state(day, false)
            val after = compose.runOnIdle { range.value() }
            assertEquals(scroll, after, 1f)
            tap("week-toggle-$day"); state(day, true); count(day, 3)
            compose.onNodeWithTag(firstTag).assertExists()
            compose.onNodeWithText("Повторная загрузка").assertExists()
            compose.onNodeWithTag(moveTag).assertExists()
        } finally {
            if (::activity.isInitialized) activity.close()
            runBlocking {
                fixture.forEach { reminders.delete(it.id) }
                database.reminderDao().getAllForBackup().filter { it.title == addedTitle }.forEach { reminders.delete(it.id) }
            }
        }
    }

    @Test
    fun realWeekDisplaysAndScrollsOneHundredDistinctRowsWithoutMutation() {
        val due = LocalDate.now().plusDays(2).atTime(11, 0)
        val stamp = ReminderDates.formatStorage(due)
        val fixture = (0 until 100).map { i ->
            ReminderEntity("ui-week-stress-${i.toString().padStart(3, '0')}", "Дело ${i + 1}",
                stamp, "once", true, null, null)
        }
        try {
            runBlocking { fixture.forEach { database.reminderDao().save(it) } }
            val before = runBlocking { database.syncDao().pending(1000) }
            activity = ActivityScenario.launch(MainActivity::class.java)
            showWeekDay(due.toLocalDate())
            // All identities are composed in the same scrollable Home page.
            fixture.forEach { compose.onNodeWithTag("home-actions-${it.id}-$due").assertExists() }
            compose.onNodeWithTag("home-actions-${fixture.last().id}-$due").performScrollTo().assertIsDisplayed()
            capture("week-stress-home-last")
            compose.onNodeWithText("Напоминания").performScrollTo().performClick()
            awaitTag("reminder-mode-1")
        compose.onNodeWithTag("reminder-mode-1").assertIsDisplayed().performClick()
            if (dev.mishakov.pockethub.ui.home.weekMonday(due.toLocalDate()) >
                dev.mishakov.pockethub.ui.home.weekMonday(LocalDate.now())) tap("week-next")
            fixture.forEach { compose.onNodeWithTag("home-actions-${it.id}-$due").assertExists() }
            compose.onNodeWithTag("home-actions-${fixture.last().id}-$due").performScrollTo().assertIsDisplayed()
            capture("week-stress-list-last")
            assertEquals(before, runBlocking { database.syncDao().pending(1000) })
            assertEquals(fixture, runBlocking { database.reminderDao().getAllForBackup().filter { it.id.startsWith("ui-week-stress-") } })
            assertTrue(runBlocking { database.occurrenceDao().getAll().none { it.seriesId.startsWith("ui-week-stress-") } })
        } finally {
            if (::activity.isInitialized) activity.close()
            runBlocking { fixture.forEach { database.reminderDao().delete(it.id) } }
        }
    }


    @Test
    fun allHomeModuleTilesKeepEqualSlotsAndSettings() {
        val modules = listOf(dev.mishakov.pockethub.modules.PocketHubModule.TIMERS,
            dev.mishakov.pockethub.modules.PocketHubModule.WORKOUT,
            dev.mishakov.pockethub.modules.PocketHubModule.WALLET,
            dev.mishakov.pockethub.modules.PocketHubModule.SHOPPING)
        val prefs = context.getSharedPreferences("pockethub-modules", Context.MODE_PRIVATE)
        val original = modules.associateWith { prefs.all["enabled-${it.id}"] as? Boolean }
        val args = InstrumentationRegistry.getArguments()
        // An explicit "auto" profile tests the chosen fallback without requiring a
        // particular grid at the true font-size boundary. Never send an empty adb argument.
        val expectedVariant = args.getString("homeVariant")?.takeIf { it == "a" || it == "b" } ?: ""
        val tags = listOf("home-reminder-tile", "home-timer-tile")
        fun moduleTag(id: String) = "home-module-$id"
        fun homeTiles() = compose.waitUntil(10_000) {
            compose.onAllNodes(hasTestTag("home-reminder-tile")).fetchSemanticsNodes().size == 1
        }
        fun back() {
            compose.onNodeWithContentDescription("Назад").performClick()
        }
        fun settingsToggle(id: String) {
            compose.onNodeWithContentDescription("Настройки").performClick()
            compose.onNodeWithTag("settings-$id").performScrollTo().performClick()
            compose.onNodeWithTag("settings-$id-enabled").performClick()
            back(); back(); homeTiles()
        }
        fun verifySlots(visible: List<String>) {
            repeat(3) { compose.onNodeWithTag("home-scroll").performTouchInput { swipeDown() } }
            compose.waitForIdle()
            val variantB = compose.onAllNodes(hasTestTag("home-tiles-b")).fetchSemanticsNodes().isNotEmpty()
            if (expectedVariant.isNotEmpty()) assertEquals(expectedVariant == "b", variantB)
            val nodes = (tags + visible.map(::moduleTag)).map {
                compose.onNodeWithTag(it).fetchSemanticsNode()
            }
            val first = nodes[0]
            val width = first.size.width
            val height = first.size.height
            nodes.forEachIndexed { index, node ->
                assertTrue("Unequal slot width: ${node.size.width} vs $width", kotlin.math.abs(node.size.width - width) <= 1)
                assertTrue("Tile should keep a >=48 dp touch target", node.size.height >= context.resources.displayMetrics.density * 48 - 1)
                if (variantB) {
                    assertTrue("Unequal slot height", kotlin.math.abs(node.size.height - height) <= 1)
                    val column = nodes[index % 2]
                    assertTrue("Incorrect slot column, including last unpaired tile", kotlin.math.abs(node.positionInRoot.x - column.positionInRoot.x) <= 1f)
                    val left = nodes[index / 2 * 2]
                    assertTrue("Incorrect row alignment", kotlin.math.abs(node.positionInRoot.y - left.positionInRoot.y) <= 1f)
                    if (index >= 2 && index % 2 == 0)
                        assertTrue("Missing row spacing", node.positionInRoot.y > nodes[index - 2].positionInRoot.y + height)
                } else {
                    assertTrue("Single-column alignment", kotlin.math.abs(node.positionInRoot.x - first.positionInRoot.x) <= 1f)
                    if (index > 0) assertTrue("Single-column ordering", node.positionInRoot.y > nodes[index - 1].positionInRoot.y)
                }
            }
            if (variantB) {
                assertTrue("Cards must have a nonzero horizontal gap", nodes[1].positionInRoot.x > first.positionInRoot.x + width)
                val density = context.resources.displayMetrics.density
                assertTrue("Compact height must be 66 dp", kotlin.math.abs(height - 66 * density) <= 2f)
                fun centerX(node: androidx.compose.ui.semantics.SemanticsNode) = node.positionInRoot.x + node.size.width / 2f
                val ids = listOf("reminders", "timers") + visible
                val firstIcon = compose.onNodeWithTag("home-icon-reminders", useUnmergedTree = true).fetchSemanticsNode()
                val firstLabel = compose.onNodeWithTag("home-label-reminders", useUnmergedTree = true).fetchSemanticsNode()
                val iconTop = firstIcon.positionInRoot.y - first.positionInRoot.y
                val labelTop = firstLabel.positionInRoot.y - first.positionInRoot.y
                val plus = compose.onNodeWithTag("home-add", useUnmergedTree = true).fetchSemanticsNode()
                ids.forEachIndexed { index, id ->
                    val icon = compose.onNodeWithTag("home-icon-$id", useUnmergedTree = true).fetchSemanticsNode()
                    val label = compose.onNodeWithTag("home-label-$id", useUnmergedTree = true).fetchSemanticsNode()
                    val tileCenter = centerX(nodes[index])
                    assertTrue("$id icon centered in full tile", kotlin.math.abs(centerX(icon) - tileCenter) <= 3f)
                    assertTrue("$id label centered in full tile", kotlin.math.abs(centerX(label) - tileCenter) <= 3f)
                    val topGap = icon.positionInRoot.y - nodes[index].positionInRoot.y
                    val bottomGap = nodes[index].positionInRoot.y + height - label.positionInRoot.y - label.size.height
                    assertTrue("$id primary stack vertically centered", kotlin.math.abs(topGap - bottomGap) <= 3f)
                    assertTrue("$id primary stack has breathing room", minOf(topGap, bottomGap) >= 3 * density - 1)
                    assertTrue("$id icon aligned vertically across tiles", kotlin.math.abs(icon.positionInRoot.y - nodes[index].positionInRoot.y - iconTop) <= 2f)
                    assertTrue("$id label aligned vertically across tiles", kotlin.math.abs(label.positionInRoot.y - nodes[index].positionInRoot.y - labelTop) <= 2f)
                    assertTrue("$id icon above label", icon.positionInRoot.y + icon.size.height <= label.positionInRoot.y + 1f)
                    assertTrue("$id label inside card", label.positionInRoot.y + label.size.height <= nodes[index].positionInRoot.y + height + 1f)
                    val layouts = mutableListOf<TextLayoutResult>()
                    compose.runOnIdle { assertTrue(label.config[SemanticsActions.GetTextLayoutResult].action!!.invoke(layouts)) }
                    val layout = layouts.single()
                    assertFalse("$id title must fit", layout.hasVisualOverflow)
                    for (line in 0 until layout.lineCount) {
                        val textCenter = (layout.getLineLeft(line) + layout.getLineRight(line)) / 2f
                        assertTrue("$id text line is centered", kotlin.math.abs(textCenter - layout.size.width / 2f) <= 3f)
                    }
                }
                val reminderBody = compose.onNodeWithTag("home-reminder-body", useUnmergedTree = true).fetchSemanticsNode()
                assertTrue("Add touch target >=48 dp", plus.size.width >= 48 * density - 1 && plus.size.height >= 48 * density - 1)
                assertTrue("Reminder body covers whole tile", kotlin.math.abs(reminderBody.size.width - width) <= 1 && kotlin.math.abs(reminderBody.size.height - height) <= 1)
                assertTrue("Add is a compact corner target", kotlin.math.abs(plus.positionInRoot.y - first.positionInRoot.y) <= 1f &&
                    kotlin.math.abs(plus.positionInRoot.x + plus.size.width - first.positionInRoot.x - width) <= 1f &&
                    kotlin.math.abs(plus.size.width - 48 * density) <= 2f && kotlin.math.abs(plus.size.height - 48 * density) <= 2f)
                assertTrue("Main label center stays outside add target", centerX(firstLabel) < plus.positionInRoot.x)
                val glyph = compose.onNodeWithTag("home-add-glyph", useUnmergedTree = true).fetchSemanticsNode()
                assertTrue("Small add glyph", kotlin.math.abs(glyph.size.width - 18 * density) <= 2f)
                assertTrue("Add glyph stays above title", glyph.positionInRoot.y + glyph.size.height <= firstLabel.positionInRoot.y + 1f)
                assertTrue("Add glyph clear of bell", glyph.positionInRoot.x >= firstIcon.positionInRoot.x + firstIcon.size.width)
                val status = compose.onAllNodes(hasTestTag("home-timer-status"), useUnmergedTree = true).fetchSemanticsNodes().singleOrNull()
                if (status != null) {
                    val statusLayouts = mutableListOf<TextLayoutResult>()
                    compose.runOnIdle { assertTrue(status.config[SemanticsActions.GetTextLayoutResult].action!!.invoke(statusLayouts)) }
                    val statusLayout = statusLayouts.single()
                    assertFalse("Timer status must fit: size=${statusLayout.size}, paragraph=${statusLayout.multiParagraph.width}x${statusLayout.multiParagraph.height}, constraints=${statusLayout.layoutInput.constraints}",
                        statusLayout.hasVisualOverflow)
                    val timerIcon = compose.onNodeWithTag("home-icon-timers", useUnmergedTree = true).fetchSemanticsNode()
                    assertTrue("Timer status is separated from the main stack", status.positionInRoot.x >= timerIcon.positionInRoot.x + timerIcon.size.width)
                }
            }
            listOf("workout", "wallet", "shopping").filterNot { it in visible }.forEach {
                compose.onNodeWithTag(moduleTag(it)).assertDoesNotExist()
            }
        }
        val gridFixture = listOf(
            ReminderEntity("ui-grid-future-1", "Проверить почту", ReminderDates.formatStorage(java.time.LocalDateTime.now().plusMinutes(30)), "once", true, null, null),
            ReminderEntity("ui-grid-future-2", "Забрать заказ", ReminderDates.formatStorage(java.time.LocalDateTime.now().plusMinutes(50)), "once", true, null, null)
        )
        try {
            check(context.packageName == "dev.mishakov.pockethub.release.dev")
            gridFixture.forEach { seed(it) }
            modules.forEach { dev.mishakov.pockethub.modules.PocketHubModule.setEnabled(context, it, true) }
            check(prefs.edit().commit())
            activity = ActivityScenario.launch(MainActivity::class.java)
            homeTiles()
            activity.onActivity { host ->
                val config = host.resources.configuration
                args.getString("homeFontScale")?.toFloat()?.let { expected ->
                    assertEquals("Actual device font scale", expected, config.fontScale, 0.01f)
                }
                args.getString("homeWidthDp")?.toInt()?.let { expected ->
                    assertTrue("Actual width: ${config.screenWidthDp} dp; expected $expected dp",
                        kotlin.math.abs(config.screenWidthDp - expected) <= 2)
                }
            }
            val timerRepo = dev.mishakov.pockethub.data.timer.TimerRepository(database.timerDao())
            dev.mishakov.pockethub.timers.TimerService.stopAll(context)
            compose.waitUntil(10_000) { runBlocking { timerRepo.sessionsNow().isEmpty() } }
            compose.waitUntil(10_000) {
                compose.onAllNodes(hasTestTag("home-timer-status"), useUnmergedTree = true).fetchSemanticsNodes().isEmpty()
            }
            verifySlots(listOf("workout", "wallet", "shopping"))
            compose.onNodeWithTag("home-timer-status", useUnmergedTree = true).assertDoesNotExist()
            capture("home-grid-all-five")
            compose.onNodeWithTag("home-label-workout", useUnmergedTree = true).assertTextEquals("Дневник тренировок")
            compose.onNodeWithTag("home-label-shopping", useUnmergedTree = true).assertTextEquals("Списки")
            for (id in listOf("reminders", "timers", "workout", "wallet", "shopping")) {
                val node = compose.onNodeWithTag("home-label-$id", useUnmergedTree = true).fetchSemanticsNode()
                val layouts = mutableListOf<TextLayoutResult>()
                compose.runOnIdle { assertTrue(node.config[SemanticsActions.GetTextLayoutResult].action!!.invoke(layouts)) }
                assertEquals(1, layouts.size)
                val result = layouts.single()
                assertFalse("Label $id must never be clipped: size=${result.size}, constraints=${result.layoutInput.constraints}, paragraph=${result.multiParagraph.width}x${result.multiParagraph.height}, width=${result.didOverflowWidth}, height=${result.didOverflowHeight}, lines=${result.lineCount}", result.hasVisualOverflow)
                if (id == "workout" && compose.onAllNodes(hasTestTag("home-tiles-b")).fetchSemanticsNodes().isNotEmpty())
                    assertEquals("Diary title uses the same single line in compact mode", 1, layouts.single().lineCount)
            }
            compose.onNodeWithTag("home-add").assertIsDisplayed()
            val geometryOnly = args.getString("homeGeometryOnly") == "true"
            if (geometryOnly && args.getString("homeGeometryWithTimer") != "true") return
            try {
                dev.mishakov.pockethub.timers.TimerService.start(context,
                    dev.mishakov.pockethub.model.timers.TimerConfig.Pomodoro(
                        dev.mishakov.pockethub.model.timers.PomodoroConfig(workMinutes = 1)))
                compose.waitUntil(10_000) {
                    compose.onAllNodes(hasTestTag("home-timer-status"), useUnmergedTree = true)
                        .fetchSemanticsNodes().isNotEmpty()
                }
                verifySlots(listOf("workout", "wallet", "shopping"))
                val compact = compose.onAllNodes(hasTestTag("home-tiles-b")).fetchSemanticsNodes().isNotEmpty()
                compose.onNodeWithTag("home-timer-status", useUnmergedTree = true).assertTextEquals(if (compact) "1" else "Активных: 1")
                capture("home-grid-timer-active")
                dev.mishakov.pockethub.timers.TimerService.pause(context, dev.mishakov.pockethub.model.timers.TimerKind.POMODORO)
                compose.waitUntil(10_000) { runBlocking { timerRepo.sessionsNow().any { it.status == dev.mishakov.pockethub.model.timers.TimerStatus.PAUSED } } }
                verifySlots(listOf("workout", "wallet", "shopping"))
                compose.onNodeWithTag("home-timer-status", useUnmergedTree = true).assertTextEquals(if (compact) "1" else "Активных: 1")
                capture("home-grid-timer-paused")
            } finally {
                dev.mishakov.pockethub.timers.TimerService.stopAll(context)
                compose.waitUntil(10_000) { runBlocking { timerRepo.sessionsNow().isEmpty() } }
            }

            compose.waitUntil(10_000) {
                compose.onAllNodes(hasTestTag("home-timer-status"), useUnmergedTree = true).fetchSemanticsNodes().isEmpty()
            }
            if (geometryOnly) return

            // Actual app navigation, not direct composable calls. Existing detailed module
            // suites independently exercise all actions after launch.
            compose.onNodeWithTag("home-add").performTouchInput { click(center) }
            awaitTag("reminder-title")
            back()
            homeTiles()
            compose.onNodeWithTag("home-label-reminders", useUnmergedTree = true).performTouchInput { click(center) }
            awaitTag("reminder-list")
            back(); homeTiles()
            compose.onNodeWithText("Таймеры").performClick()
            awaitTag("timer-tab-tabata")
            back(); homeTiles()
            compose.onNodeWithTag(moduleTag("workout")).performScrollTo().performClick()
            awaitTag("workout-new")
            back(); homeTiles()
            compose.onNodeWithTag(moduleTag("wallet")).performScrollTo().performClick()
            awaitTag("wallet-add")
            back(); homeTiles()
            compose.onNodeWithTag(moduleTag("shopping")).performScrollTo().performClick()
            awaitTag("shopping-add")
            back(); homeTiles()

            // Disable through the real settings entry points, preserving order and
            // the half-width odd final tile, even when the other modules are hidden.
            settingsToggle("wallet")
            verifySlots(listOf("workout", "shopping"))
            capture("home-grid-wallet-off")
            settingsToggle("workout")
            verifySlots(listOf("shopping"))
            capture("home-grid-only-shopping")
            activity.recreate(); homeTiles()
            verifySlots(listOf("shopping"))
            settingsToggle("shopping")
            verifySlots(emptyList())
            capture("home-grid-only-core")
            settingsToggle("timers")
            verifySlots(emptyList())
            compose.onNodeWithTag("home-timer-status", useUnmergedTree = true).assertDoesNotExist()
            assertFalse(dev.mishakov.pockethub.modules.PocketHubModule.isEnabled(context, modules.first()))
            capture("home-grid-timer-disabled")
            compose.onNodeWithTag("home-label-timers", useUnmergedTree = true).performTouchInput { click(center) }
            awaitTag("settings-timers")
            back(); homeTiles()
        } finally {
            if (::activity.isInitialized) activity.close()
            runBlocking { gridFixture.forEach { reminders.delete(it.id) } }
            // Preserve pre-existing preference values, including unset keys.
            modules.forEach { dev.mishakov.pockethub.modules.PocketHubModule.setEnabled(context, it, original[it] ?: false) }
            val editor = prefs.edit()
            original.forEach { (module, value) ->
                if (value == null) editor.remove("enabled-${module.id}")
                else editor.putBoolean("enabled-${module.id}", value)
            }
            check(editor.commit())
        }
    }

    @Test
    fun compactHomeVariantBRealEntryPointsStickyGroupsAndCounters() {
        val now = java.time.LocalDateTime.now().withSecond(0).withNano(0)
        val today = now.toLocalDate()
        check(now.plusMinutes(55).toLocalDate() == today) { "CI fixture needs 55 minutes before midnight" }
        fun item(key: String, title: String, due: java.time.LocalDateTime, repeat: String = "once") =
            ReminderEntity("compact-b-$key", title, ReminderDates.formatStorage(due), repeat, true, null, null)
        val one = item("carry", "Позвонить в сервис", today.minusDays(1).atTime(18, 0))
        val past = item("past", "Оплатить интернет", now.minusMinutes(20))
        val daily = item("daily", "Выпить витамины", now.plusMinutes(10), "daily")
        val defer = item("defer", "Полить цветы", now.minusMinutes(15))
        val mail = item("mail", "Проверить почту", now.plusMinutes(30))
        val move = item("move", "Забрать заказ", today.plusDays(1).atTime(10, 0))
        val long = item("long", "Подготовить документы для встречи и проверить все вложения перед отправкой", now.plusMinutes(50))
        val ordinary = listOf(one, past, daily, defer, mail, move, long)
        val extra = (1..12).map { item("extra-$it", "Дело %02d".format(it), today.minusDays(1).atTime(9, it)) }
        val all = ordinary + extra
        val expectedVariant = InstrumentationRegistry.getArguments().getString("homeVariant") ?: ""
        fun count(id: String, value: Int) =
            compose.onNodeWithTag("home-count-$id", useUnmergedTree = true).assertTextEquals(value.toString())
        fun state(id: String, expanded: Boolean) =
            compose.onNodeWithTag("home-group-$id").assert(SemanticsMatcher.expectValue(
                SemanticsProperties.StateDescription, if (expanded) "Развёрнуто" else "Свёрнуто"))
        fun awaitCount(value: Int) = compose.waitUntil(10_000) {
            compose.onAllNodes(hasText("Сегодня · $value")).fetchSemanticsNodes().isNotEmpty()
        }
        fun scrollTop() {
            // Touch input, not a scroll-to semantics shortcut, exercises the actual viewport.
            repeat(5) { compose.onNodeWithTag("home-scroll").performTouchInput { swipeDown() } }
        }
        // Isolate screenshot visibility from heads-up delivery of the synthetic
        // overdue records. Do not change the reminder scheduler or fixture rows.
        fun shell(command: String): String = android.os.ParcelFileDescriptor.AutoCloseInputStream(
            InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command)
        ).bufferedReader().use { it.readText() }.trim()
        val previousHeadsUp = shell("settings get global heads_up_notifications_enabled")
        shell("settings put global heads_up_notifications_enabled 0")
        fun clearFixtureNotifications() {
            context.getSystemService(android.app.NotificationManager::class.java).cancelAll()
            compose.waitForIdle()
        }
        try {
            ordinary.forEach { seed(it) }
            runBlocking {
                database.occurrenceDao().save(ReminderOccurrenceEntity(ReminderOccurrenceIdentity.id(defer.id, now.minusMinutes(15)),
                    defer.id, ReminderDates.formatStorage(now.minusMinutes(15)), "snoozed", ReminderDates.formatStorage(now.plusMinutes(20))))
                database.occurrenceDao().save(ReminderOccurrenceEntity(ReminderOccurrenceIdentity.id(move.id, today.plusDays(1).atTime(10, 0)),
                    move.id, ReminderDates.formatStorage(today.plusDays(1).atTime(10, 0)), "moved", ReminderDates.formatStorage(now.plusMinutes(40))))
            }
            activity = ActivityScenario.launch(MainActivity::class.java)
            awaitCount(7)
            if (expectedVariant.isNotEmpty()) compose.onNodeWithTag("home-tiles-$expectedVariant").assertIsDisplayed()
            compose.onNodeWithText("Активных серий", substring = true).assertDoesNotExist()
            clearFixtureNotifications()
            count("overdue", 2); count("upcoming", 5)
            state("overdue", true); state("upcoming", true)
            val density = context.resources.displayMetrics.density
            for (group in listOf("overdue", "upcoming")) {
                val header = compose.onNodeWithTag("home-group-$group").fetchSemanticsNode()
                assertTrue("$group group is compact (40 dp)", kotlin.math.abs(header.size.height - 40 * density) <= 2f)
            }
            val dueMail = ReminderDates.parseStorage(mail.dueLocal)!!
            val row = compose.onNodeWithTag("agenda-row-${mail.id}-$dueMail", useUnmergedTree = true).fetchSemanticsNode()
            val done = compose.onNodeWithTag("home-done-${mail.id}-$dueMail", useUnmergedTree = true).fetchSemanticsNode()
            val glyph = compose.onNodeWithContentDescription("Выполнить: ${mail.title}", useUnmergedTree = true).fetchSemanticsNode()
            assertTrue("Simple agenda row is 48 dp", kotlin.math.abs(row.size.height - 48 * density) <= 2f)
            assertTrue("Done touch target remains 48 dp", done.size.width >= 48 * density - 1 && done.size.height >= 48 * density - 1)
            assertTrue("Done glyph is 20 dp", kotlin.math.abs(glyph.size.width - 20 * density) <= 2f)
            compose.onNodeWithTag("home-add").assertIsDisplayed()
            capture("compact-b-ordinary")
            tap("home-group-overdue")
            state("overdue", false); state("upcoming", true)
            count("overdue", 2)
            compose.onNodeWithTag("home-actions-${one.id}-${today.minusDays(1).atTime(18,0)}").assertDoesNotExist()
            capture("compact-b-overdue-collapsed")
            tap("home-group-upcoming")
            state("upcoming", false); state("overdue", false)
            count("upcoming", 5)
            capture("compact-b-both-collapsed")
            activity.recreate()
            awaitCount(7)
            state("overdue", false); state("upcoming", false)
            extra.forEach { seed(it) }
            awaitCount(19)
            clearFixtureNotifications()
            count("overdue", 14); state("overdue", false); state("upcoming", false)
            tap("home-group-overdue"); tap("home-group-upcoming")
            state("overdue", true); state("upcoming", true)
            scrollTop()
            capture("compact-b-loaded")
            compose.onNodeWithTag("home-scroll").performTouchInput { swipeUp() }
            compose.waitForIdle()
            val header = compose.onNodeWithTag("home-pinned-tabs").fetchSemanticsNode()
            val scroll = compose.onNodeWithTag("home-scroll").fetchSemanticsNode()
            assertTrue("Sticky tabs must be under the header: ${header.positionInRoot.y} / ${scroll.positionInRoot.y}",
                kotlin.math.abs(header.positionInRoot.y - scroll.positionInRoot.y) <= 3f)
            compose.onNodeWithTag("home-tab-1").assertIsDisplayed().performTouchInput { click(center) }
            compose.onNodeWithTag("home-tab-1").assertIsSelected()
            capture("compact-b-week-pinned")
            compose.onNodeWithTag("home-tab-0").assertIsDisplayed().performTouchInput { click(center) }
            compose.onNodeWithTag("home-tab-0").assertIsSelected()
            capture("compact-b-today-pinned")
            scrollTop()
            compose.onNodeWithTag("home-add").assertIsDisplayed()
            tap("home-more-${one.id}-${today.minusDays(1).atTime(18,0)}")
            awaitTag("occurrence-complete")
            compose.onNodeWithTag("occurrence-menu-title").assertTextEquals(one.title)
            compose.onNodeWithText(one.title + " · 18:00").assertDoesNotExist()
            // Native screenshot after the platform bottom sheet has finished
            // entering, not merely after its Compose semantics are created.
            compose.onNodeWithTag("occurrence-menu-title").performScrollTo().assertIsDisplayed()
            compose.onNodeWithTag("occurrence-complete").assertIsDisplayed()
            android.os.SystemClock.sleep(700)
            compose.waitForIdle()
            capture("compact-b-menu")
            compose.onNodeWithTag("home-delete").performScrollTo().assertIsDisplayed()
            android.os.SystemClock.sleep(400)
            compose.waitForIdle()
            capture("compact-b-menu-bottom")
            compose.onNodeWithText("Закрыть").performScrollTo().performClick()
            compose.waitUntil(10_000) { compose.onAllNodes(hasTestTag("occurrence-complete")).fetchSemanticsNodes().isEmpty() }
            runBlocking { ordinary.drop(1).forEach { reminders.delete(it.id) }; extra.forEach { reminders.delete(it.id) } }
            awaitCount(1)
            compose.onNodeWithTag("home-group-upcoming").assertDoesNotExist()
            count("overdue", 1)
            scrollTop()
            capture("compact-b-only-overdue")
            runBlocking { reminders.delete(one.id) }
            awaitCount(0)
            compose.onNodeWithTag("home-group-overdue").assertDoesNotExist()
            compose.onNodeWithTag("home-group-upcoming").assertDoesNotExist()
            compose.onNodeWithText("На сегодня дел нет").assertExists()
            scrollTop()
            capture("compact-b-empty")
        } finally {
            runBlocking { all.forEach { reminders.delete(it.id) } }
            clearFixtureNotifications()
            if (previousHeadsUp == "null" || previousHeadsUp.isBlank()) shell("settings delete global heads_up_notifications_enabled")
            else shell("settings put global heads_up_notifications_enabled $previousHeadsUp")
        }
    }

    @Test
    fun compactInboxMenuBelongsToReminderAcrossHomeTodayBothWeeksAndList() {
        val day = LocalDate.now()
        val onceSlot = day.minusDays(2).atTime(12, 0)
        val openRecurringSlot = day.atStartOfDay()
        val movedSlot = day.minusDays(4).atTime(9, 0)
        val snoozedSlot = day.minusDays(3).atTime(9, 0)
        val closedSlot = day.minusDays(2).atTime(15, 0)
        val dueLater = day.plusDays(8).atTime(16, 0)
        val prefix = "ui-compact-menu-"
        fun item(key: String, title: String, slot: java.time.LocalDateTime,
                 repeat: String = "once", active: Boolean = true) =
            ReminderEntity(prefix + key, title, ReminderDates.formatStorage(slot), repeat, active, null, null)
        val one = item("one", "Просроченное разовое", onceSlot)
        val repeating = item("daily", "Ежедневное дело", openRecurringSlot, "daily")
        val moved = item("moved", "Перенесённое разовое", movedSlot)
        val snoozed = item("snoozed", "Отложенное разовое", snoozedSlot)
        val closed = item("closed", "Завершённое разовое", closedSlot)
        val disabled = item("disabled", "Выключенное разовое", closedSlot, active = false)
        val future = item("future", "Будущее разовое", dueLater)
        val fixtures = listOf(one, repeating, moved, snoozed, closed, disabled, future)
        var inboxId: String? = null
        val suffix = if (InstrumentationRegistry.getArguments().getString("weekCompact") == "true") "-320" else ""
        fun rowTag(row: ReminderEntity, slot: java.time.LocalDateTime) = "home-actions-${row.id}-$slot"
        fun awaitText(text: String) = compose.waitUntil(10_000) {
            compose.onAllNodes(hasText(text)).fetchSemanticsNodes().isNotEmpty()
        }
        fun closeMenu() {
            compose.onNodeWithText("Закрыть").performScrollTo().assertIsDisplayed().performClick()
            compose.waitUntil(10_000) { compose.onAllNodes(hasTestTag("home-edit")).fetchSemanticsNodes().isEmpty() }
        }
        fun tagY(tag: String) = compose.onNodeWithTag(tag).fetchSemanticsNode().positionInRoot.y
        fun textY(text: String) = compose.onNodeWithText(text).fetchSemanticsNode().positionInRoot.y
        fun openAndCheck(row: ReminderEntity, slot: java.time.LocalDateTime, eligible: Boolean, label: String) {
            tap("home-more-${row.id}-$slot")
            awaitTag("home-edit")
            if (eligible) awaitTag("home-inbox")
            val group = if (row.repeat == "once") "НАПОМИНАНИЕ" else "СЕРИЯ"
            compose.onNodeWithText("СРАБАТЫВАНИЕ").assertExists()
            compose.onNodeWithText(group).assertExists()
            // All commands live in a single scrolling column of the native sheet.
            // positionInRoot is un-clipped, so semantic order remains verifiable on 320dp.
            assertTrue("Occurrence actions must precede the reminder/series group", textY("СРАБАТЫВАНИЕ") < tagY("occurrence-complete"))
            assertTrue("Specific firing operations must precede the reminder/series group", tagY("occurrence-skip") < textY(group))
            assertTrue("Series editing belongs after the group heading", textY(group) < tagY("home-edit"))
            assertTrue("Deletion belongs after reminder/series operations", tagY("home-edit") < tagY("home-delete"))
            if (eligible) {
                assertTrue(tagY("home-disable") < tagY("home-inbox") && tagY("home-inbox") < tagY("home-delete"))
                compose.onNodeWithTag("home-inbox").performScrollTo().assertIsDisplayed()
                capture("compact-inbox-menu-$label$suffix")
                compose.onNodeWithTag("home-inbox").performClick()
                val dialogTitle = if (row.repeat == "once") "Перенести в Inbox?" else "Перенести всю серию в Inbox?"
                awaitText(dialogTitle)
                compose.onNodeWithText(if (row.repeat == "once") "Срок и уведомление будут сняты." else "Повторения и назначенные сроки будут отменены").assertIsDisplayed()
                if (row.repeat != "once") capture("series-inbox-confirm-$label$suffix")
                compose.onNodeWithText("Отмена").performClick()
                compose.waitUntil(10_000) { compose.onAllNodes(hasText(dialogTitle)).fetchSemanticsNodes().isEmpty() }
                assertEquals(row.id, runBlocking { database.reminderDao().getById(row.id)!!.id })
                assertEquals("scheduled", runBlocking { database.reminderDao().getById(row.id)!!.kind })
            } else {
                compose.onNodeWithTag("home-inbox").assertDoesNotExist()
                compose.onNodeWithText("В Inbox").assertDoesNotExist()
                closeMenu()
            }
        }
        fun assertCarryOver() {
            listOf(one to onceSlot, repeating to openRecurringSlot, moved to movedSlot, snoozed to snoozedSlot).forEach { (row, slot) ->
                awaitTag(rowTag(row, slot))
            }
            compose.onNodeWithTag(rowTag(closed, closedSlot)).assertDoesNotExist()
            compose.onNodeWithTag(rowTag(disabled, closedSlot)).assertDoesNotExist()
            compose.onNodeWithText("Незапланированное дело").assertDoesNotExist()
        }
        try {
            // Fresh isolated emulator rows, explicit older moved/deferred revisions, and a closed row.
            fixtures.forEach { seed(it) }
            runBlocking {
                database.occurrenceDao().save(ReminderOccurrenceEntity(ReminderOccurrenceIdentity.id(moved.id, movedSlot),
                    moved.id, ReminderDates.formatStorage(movedSlot), "moved", ReminderDates.formatStorage(day.minusDays(1).atTime(12, 0))))
                database.occurrenceDao().save(ReminderOccurrenceEntity(ReminderOccurrenceIdentity.id(snoozed.id, snoozedSlot),
                    snoozed.id, ReminderDates.formatStorage(snoozedSlot), "snoozed", ReminderDates.formatStorage(day.minusDays(3).atTime(10, 0))))
                database.occurrenceDao().save(ReminderOccurrenceEntity(ReminderOccurrenceIdentity.id(closed.id, closedSlot),
                    closed.id, ReminderDates.formatStorage(closedSlot), "completed", null))
                reminders.createInbox("Незапланированное дело")
                inboxId = database.reminderDao().getAllForBackup().single { it.title == "Незапланированное дело" }.id
            }
            activity = ActivityScenario.launch(MainActivity::class.java)
            tap("home-tab-0")
            assertCarryOver()
            awaitText("Сегодня · 4")
            compose.onNodeWithTag("home-group-overdue").assertExists()
            compose.onNodeWithTag("home-count-overdue", useUnmergedTree = true).assertTextEquals("4")
            openAndCheck(one, onceSlot, true, "home-today")
            openAndCheck(repeating, openRecurringSlot, true, "home-today-series")
            tap("home-tab-1")
            assertCarryOver()
            compose.onNodeWithText("Просроченные · 4").assertExists()
            openAndCheck(moved, movedSlot, true, "home-week")
            openAndCheck(repeating, openRecurringSlot, true, "home-week-series")
            compose.onNodeWithText("Напоминания").performScrollTo().performClick()
            awaitTag("reminder-mode-1")
            compose.onNodeWithTag("reminder-mode-1").performClick()
            assertCarryOver()
            compose.onNodeWithText("Просроченные · 4").assertExists()
            openAndCheck(snoozed, snoozedSlot, true, "main-week")
            openAndCheck(repeating, openRecurringSlot, true, "main-week-series")
            compose.onNodeWithTag("reminder-mode-0").performClick()
            awaitTag("reminder-list")
            val list = compose.onNodeWithTag("reminder-list")
            fun openList(row: ReminderEntity) {
                list.performScrollToNode(hasTestTag("reminder-card-${row.id}"))
                compose.onNodeWithTag("reminder-menu-${row.id}").performClick()
                awaitText("Редактировать")
            }
            openList(future)
            awaitText("В Inbox")
            assertTrue(textY("Редактировать") < textY("В Inbox") && textY("Выключить") < textY("В Inbox") && textY("В Inbox") < textY("Удалить"))
            capture("compact-inbox-menu-list$suffix")
            compose.onNodeWithText("В Inbox").performClick()
            awaitText("Перенести в Inbox?")
            compose.onNodeWithText("Срок и уведомление будут сняты.").assertIsDisplayed()
            compose.onNodeWithText("В Inbox").performClick()
            compose.waitUntil(10_000) { runBlocking { database.reminderDao().getById(future.id)?.kind == "inbox" } }
            val converted = runBlocking { database.reminderDao().getById(future.id)!! }
            assertEquals(future.id, converted.id)
            assertNull(converted.dueLocal)
            compose.onNodeWithText("Перенести в Inbox?").assertDoesNotExist()
            openList(repeating)
            awaitText("Всю серию в Inbox")
            compose.onNodeWithText("Всю серию в Inbox").performClick()
            awaitText("Перенести всю серию в Inbox?")
            capture("series-inbox-list-confirm$suffix")
            compose.onNodeWithText("Отмена").performClick()
            openList(repeating)
            compose.onNodeWithText("Редактировать").performClick()
            awaitTag("reminder-title")
            compose.onNodeWithTag("editor-inbox").performClick()
            compose.onNodeWithText("Сохранить").performClick()
            awaitText("Перенести всю серию в Inbox?")
            compose.onNodeWithText("Повторения и назначенные сроки будут отменены").assertIsDisplayed()
            capture("series-inbox-editor-confirm$suffix")
            compose.onNodeWithText("В Inbox").performClick()
            compose.waitUntil(10_000) { runBlocking { database.reminderDao().getById(repeating.id)?.kind == "inbox" } }
            val recurringInbox = runBlocking { requireNotNull(database.reminderDao().getById(repeating.id)) }
            assertEquals(repeating.id, recurringInbox.id); assertEquals(repeating.title, recurringInbox.title)
            assertNull(recurringInbox.dueLocal); assertEquals("once", recurringInbox.repeat)
            assertNotNull(recurringInbox.scheduleEpoch)
            assertTrue(runBlocking { database.occurrenceDao().getForSeries(repeating.id).isEmpty() })
            tap("reminder-tab-DISABLED")
            for (unavailable in listOf(disabled, closed)) {
                openList(unavailable)
                compose.onNodeWithText("В Inbox").assertDoesNotExist()
                compose.onNodeWithText("Редактировать").performClick()
                awaitTag("reminder-title")
                compose.onNodeWithContentDescription("Назад").performClick()
            }
            assertTrue(runBlocking { database.occurrenceDao().getForSeries(closed.id).any { it.state == "completed" } })
        } finally {
            if (::activity.isInitialized) activity.close()
            runBlocking { fixtures.forEach { reminders.delete(it.id) }; inboxId?.let { reminders.delete(it) } }
        }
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
