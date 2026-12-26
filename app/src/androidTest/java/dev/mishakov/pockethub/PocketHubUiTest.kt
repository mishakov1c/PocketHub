package dev.mishakov.pockethub

import android.Manifest
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.media.AudioAttributes
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.Choreographer
import android.view.WindowManager
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.compose.setContent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasAnyAncestor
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
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.swipe
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.test.swipeRight
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.font.FontWeight
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.lifecycle.Lifecycle
import androidx.room.Room
import dev.mishakov.pockethub.data.ReminderDatabase
import dev.mishakov.pockethub.data.ReminderEntity
import dev.mishakov.pockethub.data.ReminderOccurrenceEntity
import dev.mishakov.pockethub.data.ReminderRepository
import dev.mishakov.pockethub.data.timer.TimerRepository
import dev.mishakov.pockethub.data.timer.ExerciseNameSize
import dev.mishakov.pockethub.data.timer.TabataSettings
import dev.mishakov.pockethub.data.timer.TabataSettingsStore
import dev.mishakov.pockethub.data.timer.TabataPresetEntity
import dev.mishakov.pockethub.data.timer.TimerKeepOnStore
import dev.mishakov.pockethub.data.timer.TimerSignalStore
import dev.mishakov.pockethub.model.timers.PomodoroConfig
import dev.mishakov.pockethub.model.ReminderDates
import dev.mishakov.pockethub.model.ReminderOccurrenceIdentity
import dev.mishakov.pockethub.model.timers.TabataConfig
import dev.mishakov.pockethub.model.timers.TimerConfig
import dev.mishakov.pockethub.model.timers.TimerEngine
import dev.mishakov.pockethub.model.timers.TimerKind
import dev.mishakov.pockethub.model.timers.TimerPhase
import dev.mishakov.pockethub.model.timers.TimerStatus
import dev.mishakov.pockethub.modules.PocketHubModule
import dev.mishakov.pockethub.notifications.ReminderScheduler
import dev.mishakov.pockethub.sync.AndroidSyncConfigSource
import dev.mishakov.pockethub.sync.BoundReminderSyncSession
import dev.mishakov.pockethub.sync.ReminderCloudSync
import dev.mishakov.pockethub.sync.ReminderOccurrenceCodec
import dev.mishakov.pockethub.sync.SyncConfig
import dev.mishakov.pockethub.sync.SyncHealth
import dev.mishakov.pockethub.sync.SyncJournal
import dev.mishakov.pockethub.sync.SyncProvider
import dev.mishakov.pockethub.sync.ReminderSyncCodec
import dev.mishakov.pockethub.sync.ReminderSyncCollections
import dev.mishakov.pockethub.sync.SeriesConflictCodec
import dev.mishakov.pockethub.sync.SeriesConflictSnapshot
import dev.mishakov.pockethub.sync.SyncConflictCodec
import dev.mishakov.pockethub.sync.SyncConflictSnapshot
import dev.mishakov.pockethub.sync.SyncRecordEntity
import dev.mishakov.pockethub.sync.transport.ImmutableObjectStore
import dev.mishakov.pockethub.timers.TimerService
import dev.mishakov.pockethub.ui.settings.SettingsScreen
import dev.mishakov.pockethub.ui.settings.SyncPanelTestHooks
import dev.mishakov.pockethub.ui.theme.PocketHubTheme
import dev.mishakov.pockethub.update.ReleaseVersion
import dev.mishakov.pockethub.update.UpdateClient
import dev.mishakov.pockethub.update.UpdateController
import java.io.File
import java.io.IOException
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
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
    private val reminderTitles = (1..10).map { "UI тест · ${it.toString().padStart(2, '0')}" }

    @Before
    fun prepare() {
        context.getSharedPreferences("reminder_list_ui", Context.MODE_PRIVATE).edit().clear().commit()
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
        TimerKeepOnStore.get(context).apply {
            setEnabled(TimerKind.TABATA, true)
            setEnabled(TimerKind.POMODORO, false)
        }
        TimerSignalStore.get(context).apply {
            TimerKind.entries.forEach {
                setSoundEnabled(it, true)
                setVibrationEnabled(it, true)
            }
        }
        runBlocking(kotlinx.coroutines.Dispatchers.IO) {
            kotlinx.coroutines.withTimeout(10_000) {
                timers.clearSessions()
                reminderTitles.indices.forEach { reminders.delete("ui-fixture-$it") }
            }
        }
    }

    @Test
    fun reminderListPlacesDeliveredUnclosedBeforeUpcoming() {
        val old = ReminderEntity("ui-fixture-0", "Старое непогашенное", "2020-12-01T12:00:00",
            "once", false, null, null, lastHandledLocal = "2020-12-01T12:00:00", explicitlyActive = true)
        val next = ReminderEntity("ui-fixture-1", "Будущее", "2099-12-01T12:00:00",
            "once", true, null, null, favorite = true)
        runBlocking { reminders.save(next); reminders.save(old) }
        activity = ActivityScenario.launch(MainActivity::class.java)
        compose.onNodeWithText("Напоминания").performClick()
        compose.waitUntil(5_000) {
            listOf(old, next).all { compose.onAllNodes(hasTestTag("reminder-card-${it.id}")).fetchSemanticsNodes().isNotEmpty() }
        }
        val oldTop = compose.onNodeWithTag("reminder-card-${old.id}").fetchSemanticsNode().boundsInRoot.top
        val nextTop = compose.onNodeWithTag("reminder-card-${next.id}").fetchSemanticsNode().boundsInRoot.top
        assertTrue("Oldest still incomplete must appear first", oldTop < nextTop)
    }

    @Test
    fun legacyReminderFavoriteIsRetainedButNoLongerHasAUserFacingControl() {
        val id = "ui-fixture-0"
        val title = "Напоминание без избранного"
        val preferences = context.getSharedPreferences("home_reminders", Context.MODE_PRIVATE)
        val original = preferences.getString("agenda_view", null)
        val oldStars = preferences.getBoolean("stars", false)
        try {
            val due = LocalDate.now().plusDays(1).atTime(12, 0)
            runBlocking { reminders.save(ReminderEntity(id, title, ReminderDates.formatStorage(due), "once", true, null, null, favorite = true)) }
            preferences.edit().remove("agenda_view").putBoolean("stars", true).commit()
            activity = ActivityScenario.launch(MainActivity::class.java)
            compose.waitUntil(5_000) { compose.onAllNodes(hasTestTag("home-tab-0")).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("home-tab-0").assertIsSelected()
            compose.onNodeWithTag("home-tab-1").performScrollTo().performClick()
            if (dev.mishakov.pockethub.ui.home.weekMonday(due.toLocalDate()) >
                dev.mishakov.pockethub.ui.home.weekMonday(LocalDate.now())) {
                compose.onNodeWithTag("week-next").performScrollTo().performClick()
            }
            compose.onNodeWithText(title).performScrollTo().assertIsDisplayed()
            compose.onNodeWithText("Напоминания").performScrollTo().performClick()
            compose.waitUntil(5_000) { compose.onAllNodes(hasTestTag("reminder-card-$id")).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("favorite-$id").assertDoesNotExist()
            compose.onNodeWithTag("reminder-tab-FAVORITES").assertDoesNotExist()
            assertEquals(true, runBlocking { database.reminderDao().getById(id)?.favorite })
        } finally { preferences.edit().putString("agenda_view", original).putBoolean("stars", oldStars).commit() }
    }

    @Test
    fun repeatMarkersKeepHomeAndListActionsOnCompactScreens() {
        val due = LocalDate.now().plusDays(2).atTime(10, 30)
        val daily = ReminderEntity("ui-fixture-0", "Прогулка", ReminderDates.formatStorage(due),
            "daily", true, null, null, favorite = true)
        val once = daily.copy(id = "ui-fixture-1", title = "Забрать заказ",
            dueLocal = ReminderDates.formatStorage(due.plusHours(1)), repeat = "once")
        val disabled = daily.copy(id = "ui-fixture-2", title = "Длинное название для проверки переноса",
            active = false, explicitlyActive = false, repeat = "custom_weekdays", repeatWeekdays = 21)
        val preferences = context.getSharedPreferences("home_reminders", Context.MODE_PRIVATE)
        val original = preferences.getString("agenda_view", null)
        val density = context.resources.displayMetrics.density
        val compactWidth = (320 * density).toInt()
        fun marker(parent: String) = compose.onNode(
            hasTestTag("reminder-repeat") and hasAnyAncestor(hasTestTag(parent)), useUnmergedTree = true
        )
        fun checkMarker(parent: String, description: String) {
            val icon = marker(parent).performScrollTo().assertIsDisplayed().fetchSemanticsNode()
            assertEquals(description, icon.config[SemanticsProperties.StateDescription])
            assertTrue(!icon.config.contains(SemanticsActions.OnClick))
            assertEquals(16f * density, icon.size.width.toFloat(), 1f)
            assertEquals(icon.size.width, icon.size.height)
        }
        fun checkMenu(summary: String) {
            compose.waitUntil(5_000) { compose.onAllNodes(hasTestTag("occurrence-schedule")).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("occurrence-schedule").assertTextEquals(summary).assertIsDisplayed()
            compose.onNodeWithTag("occurrence-move").assertExists()
            compose.onNodeWithTag("occurrence-skip").assertExists()
            compose.onNodeWithText("Закрыть").performClick()
        }
        try {
            runBlocking { listOf(daily, once, disabled).forEach { reminders.save(it) } }
            activity = ActivityScenario.launch(MainActivity::class.java)
            activity.onActivity { host ->
                // Constrain the real activity's Compose root, not a stand-in rendering of a row.
                val root = host.findViewById<android.view.ViewGroup>(android.R.id.content).getChildAt(0)
                root.layoutParams = root.layoutParams.apply { width = compactWidth }
            }
            compose.waitUntil(5_000) { compose.onAllNodes(hasTestTag("home-tab-1")).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("home-tab-1").performScrollTo().performClick()
            if (dev.mishakov.pockethub.ui.home.weekMonday(due.toLocalDate()) >
                dev.mishakov.pockethub.ui.home.weekMonday(LocalDate.now())) {
                compose.onNodeWithTag("week-next").performScrollTo().performClick()
            }
            val homeDaily = "home-actions-${daily.id}-$due"
            val homeOnce = "home-actions-${once.id}-${due.plusHours(1)}"
            compose.onNodeWithTag(homeOnce).performScrollTo().assertIsDisplayed()
            marker(homeOnce).assertDoesNotExist()
            compose.onNodeWithTag("home-actions-${disabled.id}-series").assertDoesNotExist()
            checkMarker(homeDaily, "Повтор: Ежедневно")
            compose.onNode(hasText("10:30 · Ежедневно", substring = true) and hasAnyAncestor(hasTestTag(homeDaily)), useUnmergedTree = true).assertIsDisplayed()
            val row = compose.onNodeWithTag(homeDaily).fetchSemanticsNode()
            assertEquals("Повтор: Ежедневно", row.config[SemanticsProperties.StateDescription])
            assertTrue(compose.onNodeWithTag("home-reminders").fetchSemanticsNode().size.width <= compactWidth)
            capture("repeat-home-320")
            marker(homeDaily).performTouchInput { click() }
            checkMenu("Повтор: Ежедневно")
            compose.onNodeWithText("Напоминания").performScrollTo().performClick()
            compose.waitUntil(5_000) { compose.onAllNodes(hasText(daily.title)).fetchSemanticsNodes().isNotEmpty() }
            val list = compose.onNodeWithTag("reminder-list")
            assertTrue(list.fetchSemanticsNode().size.width <= compactWidth)
            list.performScrollToNode(hasText(daily.title))
            val cardTag = "reminder-card-${daily.id}"
            marker(cardTag).assertDoesNotExist()
            val inside = hasAnyAncestor(hasTestTag(cardTag))
            val day = due.format(DateTimeFormatter.ofPattern("dd.MM.uuuu, HH:mm", Locale.ROOT))
            val dateNode = compose.onNode(hasText(day, substring = true) and inside, useUnmergedTree = true)
                .fetchSemanticsNode()
            val layouts = mutableListOf<TextLayoutResult>()
            val read = dateNode.config[SemanticsActions.GetTextLayoutResult]
            compose.runOnIdle { assertTrue(read.action!!.invoke(layouts)) }
            val dateLayout = layouts.single()
            assertTrue(!dateLayout.hasVisualOverflow)
            assertEquals(0, dateLayout.getLineForOffset(day.lastIndex))
            compose.onNodeWithText("$day · Ежедневно", useUnmergedTree = true).assertIsDisplayed()
            capture("repeat-list-320")
            list.performScrollToNode(hasText(once.title))
            compose.onNodeWithTag("reminder-card-${once.id}").assertIsDisplayed()
            marker("reminder-card-${once.id}").assertDoesNotExist()
            compose.onNodeWithTag("occurrence-actions-${once.id}", useUnmergedTree = true).assertDoesNotExist()
            list.performScrollToNode(hasText(disabled.title))
            marker("reminder-card-${disabled.id}").assertDoesNotExist()
            compose.onNodeWithText("10:30 · Пн, Ср, Пт", useUnmergedTree = true).assertIsDisplayed()
            compose.onNodeWithText(disabled.title).performClick()
            compose.onNodeWithTag("reminder-title").assertIsDisplayed()
        } finally {
            preferences.edit().putString("agenda_view", original).commit()
        }
    }

    @Test
    fun horizontalDragsDoNotExposeActionsAndMenuDeleteRequiresConfirmation() {
        seedReminders()
        openReminders()
        val first = reminderTitles[0]
        val second = reminderTitles[1]
        fun assertNoHiddenActions() {
            compose.onNodeWithTag("reminder-swipe-delete", useUnmergedTree = true).assertDoesNotExist()
            compose.onNodeWithTag("reminder-swipe-edit", useUnmergedTree = true).assertDoesNotExist()
            compose.onNodeWithTag("reminder-title").assertDoesNotExist()
            compose.onNodeWithText("Удалить").assertDoesNotExist()
            row(first).assertIsDisplayed()
            row(second).assertIsDisplayed()
        }

        row(first).performTouchInput { swipeLeft(startX = width * .75f, endX = width * .25f) }
        assertNoHiddenActions()
        row(second).performTouchInput { swipeRight(startX = width * .25f, endX = width * .75f) }
        assertNoHiddenActions()
        row(second).performTouchInput { longClick() }
        compose.onNodeWithText("Редактировать").assertIsDisplayed()
        compose.onNodeWithText("Включить").assertIsDisplayed()
        compose.onNodeWithText("Удалить").performClick()
        compose.onNodeWithText("Удалить напоминание?").assertIsDisplayed()
        compose.onNodeWithText("«$second»").assertIsDisplayed()
        compose.waitUntil(5_000) {
            compose.onAllNodes(hasText("со всех синхронизируемых устройств", substring = true)).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText("Отмена").performClick()
        assertNoHiddenActions()
        row(second).performTouchInput { click(Offset(centerX / 2, centerY)) }
        compose.onNodeWithTag("reminder-title").assertTextEquals(second).assertIsDisplayed()
        compose.onNodeWithContentDescription("Назад").performClick()
        assertNoHiddenActions()

        compose.onNodeWithTag("reminder-menu-ui-fixture-0").performClick()
        compose.onNodeWithText("Удалить").performClick()
        compose.onNodeWithText("«$first»").assertIsDisplayed()
        compose.waitUntil(5_000) {
            compose.onAllNodes(hasText("со всех синхронизируемых устройств", substring = true)).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText("Удалить").performClick()
        compose.waitUntil(5_000) { compose.onAllNodes(hasText(first)).fetchSemanticsNodes().isEmpty() }
        row(second).assertIsDisplayed()
    }

    @Test
    fun hourlyRowKeepsGeometryAndHidesQuietHoursOutsideEditor() {
        val title = "Длинное напоминание для проверки неизменной высоты карточки"
        val fixture = ReminderEntity(
            id = "ui-fixture-0", title = title, dueLocal = "2099-12-01T12:00:00",
            repeat = "hourly", active = false, repeatDay = null, repeatMonth = null,
            hourInterval = 2, quietStartHour = 22, quietEndHour = 9
        )
        seedReminders()
        runBlocking { reminders.save(fixture) }
        activity = ActivityScenario.launch(MainActivity::class.java)
        compose.onNodeWithText("Напоминания").performClick()
        // The Cyrillic title sorts after all Latin fixtures. LazyColumn need not
        // compose it until we scroll, especially on a compact emulator.
        compose.waitUntil(5_000) {
            compose.onAllNodes(hasTestTag("reminder-list")).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag("reminder-tab-DISABLED").performClick().assertIsSelected()
        compose.onNodeWithTag("reminder-list").performScrollToNode(hasText(title))
        row(title).assertIsDisplayed()
        val card = compose.onNodeWithTag("reminder-card-${fixture.id}")
        val foreground = compose.onNode(hasText(title) and SemanticsMatcher.keyIsDefined(SemanticsActions.CustomActions))
        val summary = compose.onNodeWithText("12:00 · Каждые 2 ч", useUnmergedTree = true)
        compose.onNodeWithText("Тихие часы", substring = true, useUnmergedTree = true).assertDoesNotExist()
        val originalCard = card.fetchSemanticsNode().boundsInRoot
        val originalSize = foreground.fetchSemanticsNode().size
        val originalSummary = summary.fetchSemanticsNode().boundsInRoot
        fun assertUnchanged() {
            assertEquals(originalCard, card.fetchSemanticsNode().boundsInRoot)
            assertEquals(originalSize, foreground.fetchSemanticsNode().size)
            assertEquals(originalSummary, summary.fetchSemanticsNode().boundsInRoot)
        }

        card.performTouchInput {
            down(center)
            moveTo(center - Offset(width * 0.10f, 0f))
            moveTo(center - Offset(width * 0.20f, 0f))
        }
        try {
            assertUnchanged()
        } finally {
            card.performTouchInput { up() }
        }
        card.performTouchInput { swipeLeft(startX = width * .75f, endX = width * .25f) }
        compose.onNodeWithTag("reminder-swipe-delete", useUnmergedTree = true).assertDoesNotExist()
        assertUnchanged()
        card.performTouchInput { swipeRight(startX = width * .25f, endX = width * .75f) }
        compose.onNodeWithTag("reminder-swipe-edit", useUnmergedTree = true).assertDoesNotExist()
        assertUnchanged()
        row(title).performClick()
        compose.onNodeWithContentDescription("Тихие часы").performScrollTo().assertIsOn()
        compose.onNode(hasText("Начало") and hasText("22:00")).performScrollTo().assertIsDisplayed()
        compose.onNode(hasText("Конец (след. день)") and hasText("09:00")).performScrollTo().assertIsDisplayed()
        assertEquals(fixture, runBlocking { remindersDaoRow(title) })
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
        compose.onNodeWithText("Допустимо: 1–240 мин").assertIsDisplayed()
        assertTrue(!isImeVisible())
        capture("pomodoro-setting-dialog")

        compose.onNodeWithTag("value-number").performClick()
        compose.onNode(hasSetTextAction()).assertIsFocused()
        compose.onNode(hasSetTextAction()).performTextClearance()
        compose.onNode(hasSetTextAction()).performTextInput("30")
        compose.onNodeWithText("Сохранить").performClick()
        compose.waitUntil(5_000) { runBlocking { timers.pomodoroSettingsNow().workMinutes } == 30 }
        compose.onNodeWithText("30 мин").assertExists()

        compose.onNodeWithTag("setting-Работа").performClick()
        val increase = compose.onNodeWithContentDescription("Увеличить")
        increase.performClick()
        compose.onNodeWithTag("value-number").assertTextEquals("31")
        increase.performTouchInput { down(center) }
        try {
            compose.waitUntil(3_000) {
                compose.onNodeWithTag("value-number").fetchSemanticsNode()
                    .config[SemanticsProperties.Text].single().text.toInt() >= 34
            }
        } finally {
            increase.performTouchInput { up() }
        }
        compose.onNodeWithTag("quick-45").performScrollTo().performClick()
        compose.onNodeWithText("Сохранить").performClick()
        compose.waitUntil(5_000) { runBlocking { timers.pomodoroSettingsNow().workMinutes } == 45 }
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
        // Emulators occasionally show the IME with a multi-second delay.
        compose.waitUntil(15_000) {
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
        val repeat = compose.onNodeWithText("Повторить последовательность").performScrollTo()
        repeat.assertIsNotEnabled()
        compose.onNodeWithContentDescription("Очистить раунд 2").performScrollTo().performClick()
        assertExercise(2, "")
        repeat.performScrollTo().performClick()
        assertExercise(2, "Мост")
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

            assertTrue(windowKeepsScreenOn())
            openExercises()
            compose.waitUntil(5_000) { !windowKeepsScreenOn() }
            compose.onNodeWithTag("tabata-exercise-2").performScrollTo().performClick().performTextClearance()
            compose.onNodeWithTag("tabata-exercise-2").performTextInput("Мост")
            compose.onNodeWithText("Сохранить").performClick()
            assertEquals("Мост", TabataSettingsStore(context).load().config.nameForWorkRound(2))
            assertEquals(TimerConfig.Tabata(config), runBlocking { timers.sessionNow(TimerKind.TABATA)?.config })
            compose.waitUntil(15_000) {
                runBlocking { timers.sessionNow(TimerKind.TABATA)?.phase == TimerPhase.REST }
            }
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
        val nextExercise = "Планка с попеременным подъёмом рук и медленным выдохом"
        TabataSettingsStore(context).save(
            TabataSettings(config = TabataConfig(
                prepareSeconds = 0, workSeconds = 120, restSeconds = 10, rounds = 2,
                roundNames = listOf("Приседания", nextExercise)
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
            // Portrait keeps the single column on every device.
            compose.waitUntil(15_000) { !hasNode("timer-side-panel") }
            compose.onNodeWithTag("setting-Работа").performScrollTo().assertExists()
            capture("09-tablet-portrait")

            rotateLandscape()
            compose.waitUntil(15_000) { hasNode("timer-side-panel") }
            assertLandscapeControls()
            compose.onNodeWithTag("timer-settings-toggle").performScrollTo().performClick()
            compose.onNodeWithTag("setting-Работа").performScrollTo().assertExists()
            capture("10-tablet-tabata-settings")
            compose.onNodeWithTag("timer-settings-toggle").performScrollTo().performClick()

            compose.onNodeWithText("Старт").assertIsDisplayed().performClick()
            compose.waitUntil(10_000) { runBlocking { timers.sessionNow(TimerKind.TABATA)?.phase == TimerPhase.WORK } }
            compose.waitUntil(10_000) { hasNode("tabata-wide-current") }
            assertTabataLandscapeLayout()
            compose.onNodeWithTag("tabata-wide-current").assertTextEquals("Приседания")
            val next = compose.onNodeWithTag("tabata-wide-next").assertTextEquals(nextExercise)
            val layout = mutableListOf<TextLayoutResult>()
            val measure = next.fetchSemanticsNode().config[SemanticsActions.GetTextLayoutResult]
            compose.runOnIdle { assertTrue(measure.action!!.invoke(layout)) }
            assertTrue(!layout.single().hasVisualOverflow)
            compose.onNodeWithTag("setting-Работа").assertDoesNotExist()
            capture("12-tablet-tabata-work")

            compose.onNodeWithTag("timer-settings-toggle").performScrollTo().performClick()
            compose.onNodeWithTag("setting-Работа").performScrollTo().assertExists()
            val ring = compose.onNodeWithTag("timer-ring").fetchSemanticsNode().boundsInRoot
            val panel = compose.onNodeWithTag("timer-side-panel").fetchSemanticsNode().boundsInRoot
            assertTrue(ring.right <= panel.left + 1f)

            val before = requireNotNull(runBlocking { timers.sessionNow(TimerKind.TABATA) })
            rotatePortrait()
            compose.onNodeWithTag("timer-tab-pomodoro").performClick()
            rotateLandscape()
            compose.waitUntil(10_000) { hasNode("timer-side-panel") }
            assertLandscapeControls()
            compose.onNodeWithTag("timer-settings-toggle").performScrollTo().performClick()
            compose.onNodeWithTag("setting-Работа").performScrollTo().assertExists()
            capture("13-tablet-pomodoro-landscape")
            rotatePortrait()
            compose.onNodeWithTag("timer-tab-tabata").performClick()
            compose.waitUntil(10_000) { hasNode("tabata-ring-exercise") }
            assertEquals(before.phaseStartedElapsedMs,
                requireNotNull(runBlocking { timers.sessionNow(TimerKind.TABATA) }).phaseStartedElapsedMs)

            capture("12a-tablet-tabata-work-portrait")
            rotateLandscape()
            assertTabataLandscapeLayout()
            compose.onNodeWithContentDescription("Сброс").performScrollTo().performClick()
            compose.waitUntil(10_000) { hasNode("timer-tab-tabata") }
            assertLandscapeControls()
            compose.onNodeWithTag("tabata-landscape").assertIsDisplayed()

            TimerService.start(context, TimerConfig.Tabata(TabataConfig(
                prepareSeconds = 0, workSeconds = 7, rounds = 1
            )))
            compose.waitUntil(10_000) { hasNode("tabata-wide-current") }
            compose.onNodeWithTag("tabata-wide-current").assertTextEquals("Упражнение 1")
            compose.waitUntil(10_000) { compose.onAllNodes(hasText("Завершено")).fetchSemanticsNodes().isNotEmpty() }
            assertLandscapeControls()
            compose.onNodeWithTag("tabata-landscape").assertIsDisplayed()
            compose.onNodeWithTag("timer-ring-phase").assertTextEquals("Завершено")
        } finally {
            rotatePortrait()
            TimerService.stopAll(context)
            compose.waitUntil(5_000) { runBlocking { timers.sessionsNow().isEmpty() } }
            resetWindow()
        }
    }

    @Test
    fun exerciseNameSizesPersistAndFitOnPhoneAndTablet() {
        val store = TabataSettingsStore(context)
        val previous = store.nameSize()
        val longName = "Планка с попеременным подъёмом рук и медленным выдохом"
        store.saveNameSize(ExerciseNameSize.NORMAL)
        store.save(TabataSettings(config = TabataConfig(
            prepareSeconds = 0, workSeconds = 600, rounds = 2, roundNames = listOf("Мост", longName)
        )))
        launchTimers()
        compose.onNodeWithTag("timer-tab-tabata").performClick()
        try {
            compose.onNodeWithText("Старт").performScrollTo().performClick()
            compose.waitUntil(10_000) { hasNode("tabata-ring-exercise") }
            assertExerciseSizes(wide = false, longName = longName)
            activity.recreate()
            val setting = compose.onNodeWithTag("setting-Размер названий упражнений")
            setting.performScrollTo().assertTextEquals("Размер названий упражнений", "Максимальный")

            rotateLandscape()
            compose.waitUntil(15_000) { hasNode("timer-side-panel") }
            assertExerciseSizes(wide = true, longName = longName)
            useTabletWindow()
            compose.waitUntil(15_000) {
                var height = 0
                activity.onActivity { height = it.resources.configuration.screenHeightDp }
                height >= 700
            }
            assertExerciseSizes(wide = true, longName = longName)
            rotatePortrait()
            compose.waitUntil(15_000) { !hasNode("timer-side-panel") }
            assertExerciseSizes(wide = false, longName = longName)
        } finally {
            store.saveNameSize(previous)
            rotatePortrait()
            TimerService.stopAll(context)
            compose.waitUntil(5_000) { runBlocking { timers.sessionsNow().isEmpty() } }
            resetWindow()
        }
    }

    private fun assertExerciseSizes(wide: Boolean, longName: String) {
        val settingTag = "setting-Размер названий упражнений"
        if (wide && !hasNode(settingTag)) {
            compose.onNodeWithTag("timer-settings-toggle").performScrollTo().performClick()
        }
        val details = mutableListOf<String>()
        val sizes = ExerciseNameSize.entries.map { size ->
            compose.onNodeWithTag(settingTag).performScrollTo().performClick()
            // The dialog content is scrollable: in landscape the last choice can start
            // outside the visible area, and a blind click would hit the scrim instead.
            compose.onNodeWithTag("exercise-size-${size.key}").performScrollTo().assertIsDisplayed()
                .performClick()
            compose.onNodeWithTag(settingTag).performScrollTo()
                .assertTextEquals("Размер названий упражнений", size.title)
            val current = if (wide) "tabata-wide-current" else "tabata-ring-exercise"
            val next = if (wide) "tabata-wide-next" else "tabata-portrait-next"
            val currentLayout = exerciseLayout(current, "Мост")
            val nextLayout = exerciseLayout(next, longName)
            assertTrue("$size: next overflow ${nextLayout.hasVisualOverflow}, lines ${nextLayout.lineCount}",
                !nextLayout.hasVisualOverflow && nextLayout.lineCount <= 2)
            assertTrue("$size: current overflow", !currentLayout.hasVisualOverflow)
            val fitted = currentLayout.layoutInput.style.fontSize.value
            details += "${size.key}: ${fitted}sp, box ${currentLayout.size}, " +
                "line ${currentLayout.getLineRight(0) - currentLayout.getLineLeft(0)}px, " +
                "lines ${currentLayout.lineCount}"
            fitted
        }
        assertTrue("$details did not grow", sizes.zipWithNext().all { (before, after) -> after > before })
    }

    private fun exerciseLayout(tag: String, text: String): TextLayoutResult {
        val node = compose.onNodeWithTag(tag).performScrollTo().assertTextEquals(text)
        val layout = mutableListOf<TextLayoutResult>()
        val measure = node.fetchSemanticsNode().config[SemanticsActions.GetTextLayoutResult]
        compose.runOnIdle { assertTrue(measure.action!!.invoke(layout)) }
        return layout.single()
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
            clearTimerLog()
            compose.onNodeWithText("Старт").performScrollTo().performClick()
            compose.waitUntil(10_000) { runBlocking { timers.sessionNow(TimerKind.TABATA)?.phase == TimerPhase.WORK } }
            compose.waitUntil(5_000) { hasNode("tabata-ring-exercise") }
            val before = requireNotNull(runBlocking { timers.sessionNow(TimerKind.TABATA) })
            compose.waitUntil(5_000) { timerAudioPlays() == 1 }

            rotateLandscape()
            // Landscape windows use the two-column layout on phones too.
            compose.waitUntil(15_000) { hasNode("timer-side-panel") }
            compose.onNodeWithTag("tabata-wide-current").assertTextEquals("Приседания")
            assertTabataLandscapeLayout()
            val after = requireNotNull(runBlocking { timers.sessionNow(TimerKind.TABATA) })
            assertEquals(before.id, after.id)
            assertEquals(before.phase, after.phase)
            assertEquals(before.phaseStartedElapsedMs, after.phaseStartedElapsedMs)
            assertEquals(before.phaseDurationMs, after.phaseDurationMs)
            assertEquals(1, timerAudioPlays())
            capture("17-phone-tabata-landscape")

            rotatePortrait()
            compose.waitUntil(15_000) { !hasNode("timer-side-panel") }
            compose.onNodeWithTag("timer-ring").performScrollTo()
            compose.onNodeWithTag("tabata-ring-exercise").assertTextEquals("Приседания")
            assertEquals(before.phaseStartedElapsedMs,
                requireNotNull(runBlocking { timers.sessionNow(TimerKind.TABATA) }).phaseStartedElapsedMs)
            assertPausedRotation(TimerKind.TABATA, ::rotateLandscape, wide = true)
            assertTabataLandscapeLayout()
            rotatePortrait()

            TimerService.stopAll(context)
            compose.waitUntil(5_000) { runBlocking { timers.sessionsNow().isEmpty() } }
            clearTimerLog()
            TimerService.start(context, TimerConfig.Pomodoro(PomodoroConfig(workMinutes = 1)))
            compose.onNodeWithTag("timer-tab-pomodoro").performClick()
            compose.waitUntil(10_000) { runBlocking { timers.sessionNow(TimerKind.POMODORO) != null } }
            val pomodoroBefore = requireNotNull(runBlocking { timers.sessionNow(TimerKind.POMODORO) })
            compose.waitUntil(5_000) { timerAudioPlays() == 1 }
            rotateLandscape()
            compose.waitUntil(15_000) { hasNode("timer-side-panel") }
            val pomodoroAfter = requireNotNull(runBlocking { timers.sessionNow(TimerKind.POMODORO) })
            assertEquals(pomodoroBefore.id, pomodoroAfter.id)
            assertEquals(pomodoroBefore.phase, pomodoroAfter.phase)
            assertEquals(pomodoroBefore.phaseStartedElapsedMs, pomodoroAfter.phaseStartedElapsedMs)
            assertEquals(pomodoroBefore.phaseDurationMs, pomodoroAfter.phaseDurationMs)
            assertEquals(1, timerAudioPlays())
            assertLandscapeControls()
            capture("18-phone-pomodoro-landscape")
            assertPausedRotation(TimerKind.POMODORO, ::rotatePortrait, wide = false)
        } finally {
            rotatePortrait()
            TimerService.stopAll(context)
            compose.waitUntil(5_000) { runBlocking { timers.sessionsNow().isEmpty() } }
        }
    }

    private fun assertPausedRotation(kind: TimerKind, rotate: () -> Unit, wide: Boolean) {
        val pause = compose.onNodeWithText("Пауза")
        if (wide) pause.performScrollTo()
        pause.performClick()
        compose.waitUntil(10_000) { runBlocking { timers.sessionNow(kind)?.status == TimerStatus.PAUSED } }
        val paused = requireNotNull(runBlocking { timers.sessionNow(kind) })
        val plays = timerAudioPlays()
        rotate()
        compose.waitUntil(15_000) { hasNode("timer-side-panel") == wide }
        val resume = compose.onNodeWithText("Продолжить")
        if (!wide) resume.performScrollTo()
        resume.assertIsDisplayed()
        assertEquals(paused, runBlocking { timers.sessionNow(kind) })
        assertEquals(plays, timerAudioPlays())
    }

    @Test
    fun idleLandscapeTimerControlsMatchSettingsWidth() {
        launchTimers()
        try {
            rotateLandscape()
            compose.waitUntil(15_000) { hasNode("timer-side-panel") }
            for (tab in listOf("pomodoro", "tabata")) {
                compose.onNodeWithTag("timer-tab-$tab").performClick()
                compose.onNodeWithText("Старт").assertIsDisplayed()
                assertLandscapeControls()
                val start = compose.onNodeWithTag("timer-primary-action").fetchSemanticsNode().boundsInRoot
                val settings = compose.onNodeWithTag("timer-settings-toggle").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
                assertTrue("Start and settings must have equal left edges", kotlin.math.abs(start.left - settings.left) <= 2f)
                assertTrue("Start and settings must have equal right edges", kotlin.math.abs(start.right - settings.right) <= 2f)
                assertTrue("Start and settings must have a gap", settings.top - start.bottom >= 10 * context.resources.displayMetrics.density)
                val circle = compose.onNodeWithTag("timer-ring-circle").fetchSemanticsNode().boundsInRoot
                val panel = compose.onNodeWithTag("timer-landscape-ring-panel").fetchSemanticsNode().boundsInRoot
                val minGap = 7 * context.resources.displayMetrics.density
                assertTrue("Ring needs top clearance", circle.top - panel.top >= minGap)
                assertTrue("Ring needs bottom clearance", panel.bottom - circle.bottom >= minGap)
                assertTrue("Ring must be vertically centered", kotlin.math.abs((circle.top - panel.top) - (panel.bottom - circle.bottom)) <= 2f)
                compose.onNodeWithTag("timer-primary-action").performClick()
                compose.waitUntil(10_000) { compose.onAllNodes(hasText("Пауза")).fetchSemanticsNodes().isNotEmpty() }
                assertExpandedTimerActions()
                compose.onNodeWithTag("timer-primary-action").performClick()
                compose.waitUntil(10_000) { compose.onAllNodes(hasText("Продолжить")).fetchSemanticsNodes().isNotEmpty() }
                assertExpandedTimerActions()
                compose.onNodeWithTag("timer-reset").performClick()
                compose.waitUntil(10_000) { compose.onAllNodes(hasText("Старт")).fetchSemanticsNodes().isNotEmpty() }
            }
            rotatePortrait()
            compose.waitUntil(15_000) { !hasNode("timer-landscape-ring-panel") }
            for (tab in listOf("pomodoro", "tabata")) {
                compose.onNodeWithTag("timer-tab-$tab").performClick()
                val ring = compose.onNodeWithTag("timer-ring-circle").performScrollTo().fetchSemanticsNode().boundsInRoot
                val controls = compose.onNodeWithTag("timer-controls").fetchSemanticsNode().boundsInRoot
                assertTrue("Portrait controls remain below the ring", controls.top >= ring.bottom)
                assertTrue("Portrait has no landscape ring panel", !hasNode("timer-landscape-ring-panel"))
            }
        } finally {
            rotatePortrait()
        }
    }

    private fun assertExpandedTimerActions() {
        val reset = compose.onNodeWithTag("timer-reset").performScrollTo().fetchSemanticsNode().boundsInRoot
        val action = compose.onNodeWithTag("timer-primary-action").fetchSemanticsNode().boundsInRoot
        val controls = compose.onNodeWithTag("timer-controls").fetchSemanticsNode().boundsInRoot
        val visual = compose.onNodeWithTag("timer-reset-visual", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        val expected = 46 * context.resources.displayMetrics.density
        assertTrue("Reset visual width: ${visual.width}, expected $expected", kotlin.math.abs(visual.width - expected) <= 2f)
        assertTrue("Reset visual height: ${visual.height}, expected $expected", kotlin.math.abs(visual.height - expected) <= 2f)
        assertTrue("Reset starts at panel edge", kotlin.math.abs(reset.left - controls.left) <= 2f)
        assertTrue("Action fills remaining width", kotlin.math.abs(action.right - controls.right) <= 2f && action.left > reset.right)
    }

    private fun assertLandscapeControls() {
        compose.onNodeWithTag("timer-tab-pomodoro").assertIsDisplayed()
        compose.onNodeWithTag("timer-tab-tabata").assertIsDisplayed()
        val ring = compose.onNodeWithTag("timer-ring").fetchSemanticsNode().boundsInRoot
        val controls = compose.onNodeWithTag("timer-controls").performScrollTo().fetchSemanticsNode().boundsInRoot
        assertTrue("Ring and controls must be separated", ring.right < controls.left)
    }

    private fun assertTabataLandscapeLayout() {
        compose.onNodeWithTag("tabata-landscape").assertIsDisplayed()
        assertLandscapeControls()
        compose.onNodeWithText("Раунд 1/2 · Цикл 1/1").assertIsDisplayed()
        val ring = compose.onNodeWithTag("timer-ring").fetchSemanticsNode().boundsInRoot
        val current = compose.onNodeWithTag("tabata-wide-current").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val next = compose.onNodeWithTag("tabata-wide-next").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val controls = compose.onNodeWithTag("timer-controls").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        assertTrue(ring.right <= current.left && ring.right <= controls.left)
        assertTrue(current.bottom <= next.top && next.bottom <= controls.top)
    }

    @Test
    fun brandIconsArePackagedAndShownInTimers() {
        assertNotNull(context.getDrawable(R.mipmap.ic_launcher))
        assertNotNull(context.getDrawable(R.drawable.ic_launcher_foreground))
        assertNotNull(context.getDrawable(R.drawable.timer_pomodoro))
        assertNotNull(context.getDrawable(R.drawable.timer_tabata))
        assertNotNull(context.getDrawable(R.drawable.pockethub_logo))
        launchTimers()
        compose.onNodeWithTag("timer-glyph-pomodoro").performScrollTo().assertExists()
        compose.onNodeWithTag("timer-tab-tabata").performClick()
        compose.onNodeWithTag("timer-glyph-tabata").assertExists()
        capture("11-tabata-brand-icon")
    }

    @Test
    fun homeShowsLogoAndOutlineTimerIcons() {
        PocketHubModule.setEnabled(context, PocketHubModule.TIMERS, true)
        activity = ActivityScenario.launch(MainActivity::class.java)
        compose.onNodeWithContentDescription("Логотип PocketHub").assertExists()
        try {
            TimerService.start(
                context,
                TimerConfig.Tabata(TabataConfig(prepareSeconds = 0, workSeconds = 120, restSeconds = 30))
            )
            compose.waitUntil(10_000) { hasNode("home-tabata-icon", useUnmergedTree = true) }
            compose.onNodeWithTag("home-tabata-icon", useUnmergedTree = true).assertIsDisplayed()
            capture("14-home-outline-icons")
        } finally {
            TimerService.stopAll(context)
            compose.waitUntil(5_000) { runBlocking { timers.sessionsNow().isEmpty() } }
        }
    }

    @Test
    fun keepScreenOnFollowsRunningTimerAndItsSetting() {
        val keepOn = TimerKeepOnStore.get(context)
        // Agreed defaults: Tabata on, Pomodoro off.
        assertTrue(keepOn.enabledFor(TimerKind.TABATA))
        assertTrue(!keepOn.enabledFor(TimerKind.POMODORO))
        TabataSettingsStore(context).save(
            TabataSettings(config = TabataConfig(prepareSeconds = 0, workSeconds = 120, restSeconds = 30))
        )
        launchTimers()
        compose.onNodeWithTag("timer-tab-tabata").performClick()
        try {
            compose.onNodeWithContentDescription("Не держать экран включённым").assertExists()
            compose.onNodeWithText("Старт").performScrollTo().performClick()
            compose.waitUntil(10_000) { runBlocking { timers.sessionNow(TimerKind.TABATA)?.isRunning == true } }
            compose.waitUntil(10_000) { windowKeepsScreenOn() }

            compose.onNodeWithContentDescription("Не держать экран включённым").performClick()
            compose.waitUntil(10_000) { !windowKeepsScreenOn() }
            assertTrue(!TimerKeepOnStore.get(context).enabledFor(TimerKind.TABATA))
            compose.onNodeWithContentDescription("Держать экран включённым").performClick()
            compose.waitUntil(10_000) { windowKeepsScreenOn() }

            compose.onNodeWithText("Пауза").performScrollTo().performClick()
            compose.waitUntil(10_000) { !windowKeepsScreenOn() }
            compose.onNodeWithText("Продолжить").performScrollTo().performClick()
            compose.waitUntil(10_000) { windowKeepsScreenOn() }

            activity.moveToState(Lifecycle.State.CREATED)
            assertTrue(!windowKeepsScreenOn())
            activity.moveToState(Lifecycle.State.RESUMED)
            compose.waitUntil(10_000) { windowKeepsScreenOn() }
            compose.onNodeWithTag("timer-tab-pomodoro").performClick()
            compose.waitUntil(10_000) { !windowKeepsScreenOn() }
            compose.onNodeWithTag("timer-tab-tabata").performClick()
            compose.waitUntil(10_000) { windowKeepsScreenOn() }

            // Leaving the timers screen clears the flag even while the timer runs.
            compose.onNodeWithContentDescription("Назад").performClick()
            compose.waitUntil(10_000) { !windowKeepsScreenOn() }
            TimerService.reset(context, TimerKind.TABATA)
            compose.waitUntil(10_000) { runBlocking { timers.sessionNow(TimerKind.TABATA) == null } }
            TimerService.start(context, TimerConfig.Tabata(TabataConfig(
                prepareSeconds = 0, workSeconds = 30, restSeconds = 1, rounds = 1
            )))
            compose.waitUntil(10_000) { hasNode("home-tabata-icon", useUnmergedTree = true) }
            compose.onNodeWithText("Табата").performClick()
            compose.waitUntil(10_000) { windowKeepsScreenOn() }
            compose.onNodeWithContentDescription("Сброс").performScrollTo().performClick()
            compose.waitUntil(10_000) { !windowKeepsScreenOn() }
            TimerService.start(context, TimerConfig.Tabata(TabataConfig(
                prepareSeconds = 0, workSeconds = 3, restSeconds = 1, rounds = 1
            )))
            compose.waitUntil(10_000) { windowKeepsScreenOn() }
            compose.waitUntil(10_000) { !windowKeepsScreenOn() }
            compose.onNodeWithTag("timer-ring-phase").assertTextEquals("Завершено")
        } finally {
            TimerService.stopAll(context)
            compose.waitUntil(5_000) { runBlocking { timers.sessionsNow().isEmpty() } }
            keepOn.setEnabled(TimerKind.TABATA, true)
            keepOn.setEnabled(TimerKind.POMODORO, false)
        }
    }

    @Test
    fun durationPickersUseColumnsQuickValuesAndManualEntry() {
        TabataSettingsStore(context).save(TabataSettings(config = TabataConfig(prepareSeconds = 10)))
        launchTimers()
        compose.onNodeWithTag("timer-tab-tabata").performClick()
        try {
            compose.onNodeWithTag("setting-Работа").performScrollTo().performClick()
            compose.onNodeWithTag("duration-minutes").assertExists()
            compose.onNodeWithTag("duration-seconds").assertExists()
            assertTrue(!isImeVisible())
            capture("15-duration-picker")

            compose.onNodeWithTag("duration-minutes").performClick()
            val minutes = compose.onNodeWithTag("duration-minutes")
            minutes.performTextClearance()
            minutes.performTextInput("1")
            val seconds = compose.onNodeWithTag("duration-seconds")
            seconds.performScrollTo().performClick()
            seconds.performTextClearance()
            compose.onNodeWithText("Сохранить").assertIsNotEnabled()
            seconds.performTextInput("60")
            compose.onNodeWithText("Сохранить").assertIsNotEnabled()
            seconds.performTextClearance()
            seconds.performTextInput("0")
            compose.onNodeWithText("Сохранить").performClick()
            compose.waitUntil(5_000) { TabataSettingsStore(context).load().config.workSeconds == 60 }
            compose.onNodeWithTag("setting-Работа").assertTextEquals("Работа", "60 с")

            compose.onNodeWithTag("setting-Подготовка").performScrollTo().performClick()
            compose.onNodeWithTag("quick-0").performScrollTo().performClick()
            compose.onNodeWithText("Сохранить").performClick()
            compose.waitUntil(5_000) { TabataSettingsStore(context).load().config.prepareSeconds == 0 }
            compose.onNodeWithText("0 с").assertExists()

            compose.onNodeWithTag("setting-Раунды").performScrollTo().performClick()
            compose.onNodeWithContentDescription("Уменьшить").performClick()
            compose.onNodeWithContentDescription("Уменьшить").performClick()
            compose.onNodeWithTag("value-number").assertTextEquals("6")
            compose.onNodeWithText("Сохранить").performClick()
            compose.waitUntil(5_000) { TabataSettingsStore(context).load().config.rounds == 6 }
        } finally {
            TabataSettingsStore(context).save(TabataSettings())
        }
    }

    @Test
    fun reminderTimeWheelAndDateChoicesWorkInEditor() {
        seedReminders()
        openReminders()
        compose.onNodeWithContentDescription("Добавить напоминание").performClick()
        compose.onNodeWithText("Новое напоминание").assertIsDisplayed()

        compose.onNodeWithTag("setting-Время").performScrollTo().assertIsDisplayed().performClick()
        val selectedHour = compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.Selected)
            .and(SemanticsMatcher.keyIsDefined(SemanticsProperties.TestTag)))
            .fetchSemanticsNodes().single { it.config[SemanticsProperties.Selected] &&
                it.config[SemanticsProperties.TestTag].startsWith("hour-wheel-item-") }
        val hour = selectedHour.config[SemanticsProperties.TestTag].substringAfterLast('-').toInt()
        val neighbor = if (hour == 23) 22 else hour + 1
        compose.onNodeWithTag("hour-wheel-item-$neighbor").assertIsDisplayed().performClick()
        compose.onNodeWithTag("hour-wheel-item-$neighbor").assertIsSelected()
        compose.onNodeWithTag("minute-wheel").assertIsDisplayed()
        compose.onNodeWithTag("time-manual-toggle").performClick()
        val hourField = compose.onNodeWithTag("manual-hour")
        assertEquals("%02d".format(neighbor), hourField.fetchSemanticsNode().config[SemanticsProperties.EditableText].text)
        hourField.performTextClearance()
        hourField.performTextInput("24")
        compose.onNodeWithText("Готово").assertIsNotEnabled()
        compose.onNodeWithTag("time-manual-toggle").assertIsNotEnabled()
        hourField.performTextClearance()
        hourField.performTextInput("9")
        val minuteField = compose.onNodeWithTag("manual-minute")
        minuteField.performTextClearance()
        minuteField.performTextInput("41")
        compose.onNodeWithText("Готово").performClick()
        compose.onNodeWithText("09:41").assertIsDisplayed()

        compose.onNodeWithTag("setting-Дата").performScrollTo().assertIsDisplayed().performClick()
        compose.onNodeWithTag("date-today").assertExists()
        compose.onNodeWithTag("date-tomorrow").assertExists()
        compose.onNodeWithTag("date-calendar").assertExists()
        compose.onNodeWithTag("date-tomorrow").performClick()
        compose.onNodeWithTag("picked-date").assertTextEquals(
            LocalDate.now().plusDays(1).format(java.time.format.DateTimeFormatter.ofPattern("d MMMM yyyy", java.util.Locale.forLanguageTag("ru-RU")))
        )
        compose.onNodeWithTag("date-today").performClick()
        val today = java.time.LocalDate.now().format(java.time.format.DateTimeFormatter.ofPattern("d MMMM", java.util.Locale.forLanguageTag("ru-RU")))
        compose.onNodeWithText("Готово").performClick()
        compose.onNode(hasTestTag("setting-Дата") and hasText(today, substring = true)).assertExists()
        capture("16-reminder-pickers")

        compose.onNodeWithContentDescription("Назад").performClick()
        compose.onNodeWithText("Выйти без сохранения").performClick()
    }

    private fun hasNode(tag: String, useUnmergedTree: Boolean = false) =
        compose.onAllNodes(hasTestTag(tag), useUnmergedTree).fetchSemanticsNodes().isNotEmpty()

    private fun isImeVisible(): Boolean {
        var visible = false
        activity.onActivity { screen ->
            visible = ViewCompat.getRootWindowInsets(screen.window.decorView)
                ?.isVisible(WindowInsetsCompat.Type.ime()) == true
        }
        return visible || shell("dumpsys input_method").lineSequence().any { it.trim() == "mInputShown=true" }
    }

    private fun windowKeepsScreenOn(): Boolean {
        var flag = false
        activity.onActivity { screen ->
            flag = (screen.window.attributes.flags and WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) != 0
        }
        return flag
    }

    private fun shell(command: String): String =
        ParcelFileDescriptor.AutoCloseInputStream(
            InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command)
        ).bufferedReader().use { it.readText() }

    private fun useTabletWindow() {
        shell("wm size 1200x2000")
        shell("wm density 240")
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

    private fun timerAudioPlays(): Int = timerAudioCues().size

    private fun timerAudioCues(): List<String> = Regex("AUDIO_PLAY cue=([A-Z_]+)")
        .findAll(shell("logcat -d -s PocketHubTimer:I")).map { it.groupValues[1] }.toList()

    @Test
    fun timerVolumeChannelPersistsAndIsUsedInBackground() {
        val signals = TimerSignalStore.get(context)
        val previous = signals.volumeChannel()
        PocketHubModule.setEnabled(context, PocketHubModule.TIMERS, true)
        activity = ActivityScenario.launch(MainActivity::class.java)
        try {
            compose.onNodeWithContentDescription("Настройки").performClick()
            compose.onNodeWithTag("settings-timers").performScrollTo().performClick()
            compose.onNodeWithTag("settings-timers-enabled").assertIsOn()
            val setting = compose.onNodeWithTag("timer-volume-channel")
            setting.performScrollTo().assertTextEquals("Канал громкости таймеров", "Будильник")
            setting.performClick()
            compose.onNodeWithText("Мультимедиа").performClick()
            activity.recreate()
            setting.performScrollTo().assertTextEquals("Канал громкости таймеров", "Мультимедиа")
            compose.onNodeWithContentDescription("Назад").performClick()
            compose.onNodeWithTag("settings-menu").assertIsDisplayed()
            compose.onNodeWithContentDescription("Назад").performClick()
            compose.onNodeWithText("Таймеры").performClick()
            clearTimerLog()
            TimerService.start(context, TimerConfig.Tabata(TabataConfig(
                prepareSeconds = 0, workSeconds = 7, restSeconds = 10, rounds = 2
            )))
            compose.waitUntil(5_000) { runBlocking { timers.sessionNow(TimerKind.TABATA) != null } }
            activity.moveToState(Lifecycle.State.CREATED)
            compose.waitUntil(12_000) {
                shell("logcat -d -s PocketHubTimer:I")
                    .contains("AUDIO_PLAY cue=REST_START usage=${AudioAttributes.USAGE_MEDIA}")
            }
        } finally {
            signals.setVolumeChannel(previous)
            activity.moveToState(Lifecycle.State.RESUMED)
            TimerService.stopAll(context)
            compose.waitUntil(5_000) { runBlocking { timers.sessionsNow().isEmpty() } }
        }
    }

    @Test
    fun optInTabataVoicePlaysInBackgroundAndDoesNotReplayOnWake() {
        val signals = TimerSignalStore.get(context)
        val old = signals.tabataVoiceEnabled()
        val priorSound = signals.settingsFor(TimerKind.TABATA).soundEnabled
        val power = context.getSystemService(android.os.PowerManager::class.java)
        requireNotNull(power)
        PocketHubModule.setEnabled(context, PocketHubModule.TIMERS, true)
        activity = ActivityScenario.launch(MainActivity::class.java)
        try {
            compose.onNodeWithContentDescription("Настройки").performClick()
            compose.onNodeWithTag("settings-timers").performScrollTo().performClick()
            compose.onNodeWithTag("settings-tabata-voice").performScrollTo().assertIsOff().performClick().assertIsOn()
            activity.recreate()
            compose.onNodeWithTag("settings-tabata-voice").performScrollTo().assertIsOn()
            signals.setSoundEnabled(TimerKind.TABATA, true)
            clearTimerLog()
            TimerService.start(context, TimerConfig.Tabata(TabataConfig(
                prepareSeconds = 5, workSeconds = 4, restSeconds = 4, rounds = 8
            )))
            compose.waitUntil(8_000) { shell("logcat -d -s PocketHubTimer:I").contains("TABATA_VOICE cue=WARN voice=WORK") }
            shell("input keyevent KEYCODE_SLEEP")
            compose.waitUntil(5_000) { !power.isInteractive }
            compose.waitUntil(85_000) { shell("logcat -d -s PocketHubTimer:I").contains("AUDIO_PLAY cue=COMPLETE") }
            assertTrue(!power.isInteractive)
            shell("input keyevent KEYCODE_WAKEUP")
            shell("wm dismiss-keyguard")
            compose.waitUntil(5_000) { power.isInteractive }
            val log = shell("logcat -d -s PocketHubTimer:I")
            val voices = Regex("TABATA_VOICE cue=WARN voice=(WORK|REST)").findAll(log).map { it.groupValues[1] }.toList()
            assertEquals(List(7) { listOf("WORK", "REST") }.flatten() + listOf("WORK"), voices)
            assertEquals(33, Regex("AUDIO_PLAY cue=WARN").findAll(log).count())
            assertEquals(0, Regex("AUDIO_PLAY cue=(WORK_START|REST_START|CYCLE_REST_START)").findAll(log).count())
        } finally {
            shell("input keyevent KEYCODE_WAKEUP")
            shell("wm dismiss-keyguard")
            signals.setTabataVoiceEnabled(old)
            signals.setSoundEnabled(TimerKind.TABATA, priorSound)
            TimerService.stopAll(context)
            compose.waitUntil(5_000) { runBlocking { timers.sessionsNow().isEmpty() } }
        }
    }

    private fun openExercises() = compose.onNodeWithTag("setting-Упражнения").performScrollTo().performClick()

    private fun assertExercise(round: Int, name: String) {
        val field = compose.onNodeWithTag("tabata-exercise-$round").performScrollTo()
        assertEquals(name, field.fetchSemanticsNode().config[SemanticsProperties.EditableText].text)
    }

    private fun setRoundCount(rounds: Int) {
        compose.onNodeWithTag("setting-Раунды").performScrollTo().performClick()
        compose.onNodeWithTag("value-number").performClick()
        compose.onNode(hasSetTextAction()).performTextClearance()
        compose.onNode(hasSetTextAction()).performTextInput(rounds.toString())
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
    fun countdownAndTimerStartPlayWhileTwoRemindersAreDeliveredInBackground() {
        launchTimers()
        val notifications = context.getSystemService(NotificationManager::class.java)
        val ids = listOf("ui-simultaneous-1", "ui-simultaneous-2")
        val now = LocalDateTime.now()
        val nextMinute = now.plusMinutes(1).withSecond(0).withNano(0)
        val due = ReminderDates.formatStorage(if (now.second > 50) nextMinute.plusMinutes(1) else nextMinute)
        val scheduler = ReminderScheduler(context, database.reminderDao())
        try {
            if (Build.VERSION.SDK_INT >= 31 && !scheduler.canScheduleExactly()) {
                shell("appops set ${context.packageName} SCHEDULE_EXACT_ALARM allow")
            }
            assertTrue(scheduler.canScheduleExactly())
            runBlocking {
                ids.forEach { id ->
                    reminders.save(ReminderEntity(id, id, due, "once", true, null, null))
                }
                scheduler.reconcile("ui-test")
            }
            clearTimerLog()
            TimerService.start(context, TimerConfig.Pomodoro(PomodoroConfig(workMinutes = 1)))
            TimerService.start(context, TimerConfig.Tabata(TabataConfig(prepareSeconds = 6, workSeconds = 120)))
            compose.waitUntil(5_000) { runBlocking { timers.sessionsNow().size } == 2 }
            activity.moveToState(Lifecycle.State.CREATED)
            compose.waitUntil(12_000) { timerAudioPlays() >= 5 }
            assertEquals(listOf("WORK_START", "WARN", "WARN", "WARN", "WORK_START"), timerAudioCues())
            assertTrue(shell("logcat -d -s PocketHubTimer:I")
                .contains("AUDIO_PLAY cue=WARN usage=${AudioAttributes.USAGE_ALARM}"))
            val tags = ids.map { "reminder:$it" }
            compose.waitUntil(80_000) { notifications.activeNotifications.map { it.tag }.containsAll(tags) }
            compose.waitUntil(70_000) {
                runBlocking { timers.sessionNow(TimerKind.POMODORO)?.phase == TimerPhase.REST }
            }
            compose.waitUntil(5_000) { timerAudioCues().lastOrNull() == "REST_START" }
        } finally {
            runBlocking { ids.forEach { reminders.delete(it) } }
            runBlocking { scheduler.reconcile("ui-test-cleanup") }
            ids.forEach { notifications.cancel("reminder:$it", 0) }
            activity.moveToState(Lifecycle.State.RESUMED)
            TimerService.stopAll(context)
            compose.waitUntil(5_000) { runBlocking { timers.sessionsNow().isEmpty() } }
        }
    }

    @Test
    fun editorQuickTimesStayOnThisDeviceAndCanBeClearedAndRestored() {
        val prefs = context.getSharedPreferences("reminder_editor", Context.MODE_PRIVATE)
        val before = prefs.getString("times", null)
        prefs.edit().remove("times").commit()
        try {
            activity = ActivityScenario.launch(MainActivity::class.java)
            compose.onNodeWithText("Напоминания").performClick()
            compose.onNodeWithContentDescription("Добавить напоминание").performClick()
            compose.onNodeWithText("Завтра 09:00").performScrollTo().performClick()
            compose.onNode(hasTestTag("setting-Время") and hasText("09:00")).assertExists()
            fun settings() = compose.onNodeWithContentDescription("Настроить быстрый выбор времени").performClick()
            settings()
            compose.onNodeWithContentDescription("Ниже +15 мин").performScrollTo().performClick()
            compose.onNodeWithText("Применить").performClick()
            activity.recreate()
            val first = compose.onNodeWithText("+30 мин").performScrollTo().fetchSemanticsNode().boundsInRoot
            val second = compose.onNodeWithText("+15 мин").fetchSemanticsNode().boundsInRoot
            assertTrue(first.left < second.left || first.top < second.top)
            settings()
            for (label in listOf("+15 мин", "+30 мин", "+1 час", "09:00", "12:00", "18:00", "Завтра 09:00")) {
                compose.onNodeWithContentDescription("Удалить $label").performScrollTo().performClick()
            }
            compose.onNodeWithText("Применить").performClick()
            activity.recreate()
            compose.onNodeWithText("Быстрый выбор времени").assertDoesNotExist()
            compose.onNodeWithText("+15 мин").assertDoesNotExist()
            settings()
            compose.onNodeWithText("Восстановить стандартные").performClick()
            compose.onNodeWithText("Применить").performClick()
            compose.onNodeWithText("+15 мин").performScrollTo().assertIsDisplayed()
            compose.onNodeWithText("Завтра 09:00").performScrollTo().assertIsDisplayed()
        } finally {
            prefs.edit().putString("times", before).commit()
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
            compose.onNodeWithContentDescription("Активно").assertDoesNotExist()
            activity.recreate()
            compose.onNodeWithTag("reminder-title").assertTextEquals(title)
            compose.onNodeWithContentDescription("Активно").assertDoesNotExist()
            compose.onNodeWithText("Сохранить").assertIsDisplayed().performClick()
            val savedCard = hasText(title) and reminderCard
            compose.waitUntil(5_000) { compose.onAllNodes(savedCard).fetchSemanticsNodes().isNotEmpty() }
            val saved = runBlocking { remindersDaoRow(title) }
            assertEquals("daily", saved?.repeat)
            assertEquals(true, saved?.active)

            val card = compose.onNode(savedCard)
            val edit = card.fetchSemanticsNode().config[SemanticsActions.CustomActions].single { it.label == "Изменить" }
            compose.runOnIdle { assertTrue(edit.action()) }
            compose.onNodeWithText("Редактирование серии").assertIsDisplayed()
            val active = compose.onNodeWithContentDescription("Активно")
            active.performScrollTo().assertIsDisplayed().assertIsOn().performClick()
            active.assertIsOff()
            activity.recreate()
            compose.onNodeWithContentDescription("Активно").assertIsOff()
            compose.onNodeWithTag("reminder-title").performScrollTo().performTextClearance()
            compose.onNodeWithTag("reminder-title").performTextInput(edited)
            compose.onNodeWithTag("reminder-title").performImeAction()
            compose.onNodeWithContentDescription("Назад").performClick()
            compose.onNodeWithText("Уйти без сохранения?").assertIsDisplayed()
            compose.onNodeWithText("Продолжить редактирование").performClick()
            compose.onNodeWithTag("reminder-title").assertTextEquals(edited)
            compose.onNodeWithContentDescription("Активно").assertIsOff().performScrollTo().performClick()
            compose.onNodeWithText("Сохранить").assertIsDisplayed().performClick()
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
    fun extendedReminderSchedulesCanBeCreatedEditedAndValidated() {
        val weekly = "Дни недели · UI"
        val hourly = "Тихие часы · UI"
        activity = ActivityScenario.launch(MainActivity::class.java)
        compose.onNodeWithText("Напоминания").performClick()

        fun create(title: String) {
            compose.onNodeWithContentDescription("Добавить напоминание").performClick()
            compose.onNodeWithTag("reminder-title").performTextInput(title)
            compose.onNodeWithTag("reminder-title").performImeAction()
            compose.onNodeWithTag("setting-Дата").performClick()
            compose.onNodeWithTag("date-tomorrow").performClick()
            compose.onNodeWithText("Готово").performClick()
        }

        fun repeatMenu() = compose.onNodeWithText("Повтор").performScrollTo().performClick()
        fun save() = compose.onNodeWithText("Сохранить").assertIsDisplayed().performClick()
        fun awaitCard(title: String) {
            compose.waitUntil(5_000) {
                compose.onAllNodes(hasTestTag("reminder-list")).fetchSemanticsNodes().isNotEmpty() &&
                    runBlocking { remindersDaoRow(title) != null }
            }
            compose.onNodeWithTag("reminder-list").performScrollToNode(hasText(title))
        }

        fun edit(title: String) {
            awaitCard(title)
            val card = compose.onNode(hasText(title) and SemanticsMatcher.keyIsDefined(SemanticsActions.CustomActions))
            val edit = card.fetchSemanticsNode().config[SemanticsActions.CustomActions].first { it.label == "Изменить" }
            compose.runOnIdle { assertTrue(edit.action()) }
        }

        try {
            create(weekly)
            repeatMenu()
            compose.onNodeWithText("По будням").assertExists()
            compose.onNodeWithText("По выходным").assertExists()
            compose.onNodeWithText("По выбранным дням недели").performClick()
            val names = listOf("Понедельник", "Вторник", "Среда", "Четверг", "Пятница", "Суббота", "Воскресенье")
            val tomorrow = names[LocalDate.now().plusDays(1).dayOfWeek.value - 1]
            compose.onNodeWithContentDescription(tomorrow).performScrollTo().assertIsSelected().performClick()
            save()
            compose.onNodeWithText("Выберите хотя бы один день недели").assertExists()
            compose.onNodeWithContentDescription("Понедельник").performScrollTo().performClick()
            compose.onNodeWithContentDescription("Воскресенье").performScrollTo().performClick()
            save()
            edit(weekly)
            compose.onNodeWithContentDescription("Воскресенье").performScrollTo().assertIsSelected().performClick()
            compose.onNodeWithContentDescription("Назад").performClick()
            compose.onNodeWithText("Продолжить редактирование").performClick()
            save()
            awaitCard(weekly)
            assertEquals(1, runBlocking { remindersDaoRow(weekly)?.repeatWeekdays })

            create(hourly)
            repeatMenu()
            compose.onNodeWithText("Каждый час").performClick()
            compose.onNodeWithText("1 час").performScrollTo().assertIsDisplayed()
            compose.onNodeWithContentDescription("Тихие часы").assertIsOff()
            compose.onNodeWithContentDescription("Тихие часы").performScrollTo().performClick()
            save()
            edit(hourly)
            compose.onNodeWithContentDescription("Тихие часы").performScrollTo().assertIsOn()
            compose.onNodeWithText("Конец", substring = true).performScrollTo().performClick()
            compose.onNodeWithTag("time-manual-toggle").performClick()
            compose.onNodeWithTag("manual-minute").assertDoesNotExist()
            compose.onNodeWithTag("manual-hour").performTextClearance()
            compose.onNodeWithTag("manual-hour").performTextInput("22")
            compose.onNodeWithText("Готово").performClick()
            save()
            compose.onNodeWithText("Начало и конец тихих часов должны различаться").assertExists()
            compose.onNodeWithText("Конец", substring = true).performScrollTo().performClick()
            compose.onNodeWithTag("time-manual-toggle").performClick()
            compose.onNodeWithTag("manual-hour").performTextClearance()
            compose.onNodeWithTag("manual-hour").performTextInput("7")
            compose.onNodeWithText("Готово").performClick()
            save()
            awaitCard(hourly)
            val saved = runBlocking { remindersDaoRow(hourly) }
            assertEquals(22, saved?.quietStartHour)
            assertEquals(7, saved?.quietEndHour)
            compose.onNodeWithText("Тихие часы 22:00–07:00", substring = true).assertDoesNotExist()
            assertEquals(1, saved?.hourInterval)
            compose.onNodeWithText("Каждый час", substring = true, useUnmergedTree = true).assertIsDisplayed()
            edit(hourly)
            compose.onNodeWithContentDescription("Тихие часы").performScrollTo().assertIsOn()
            compose.onNode(hasText("Начало") and hasText("22:00")).performScrollTo().assertIsDisplayed()
            compose.onNode(hasText("Конец (след. день)") and hasText("07:00")).performScrollTo().assertIsDisplayed()
            compose.onNodeWithContentDescription("Назад").performClick()
        } finally {
            runBlocking {
                for (title in listOf(weekly, hourly)) remindersDaoRow(title)?.let { reminders.delete(it.id) }
                ReminderScheduler(context, database.reminderDao()).reconcile("ui-test-cleanup")
            }
        }
    }

    @Test
    fun deliveredOnceReminderCanBeExplicitlyDisabledInTheEditor() {
        val reminder = ReminderEntity(
            "ui-delivered-once", "Доставлено · UI", "2026-11-16T09:00:00", "once", false, null, null,
            lastHandledLocal = "2026-11-16T09:00:00", explicitlyActive = true
        )
        runBlocking { kotlinx.coroutines.withTimeout(10_000) { reminders.save(reminder) } }
        android.util.Log.i("OccurrenceUiTrace", "seeded delivered once")
        try {
            activity = ActivityScenario.launch(MainActivity::class.java)
            compose.onNodeWithText("Напоминания").performClick()
            android.util.Log.i("OccurrenceUiTrace", "opened reminders")
            compose.waitUntil(5_000) { compose.onAllNodes(hasText(reminder.title)).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("reminder-list").performScrollToNode(hasText(reminder.title))
            compose.onNodeWithContentDescription("Активно: ${reminder.title}").assertDoesNotExist()
            compose.onNodeWithTag("reminder-disabled-group").assertDoesNotExist()
            val card = compose.onNode(hasText(reminder.title) and SemanticsMatcher.keyIsDefined(SemanticsActions.CustomActions))
            val edit = card.fetchSemanticsNode().config[SemanticsActions.CustomActions].first { it.label == "Изменить" }
            compose.runOnIdle { assertTrue(edit.action()) }
            android.util.Log.i("OccurrenceUiTrace", "opened editor")
            val active = compose.onNodeWithContentDescription("Активно")
            active.performScrollTo().assertIsOn().performClick()
            active.assertIsOff()
            compose.onNodeWithText("Сохранить").assertIsDisplayed().performClick()
            android.util.Log.i("OccurrenceUiTrace", "clicked save")
            // Wait for the actual UI save to finish, letting Compose advance frames.
            // Do not block the UI polling predicate on database work.
            compose.waitUntil(10_000) {
                compose.onAllNodes(hasTestTag("reminder-card-${reminder.id}")).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithTag("reminder-disabled-group").assertIsDisplayed()
            compose.onNodeWithTag("reminder-menu-${reminder.id}").performClick()
            compose.onNodeWithText("Включить").assertIsDisplayed()
            android.util.Log.i("OccurrenceUiTrace", "editor closed and switch disabled")
            assertEquals(reminder.copy(explicitlyActive = false), runBlocking(kotlinx.coroutines.Dispatchers.IO) {
                kotlinx.coroutines.withTimeout(5_000) { database.reminderDao().getById(reminder.id) }
            })
            android.util.Log.i("OccurrenceUiTrace", "persisted row verified")
        } finally {
            runBlocking(kotlinx.coroutines.Dispatchers.IO) {
                kotlinx.coroutines.withTimeout(10_000) { reminders.delete(reminder.id) }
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
            row(card).performTouchInput { longClick() }
            compose.onNodeWithText("Редактировать").assertIsDisplayed()
            compose.onNodeWithText("Удалить").assertIsDisplayed()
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
        val directoryName = InstrumentationRegistry.getArguments().getString("screenshotDirectory") ?: "screenshots"
        val directory = requireNotNull(context.getExternalFilesDir(directoryName))
        try {
            File(directory, "$name.png").outputStream().use { output ->
                check(screenshot.compress(Bitmap.CompressFormat.PNG, 100, output))
            }
        } finally {
            screenshot.recycle()
        }
    }

    @Test
    fun settingsIndexOpensBackupAndSystemBackReturnsToIndexBeforeHome() {
        activity = ActivityScenario.launch(MainActivity::class.java)
        compose.onNodeWithContentDescription("Настройки").performClick()
        listOf("reminders", "sync", "timers", "about").forEach { section ->
            compose.onNodeWithTag("settings-$section").performScrollTo().assertIsDisplayed()
        }
        compose.onNodeWithTag("sync-folder").assertDoesNotExist()
        compose.onNodeWithTag("timer-volume-channel").assertDoesNotExist()
        compose.onNodeWithTag("snooze-intervals").assertDoesNotExist()
        compose.onNodeWithTag("settings-version").assertDoesNotExist()
        capture("settings-sections")
        compose.onNodeWithTag("settings-about").performClick()
        compose.onNodeWithTag("settings-version").assertIsDisplayed()
        compose.onNodeWithText("Экспортировать данные").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Импортировать данные").performScrollTo().assertIsDisplayed()
        activity.onActivity { it.onBackPressedDispatcher.onBackPressed() }
        compose.onNodeWithTag("settings-menu").assertIsDisplayed()
        compose.onNodeWithText("Импортировать данные").assertDoesNotExist()
        compose.onNodeWithContentDescription("Назад").performClick()
        compose.onNodeWithContentDescription("Настройки").assertIsDisplayed()
    }

    @Test
    fun aboutOffersManualCheckAtTheTopEvenWithNoPendingUpdate() {
        // Debug builds have no production updater. Exercise the release controls
        // with an in-memory feed, without requesting an APK or using the network.
        val feed = context.getSharedPreferences("update_feed", Context.MODE_PRIVATE)
        val previous = feed.getString("json", null)
        val version = "1.2.3"
        val controller = UpdateController(context, requireNotNull(ReleaseVersion.parse(version)),
            client = UpdateClient { """{"schema":1,"repository":"mishakov1c/PocketHub","releases":[]}""" })
        val automatic = controller.preferences.automaticCheck
        try {
            openUpdateSettings(version, controller)
            compose.onNodeWithText("Текущая версия: $version").assertIsDisplayed()
            compose.onNodeWithText("Проверить обновления").assertIsDisplayed().performClick()
            val current = "Установлена актуальная версия для выбранного канала."
            compose.waitUntil(5_000) { compose.onAllNodes(hasText(current)).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("update-check").assertIsDisplayed()
            compose.onNodeWithText("Проверять обновления при запуске").assertExists()
            compose.onNodeWithText("Получать бета-версии").assertExists()
            assertEquals(automatic, controller.preferences.automaticCheck)
        } finally {
            feed.edit().putString("json", previous).commit()
        }
    }

    @Test
    fun aboutFormatsReleaseNotesFromCatalogAndCacheAndKeepsDownloadReachable() {
        val feed = context.getSharedPreferences("update_feed", Context.MODE_PRIVATE)
        val previous = feed.getString("json", null)
        val version = "0.50.0-beta.7"
        val target = "0.50.0-beta.8"
        val notes = buildString {
            appendLine("### Русский")
            appendLine("# PocketHub $target")
            appendLine()
            appendLine("## Что изменилось")
            appendLine("- **Напоминания:** настройка интервалов")
            appendLine("* Таймеры и звук")
            appendLine("1. Установите обновление поверх прежней версии.")
            repeat(24) { appendLine("- Дополнительный пункт $it") }
            appendLine()
            appendLine("### English")
            appendLine("- English-only release-note probe")
        }
        val catalog = availableUpdateCatalog(target, notes)
        var checks = 0
        val controller = UpdateController(context, requireNotNull(ReleaseVersion.parse(version)),
            client = UpdateClient { if (++checks == 1) catalog else throw IOException("offline") },
            fetchApk = { _, _, _ -> throw IOException("test download") })
        val beta = controller.preferences.includeBeta
        try {
            controller.preferences.includeBeta = true
            // The system is English, but the About screen itself is still Russian.
            openUpdateSettings(version, controller, uiConfigurationLocale = Locale.US)
            compose.onNodeWithTag("update-check").performClick()
            val title = "PocketHub $target"
            compose.waitUntil(5_000) { compose.onAllNodes(hasText(title)).fetchSemanticsNodes().isNotEmpty() }
            val heading = SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading)
            compose.onNode(hasText(title) and heading).performScrollTo().assertIsDisplayed()
            compose.onNode(hasText("Что изменилось") and heading).performScrollTo().assertIsDisplayed()
            val item = "• Напоминания: настройка интервалов"
            val text = compose.onNodeWithText(item).performScrollTo().assertIsDisplayed()
                .fetchSemanticsNode().config[SemanticsProperties.Text].single()
            assertTrue(text.spanStyles.any {
                it.item.fontWeight == FontWeight.Bold && text.text.substring(it.start, it.end) == "Напоминания:"
            })
            compose.onNodeWithText("• Таймеры и звук").performScrollTo().assertIsDisplayed()
            compose.onNodeWithText("1. Установите обновление поверх прежней версии.").performScrollTo().assertIsDisplayed()
            compose.onNodeWithText("English").assertDoesNotExist()
            compose.onNodeWithText("• English-only release-note probe").assertDoesNotExist()
            assertTrue(feed.getString("json", null).orEmpty().contains("English-only release-note probe"))
            capture("settings-update-notes")
            compose.onNodeWithText("Скачать APK").performScrollTo().assertIsDisplayed()

            // A second manual check is offline. The cached body must use exactly the same renderer.
            compose.onNodeWithTag("update-check").performScrollTo().performClick()
            val offline = "Сохранённые данные. Актуальность не подтверждена."
            compose.waitUntil(5_000) { compose.onAllNodes(hasText(offline)).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText(item).performScrollTo().assertIsDisplayed()
            compose.onNodeWithText("English").assertDoesNotExist()
            compose.onNodeWithText("• English-only release-note probe").assertDoesNotExist()
            compose.onNodeWithText("Скачать APK").performScrollTo().assertIsDisplayed().performClick()
            compose.waitUntil(5_000) { compose.onAllNodes(hasText("Скачать заново")).fetchSemanticsNodes().isNotEmpty() }
        } finally {
            controller.preferences.includeBeta = beta
            feed.edit().putString("json", previous).commit()
        }
    }

    @Test
    fun aboutExplainsMissingRussianNotesWithoutSubstitutingEnglish() {
        val feed = context.getSharedPreferences("update_feed", Context.MODE_PRIVATE)
        val previous = feed.getString("json", null)
        val version = "0.50.0-beta.7"
        val target = "0.50.0-beta.8"
        val catalog = availableUpdateCatalog(target, "### English\n- Foreign notes")
        val controller = UpdateController(context, requireNotNull(ReleaseVersion.parse(version)),
            client = UpdateClient { catalog })
        val beta = controller.preferences.includeBeta
        try {
            controller.preferences.includeBeta = true
            openUpdateSettings(version, controller)
            compose.onNodeWithTag("update-check").performClick()
            val unavailable = "Заметки на русском недоступны."
            compose.waitUntil(5_000) { compose.onAllNodes(hasText(unavailable)).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText(unavailable).performScrollTo().assertIsDisplayed()
            compose.onNodeWithText("• Foreign notes").assertDoesNotExist()
            compose.onNodeWithText("Скачать APK").performScrollTo().assertIsDisplayed()
        } finally {
            controller.preferences.includeBeta = beta
            feed.edit().putString("json", previous).commit()
        }
    }

    private fun availableUpdateCatalog(target: String, notes: String): String {
        val body = org.json.JSONObject.quote(notes)
        val digest = "d".repeat(64)
        return """
            {"schema":1,"repository":"mishakov1c/PocketHub","releases":[{
              "tag_name":"v$target","draft":false,"prerelease":true,"body":$body,"assets":[{
                "name":"PocketHub-$target.apk",
                "browser_download_url":"https://github.com/mishakov1c/PocketHub/releases/download/v$target/PocketHub-$target.apk",
                "size":1000,"digest":"sha256:$digest"
              }]
            }]}
        """.trimIndent()
    }

    private fun openUpdateSettings(
        version: String,
        controller: UpdateController,
        uiConfigurationLocale: Locale? = null
    ) {
        val scheduler = ReminderScheduler(context, database.reminderDao(), database.occurrenceDao())
        activity = ActivityScenario.launch(MainActivity::class.java)
        activity.onActivity { host ->
            val configured = uiConfigurationLocale?.let {
                host.createConfigurationContext(Configuration(host.resources.configuration).apply { setLocale(it) })
            }
            host.setContent {
                val settings: @Composable () -> Unit = {
                    PocketHubTheme {
                        SettingsScreen(
                            onBack = {}, scheduler = scheduler, versionName = version, updates = controller,
                            permissionRevision = 0, timersEnabled = false, activeTimerCount = 0,
                            onTimersEnabledChange = {}, onDataRestored = {}
                        )
                    }
                }
                if (configured == null) settings()
                else CompositionLocalProvider(
                    LocalContext provides configured,
                    LocalConfiguration provides configured.resources.configuration,
                    // The language fixture supplies a configured Context rather than
                    // the host Activity. Keep the real BackupPanel's launcher owner.
                    LocalActivityResultRegistryOwner provides host,
                    content = settings
                )
            }
        }
        compose.onNodeWithTag("settings-about").performScrollTo().performClick()
    }

    @Test
    fun settingsSyncSummaryShowsOnlyProviderAndLiveActionableConflicts() {
        resetSyncState()
        val dao = database.syncDao()
        val item = ReminderEntity("settings-series", "Прогулка", "2026-12-13T08:00:00", "daily", true, null, null)
        val conflict = SeriesConflictSnapshot(
            item.id, SeriesConflictCodec.DELETE, ReminderSyncCodec.encode(item), null, 10L, "pc", 5L, "phone", 1L
        )
        fun expect(label: String) {
            compose.waitUntil(5_000) { compose.onAllNodes(hasText(label)).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("settings-sync").assertTextEquals("Синхронизация", label)
        }
        try {
            // No credentials are needed to render the provider on the settings index.
            syncPreferences().edit().putString("provider", "mail").commit()
            runBlocking {
                dao.bindConnection(dev.mishakov.pockethub.sync.SyncConnectionEntity(spaceId = "test-space"))
                dao.saveRecord(SyncRecordEntity(ReminderSyncCollections.LOCAL_CONFLICT, "bad", 1L, "pc", "{}", 1))
            }
            activity = ActivityScenario.launch(MainActivity::class.java)
            compose.onNodeWithContentDescription("Настройки").performClick()
            expect("Облако Mail.ru")
            runBlocking {
                dao.saveRecord(SyncRecordEntity(
                    ReminderSyncCollections.LOCAL_SERIES_CONFLICT, item.id, 10L, "pc",
                    SeriesConflictCodec.encode(conflict), 1
                ))
            }
            expect("Облако Mail.ru · 1 конфликт")
            runBlocking { dao.deleteRecord(ReminderSyncCollections.LOCAL_SERIES_CONFLICT, item.id) }
            expect("Облако Mail.ru")
        } finally {
            resetSyncState()
        }
    }

    @Test
    fun syncPanelOffersPreviewWithoutAutomaticCredentials() {
        openSyncPanel()
        compose.onNodeWithText("Синхронизация напоминаний").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Проверить и показать объединение").assertExists()
        compose.onNodeWithText("Провайдер: WebDAV").assertExists()
    }

    @Test
    fun syncPanelCanDeferOneConflictAndInspectAnotherWithoutChangingEither() {
        resetSyncState()
        try {
            runBlocking {
                listOf("Книга", "Прогулка").forEachIndexed { index, title ->
                    val id = "series-$index"
                    val item = ReminderEntity(id, title, "2026-12-13T08:00:00", "daily", true, null, null)
                    val conflict = SeriesConflictSnapshot(
                        id, SeriesConflictCodec.DELETE, ReminderSyncCodec.encode(item), null,
                        10L, "pc", 5L, "phone", 1L
                    )
                    database.syncDao().saveRecord(SyncRecordEntity(
                        ReminderSyncCollections.LOCAL_SERIES_CONFLICT, id, 10L, "pc",
                        SeriesConflictCodec.encode(conflict), 1
                    ))
                }
            }
            openSyncPanel()
            compose.waitUntil(10_000) {
                compose.onAllNodes(hasTestTag("sync-conflict-open")).fetchSemanticsNodes().isNotEmpty()
            }
            for (title in listOf("Книга", "Прогулка")) {
                compose.onNodeWithTag("sync-conflict-open").performScrollTo().performClick()
                compose.onNodeWithText("Выберите конфликт").assertIsDisplayed()
                compose.onNodeWithText(title).performClick()
                compose.onNodeWithText(title).assertIsDisplayed()
                compose.onNodeWithTag("sync-conflict-keep").assertTextContains("На этом устройстве")
                compose.onNodeWithText("Решить позже").performScrollTo().assertIsDisplayed().performClick()
            }
            assertEquals(2, runBlocking { database.syncDao().seriesConflicts().size })
        } finally {
            resetSyncState()
        }
    }

    @Test
    fun syncPanelRejectsBadCredentialsWithoutSaving() {
        val fake = FakeSyncStore().apply { failNextList = true }
        SyncPanelTestHooks.storeFactory = { fake }
        resetSyncState()
        try {
            openSyncPanel()
            configureWebDav()
            compose.onNodeWithTag("sync-preview").performScrollTo().performClick()
            compose.waitUntil(10_000) {
                compose.onAllNodes(
                    hasText("Не удалось проверить облако", substring = true)
                ).fetchSemanticsNodes().isNotEmpty()
            }
            assertEquals(0, syncConnectionCount())
            assertEquals(0, fake.files.size)
            assertTrue(syncPreferences().all.isEmpty())
        } finally {
            SyncPanelTestHooks.storeFactory = null
            resetSyncState()
        }
    }

    @Test
    fun syncPanelCancelPreviewDoesNotMergeOrConnect() {
        val fake = FakeSyncStore()
        SyncPanelTestHooks.storeFactory = { fake }
        resetSyncState()
        try {
            openSyncPanel()
            configureWebDav()
            compose.onNodeWithTag("sync-preview").performScrollTo().performClick()
            compose.waitUntil(10_000) {
                compose.onAllNodes(hasText("Первая синхронизация")).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithTag("sync-cancel").performClick()
            compose.waitUntil(5_000) {
                compose.onAllNodes(hasText("Первая синхронизация")).fetchSemanticsNodes().isEmpty()
            }
            assertEquals(0, syncConnectionCount())
            assertTrue(fake.files.isEmpty())
        } finally {
            SyncPanelTestHooks.storeFactory = null
            resetSyncState()
        }
    }

    @Test
    fun syncPanelRecoversAfterNetworkFailureFollowingConfirmation() {
        val fake = FakeSyncStore()
        SyncPanelTestHooks.storeFactory = { fake }
        resetSyncState()
        val stats = SyncHealth.prefs(context)
        val wasAutomatic = SyncHealth.enabled(context)
        dev.mishakov.pockethub.sync.ReminderSyncJob.setEnabled(context, false)
        stats.edit().clear().putBoolean(SyncHealth.AUTO, false).commit()
        // Force a real upload after binding, independent of whether the
        // current device already contains reminders to bootstrap.
        runBlocking {
            reminders.save(ReminderEntity("ui-fixture-1", "Проверка обмена", "2099-12-01T12:00:00",
                "once", false, null, null))
        }
        try {
            openSyncPanel()
            configureWebDav()
            compose.onNodeWithTag("sync-preview").performScrollTo().performClick()
            compose.waitUntil(10_000) {
                compose.onAllNodes(hasText("Первая синхронизация")).fetchSemanticsNodes().isNotEmpty()
            }
            fake.failUploadsAfterBinding = true
            compose.onNodeWithTag("sync-confirm").assertIsEnabled().performTouchInput { click() }
            try {
                compose.waitUntil(10_000) {
                    fake.refusedUploads > 0 && stats.getString(SyncHealth.LAST_RESULT, "") == "error"
                }
            } catch (timeout: androidx.compose.ui.test.ComposeTimeoutException) {
                val outcome = stats.getString(SyncHealth.LAST_RESULT, "")
                val step = stats.getString(SyncHealth.ERROR_STAGE, "")
                val safeFeedback = compose.onAllNodes(hasTestTag("sync-message"), useUnmergedTree = true)
                    .fetchSemanticsNodes().map { if (it.config.contains(SemanticsProperties.Text)) it.config[SemanticsProperties.Text] else emptyList() }
                throw AssertionError("First exchange: marker=${fake.markerCreated}, refused=${fake.refusedUploads}, " +
                    "binding=${syncConnectionCount()}, result=$outcome, stage=$step, feedback=$safeFeedback", timeout)
            }
            assertEquals("UPLOAD", stats.getString(SyncHealth.ERROR_STAGE, ""))
            assertEquals(1, syncConnectionCount())
            assertTrue(fake.markerCreated)
            assertTrue("The confirmed outgoing write must fail", fake.refusedUploads > 0)
            compose.onNodeWithTag("sync-now").performScrollTo().assertIsDisplayed()
            compose.onNodeWithTag("sync-times").assertExists()
            compose.onNodeWithTag("sync-status").performScrollTo().assertIsDisplayed()
                .assertTextEquals("Ошибка отправки")
            assertTrue(runBlocking { database.syncDao().outboxSize() } > 0L)
            capture("01-sync-error")
            compose.onNodeWithTag("sync-diagnostics-toggle").performScrollTo().performClick()
            compose.onNodeWithTag("sync-exchange-details").performScrollTo().assertIsDisplayed()
            compose.onNodeWithTag("sync-save").performScrollTo().assertIsDisplayed()
            capture("05-sync-error-details")
            compose.onNodeWithTag("sync-diagnostics-toggle").performScrollTo().performClick()
            compose.onNodeWithTag("sync-auto").assertExists()
            compose.onNodeWithTag("sync-folder").assertDoesNotExist()
            compose.onNodeWithTag("sync-background-times").assertDoesNotExist()
            compose.onNodeWithTag("sync-config-toggle").performScrollTo().performClick()
            compose.onNodeWithTag("sync-folder").performScrollTo().assertIsDisplayed().assertIsNotEnabled()
            compose.onNodeWithTag("sync-detach").performScrollTo().assertIsDisplayed()
            compose.onNodeWithTag("sync-config-toggle").performScrollTo().performClick()
            compose.onNodeWithTag("sync-diagnostics-toggle").performScrollTo().performClick()
            compose.onNodeWithTag("sync-background-times").performScrollTo().assertIsDisplayed()

            fake.failUploadsAfterBinding = false
            compose.onNodeWithTag("sync-now").performScrollTo().performClick()
            compose.waitUntil(10_000) {
                stats.getString(SyncHealth.LAST_RESULT, "") == "OK" &&
                    compose.onAllNodes(hasText("Последний успешный обмен с облаком (полный)", substring = true))
                        .fetchSemanticsNodes().isNotEmpty()
            }
            assertEquals(1, syncConnectionCount())
            compose.onNodeWithTag("sync-status").performScrollTo().assertIsDisplayed()
            compose.onAllNodes(hasText("Облако подключено, обмен не завершён", substring = true))
                .assertCountEquals(0)
            assertEquals(0L, runBlocking { database.syncDao().outboxSize() })
            compose.onNodeWithTag("sync-diagnostics-toggle").performScrollTo().performClick()
            compose.onNodeWithTag("sync-status").performScrollTo().assertIsDisplayed()
            compose.onNodeWithText("Последний успешный обмен с облаком (полный)", substring = true)
                .performScrollTo().assertIsDisplayed()
            capture("02-sync-complete")
            compose.onNodeWithTag("sync-diagnostics-toggle").performScrollTo().performClick()
            compose.onNodeWithTag("sync-exchange-details").performScrollTo().assertIsDisplayed()
            compose.waitUntil(10_000) { compose.onAllNodes(hasTestTag("sync-operation")).fetchSemanticsNodes().size >= 2 }
            val entries = compose.onAllNodes(hasTestTag("sync-operation"))
            entries[0].performScrollTo().performClick()
            entries[1].performScrollTo().performClick()
            compose.onAllNodes(hasTestTag("sync-operation-details"), useUnmergedTree = true).assertCountEquals(2)
            entries[0].performScrollTo().performClick()
            compose.onAllNodes(hasTestTag("sync-operation-details"), useUnmergedTree = true).assertCountEquals(1)
            compose.onNodeWithTag("sync-save").performScrollTo().assertIsDisplayed()
            compose.onNodeWithTag("sync-copy").assertIsDisplayed()
            capture("03-sync-details")
            val snapshot = runBlocking(Dispatchers.IO) {
                dev.mishakov.pockethub.notifications.deliveryReport(context).export()
            }
            val file = File.createTempFile("sync", ".txt", context.cacheDir)
            try {
                dev.mishakov.pockethub.ui.settings.saveSyncReport(context, android.net.Uri.fromFile(file), snapshot)
                assertEquals(snapshot.fullText, file.readText())
                assertTrue("cloud.example.test" !in snapshot.fullText && "secret" !in snapshot.fullText)
            } finally { file.delete() }
            compose.onNodeWithTag("sync-delivery-report").performScrollTo().performClick()
            compose.onNodeWithTag("delivery-toggle").performClick()
            compose.waitUntil(10_000) {
                compose.onAllNodes(hasText("из кеша", substring = true)).fetchSemanticsNodes().isNotEmpty()
            }
            capture("04-sync-journal")
        } finally {
            SyncPanelTestHooks.storeFactory = null
            if (::activity.isInitialized) activity.close()
            resetSyncState()
            stats.edit().clear().putBoolean(SyncHealth.AUTO, wasAutomatic).commit()
        }
    }

    @Test
    fun homeConflictsTrackRoomAndOpenTheResolverWithoutSettings() {
        resetSyncState()
        val dao = database.syncDao()
        val tag = "home-sync-conflicts"
        val item = ReminderEntity("home-series", "Прогулка", "2026-12-13T08:00:00", "daily", true, null, null)
        val series = SeriesConflictSnapshot(
            item.id, SeriesConflictCodec.DELETE, ReminderSyncCodec.encode(item), null, 10L, "pc", 5L, "phone", 1L
        )
        val id = ReminderOccurrenceIdentity.id(item.id, requireNotNull(ReminderDates.parseStorage(item.dueLocal!!)))
        val action = ReminderOccurrenceEntity(id, item.id, item.dueLocal!!, "completed", item.dueLocal!!)
        val conflict = SyncConflictSnapshot(
            id, ReminderOccurrenceCodec.encode(action), 6L, "phone",
            ReminderOccurrenceCodec.encode(action.copy(state = "skipped", effectiveLocal = null)), 11L, "pc", 1L
        )
        fun open(label: String) {
            compose.waitUntil(10_000) { compose.onAllNodes(hasText(label)).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag(tag).performScrollTo().assertTextEquals(label).performClick()
            compose.onNodeWithTag("sync-folder").assertDoesNotExist()
        }
        try {
            activity = ActivityScenario.launch(MainActivity::class.java)
            compose.onNodeWithTag(tag).assertDoesNotExist()
            runBlocking {
                // A malformed local entry must not inflate the count or open an empty chooser.
                dao.saveRecord(SyncRecordEntity(ReminderSyncCollections.LOCAL_CONFLICT, "bad", 1L, "pc", "{}", 1))
                dao.saveRecord(SyncRecordEntity(
                    ReminderSyncCollections.LOCAL_SERIES_CONFLICT, item.id, 10L, "pc", SeriesConflictCodec.encode(series), 1
                ))
            }
            open("1 конфликт синхронизации")
            compose.onNodeWithText("Конфликт напоминания").assertIsDisplayed()
            compose.onNodeWithTag("sync-conflict-later").performScrollTo().performClick()

            activity.moveToState(Lifecycle.State.CREATED)
            runBlocking {
                dao.saveRecord(SyncRecordEntity(
                    ReminderSyncCollections.LOCAL_CONFLICT, id, 11L, "pc", SyncConflictCodec.encode(conflict), 1
                ))
            }
            activity.moveToState(Lifecycle.State.RESUMED)
            open("2 конфликта синхронизации")
            compose.onNodeWithText("Выберите конфликт").assertIsDisplayed()
            compose.onNodeWithText("Напоминание").performClick()
            compose.onNodeWithTag("sync-conflict-title").assertTextEquals("Напоминание").assertIsDisplayed()
            compose.onNodeWithTag("sync-conflict-keep").assertTextContains("Действие: Выполнено")
            compose.onNodeWithTag("sync-conflict-accept").assertTextContains("Действие: Пропущено")
            compose.onNodeWithTag("sync-conflict-later").performScrollTo().performClick()

            // Both choices were deferred. Another sync can clear the records while the picker is open.
            open("2 конфликта синхронизации")
            compose.onNodeWithText("Выберите конфликт").assertIsDisplayed()
            runBlocking {
                dao.deleteRecord(ReminderSyncCollections.LOCAL_CONFLICT, id)
                dao.deleteRecord(ReminderSyncCollections.LOCAL_SERIES_CONFLICT, item.id)
            }
            compose.waitUntil(10_000) { compose.onAllNodes(hasTestTag(tag)).fetchSemanticsNodes().isEmpty() }
            compose.onNodeWithText("Выберите конфликт").assertDoesNotExist()
            compose.onNodeWithTag("sync-conflict-keep").assertDoesNotExist()
            compose.onNodeWithText("Напоминания").performScrollTo().assertIsDisplayed()
        } finally {
            resetSyncState()
        }
    }

    @Test
    fun knownLegacyTerminalReviewActualHomeAndSettingsRequiresOneSelection() {
        check(context.packageName=="dev.mishakov.pockethub.release.dev")
        resetSyncState()
        val root=ReminderEntity("known-terminal-ui-root","Синтетическое дело", "2099-01-01T09:00:00","daily",true,null,null)
        val original="2026-12-20T09:00:00"
        val id=ReminderOccurrenceIdentity.id(root.id,requireNotNull(ReminderDates.parseStorage(original)))
        val known=ReminderOccurrenceEntity(id,root.id,original,"skipped")
        val payload=ReminderOccurrenceCodec.encode(known)
        val conflict=SyncConflictSnapshot(id,payload,200,"synthetic-origin",payload,200,"synthetic-origin",
            System.currentTimeMillis(),historicalVariants=emptyList(),unacceptedHistorical=true)
        fun assertSelectableAndSelect(name:String) {
            compose.onNodeWithTag("sync-conflict-title").assertTextEquals(root.title)
            compose.onNodeWithTag("sync-conflict-apply").performScrollTo().assertIsNotEnabled()
            compose.onNodeWithTag("sync-historical-closed").performScrollTo()
                .assertTextContains("Подтвердить закрытое состояние").performClick()
            compose.onNodeWithTag("sync-historical-variant-0").assertDoesNotExist()
            compose.onNodeWithTag("sync-conflict-apply").performScrollTo().assertIsEnabled()
            capture(name)
            compose.onNodeWithTag("sync-conflict-later").performScrollTo().performClick()
        }
        try {
            runBlocking {
                database.reminderDao().save(root)
                database.syncDao().saveRecord(SyncRecordEntity(ReminderSyncCollections.LOCAL_CONFLICT,id,200,"synthetic-origin",SyncConflictCodec.encode(conflict),1))
            }
            activity=ActivityScenario.launch(MainActivity::class.java)
            compose.waitUntil(10_000) { compose.onAllNodes(hasTestTag("home-sync-conflicts")).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("home-sync-conflicts").performScrollTo().performClick()
            assertSelectableAndSelect("known-terminal-home-enabled")
            compose.onNodeWithContentDescription("Настройки").performClick()
            compose.onNodeWithTag("settings-sync").performScrollTo().performClick()
            compose.waitUntil(10_000) { compose.onAllNodes(hasTestTag("sync-conflict-open")).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("sync-conflict-open").performScrollTo().performClick()
            assertSelectableAndSelect("known-terminal-settings-enabled")
            assertEquals(root,runBlocking { database.reminderDao().getById(root.id) })
            assertEquals(null,runBlocking { database.syncDao().record(ReminderSyncCollections.OCCURRENCES,id) })
        } finally {
            if (::activity.isInitialized) activity.close()
            runBlocking { database.reminderDao().delete(root.id) }
            resetSyncState()
        }
    }

    @Test
    fun historicalOccurrenceReviewIsReachableFromActualHomeAndSettings() {
        check(context.packageName=="dev.mishakov.pockethub.release.dev")
        resetSyncState()
        val root=ReminderEntity("historical-review-ui-root","Синтетическое дело", "2099-01-01T09:00:00","daily",true,null,null)
        val original="2026-12-20T09:00:00"
        val id=ReminderOccurrenceIdentity.id(root.id,requireNotNull(ReminderDates.parseStorage(original)))
        val local=ReminderOccurrenceEntity(id,root.id,original,"skipped")
        val move=local.copy(state="moved",effectiveLocal="2026-12-20T11:00:00")
        val snooze=local.copy(state="snoozed",effectiveLocal="2026-12-20T09:30:00")
        fun variant(action:ReminderOccurrenceEntity,counter:Long,writer:String)=
            dev.mishakov.pockethub.sync.HistoricalOccurrenceVariant(ReminderOccurrenceCodec.encode(action),counter,writer,1)
        val variants=listOf(variant(move,20,"synthetic-a"),variant(snooze,21,"synthetic-b"))
        val conflict=SyncConflictSnapshot(id,ReminderOccurrenceCodec.encode(local),50,"synthetic-accepted",
            variants.first().payload,20,"synthetic-a",System.currentTimeMillis(),historicalVariants=variants)
        try {
            runBlocking {
                database.reminderDao().save(root)
                database.syncDao().saveRecord(SyncRecordEntity(ReminderSyncCollections.LOCAL_CONFLICT,id,20,"synthetic-a",SyncConflictCodec.encode(conflict),1))
            }
            activity=ActivityScenario.launch(MainActivity::class.java)
            compose.waitUntil(10_000) { compose.onAllNodes(hasTestTag("home-sync-conflicts")).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("home-sync-conflicts").performScrollTo().assertTextContains("Обмен: прежние срабатывания требуют проверки (1)").performClick()
            compose.onNodeWithText("Прежнее срабатывание требует проверки").assertIsDisplayed()
            compose.onNodeWithTag("sync-conflict-title").assertTextEquals(root.title)
            capture("historical-review-home-entry")
            compose.onNodeWithTag("sync-historical-variant-1").performScrollTo().assertTextContains("Действие: Отложено")
            compose.onNodeWithTag("sync-conflict-later").performScrollTo().performClick()
            compose.onNodeWithContentDescription("Настройки").performClick()
            compose.onNodeWithTag("settings-sync").performScrollTo().performClick()
            compose.waitUntil(10_000) { compose.onAllNodes(hasTestTag("sync-conflict-open")).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("sync-conflict-count").performScrollTo().assertTextContains("Прежние срабатывания требуют проверки: 1.")
            compose.onNodeWithTag("sync-conflict-open").performScrollTo().performClick()
            compose.onNodeWithTag("sync-conflict-title").assertTextEquals(root.title)
            capture("historical-review-settings-entry")
            compose.onNodeWithTag("sync-historical-variant-0").performScrollTo().assertTextContains("Действие: Перенесено")
            compose.onNodeWithTag("sync-conflict-later").performScrollTo().performClick()
            assertEquals(root,runBlocking { database.reminderDao().getById(root.id) })
        } finally {
            if (::activity.isInitialized) activity.close()
            runBlocking { database.reminderDao().delete(root.id) }
            resetSyncState()
        }
    }

    @Test
    fun homeChoiceClosesBeforeItsUploadAndShowsPendingThenSentWithAutoOff() {
        resetSyncState()
        val fake = FakeSyncStore()
        SyncPanelTestHooks.storeFactory = { fake }
        val health = SyncHealth.prefs(context)
        val auto = SyncHealth.enabled(context)
        health.edit().putBoolean(SyncHealth.AUTO, false).commit()
        val source = AndroidSyncConfigSource(context)
        val peer = Room.inMemoryDatabaseBuilder(context, ReminderDatabase::class.java).build()
        val owner = ReminderCloudSync(context, database, source, scheduleDelivery = { true }) { fake }
        val remote = BoundReminderSyncSession(peer, fake)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val choice = ReminderEntity("ui-resolution", "Синтетический конфликт", "2099-12-13T08:00:00", "daily", true, null, null)
        val actionId = ReminderOccurrenceIdentity.id(choice.id, requireNotNull(ReminderDates.parseStorage(choice.dueLocal!!)))
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val checkStarted = CompletableDeferred<Unit>()
        val allowCheck = CompletableDeferred<Unit>()
        try {
            runBlocking {
                source.save(SyncConfig(SyncProvider.WEBDAV, "https://fixture.example.test/", "fixture", "fixture"))
                remote.confirmFirstSync(remote.prepareFirstSync())
                owner.confirmFirstSync(owner.prepareFirstSync())
                SyncJournal(peer).recordLocal(ReminderSyncCollections.REMINDERS, choice.id) {
                    peer.reminderDao().save(choice)
                    ReminderSyncCodec.encode(choice)
                }
                remote.synchronize(); owner.synchronize()
                suspend fun action(db: ReminderDatabase, state: String, effective: String) {
                    val row = ReminderOccurrenceEntity(actionId, choice.id, choice.dueLocal!!, state, effective)
                    SyncJournal(db).recordLocal(ReminderSyncCollections.OCCURRENCES, actionId) {
                        db.occurrenceDao().save(row)
                        ReminderOccurrenceCodec.encode(row)
                    }
                }
                action(peer, "snoozed", "2099-12-13T08:20:00")
                action(database, "completed", "2099-12-13T08:05:00")
                remote.synchronize()
                assertEquals(1, owner.synchronize().conflicts)
            }
            fake.beforeList = { checkStarted.complete(Unit); allowCheck.await() }
            fake.beforeWrite = { entered.complete(Unit); release.await() }
            activity = ActivityScenario.launch(MainActivity::class.java)
            compose.waitUntil(10_000) {
                compose.onAllNodes(hasTestTag("home-sync-conflicts")).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithTag("home-sync-conflicts").performScrollTo().performClick()
            compose.onNodeWithTag("sync-conflict-keep").performScrollTo().assertIsDisplayed()
                .performTouchInput { click() }
            compose.onNodeWithTag("sync-conflict-apply").performScrollTo().assertIsDisplayed()
                .performTouchInput { click() }
            // v2 runs the composable action scope on the controlled scheduler.
            // Pump it while observing the deliberately suspended fake request.
            compose.waitUntil(10_000) { checkStarted.isCompleted }
            compose.onNodeWithText("Проверяем изменения в облаке…").assertIsDisplayed()
            allowCheck.complete(Unit)
            fun awaitStatus(label: String) = compose.waitUntil(10_000) {
                compose.onAllNodes(hasText(label, substring = true)).fetchSemanticsNodes().isNotEmpty()
            }
            awaitStatus("Ожидает отправки в облако.")
            compose.onNodeWithTag("sync-conflict-keep").assertDoesNotExist()
            compose.onNodeWithTag("home-sync-conflicts").assertDoesNotExist()

            val continued = scope.async { owner.deliverConflictChoices() }
            compose.waitUntil(10_000) { entered.isCompleted }
            compose.onNodeWithTag("sync-conflict-result").performScrollTo().assertIsDisplayed()
            assertEquals("completed", runBlocking { database.occurrenceDao().getById(actionId)?.state })
            release.complete(Unit)
            awaitStatus("Решение отправлено в облако.")
            assertEquals(false, runBlocking { withTimeout(10_000) { continued.await() } })
        } finally {
            allowCheck.complete(Unit)
            release.complete(Unit)
            scope.cancel()
            if (::activity.isInitialized) activity.close()
            SyncPanelTestHooks.storeFactory = null
            runBlocking {
                database.occurrenceDao().delete(actionId)
                database.reminderDao().delete(choice.id)
            }
            health.edit().putBoolean(SyncHealth.AUTO, auto).commit()
            peer.close()
            resetSyncState()
        }
    }

    private fun openSyncPanel() {
        activity = ActivityScenario.launch(MainActivity::class.java)
        compose.onNodeWithContentDescription("Настройки").performClick()
        compose.onNodeWithTag("settings-sync").performScrollTo().performClick()
        compose.waitUntil(5_000) {
            compose.onAllNodes(hasTestTag("sync-folder")).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag("sync-folder").performScrollTo().assertIsDisplayed()
    }

    private fun configureWebDav() {
        compose.onNodeWithTag("sync-folder").performScrollTo()
            .performTextInput("https://cloud.example.test/AppShelf/")
        compose.onNodeWithTag("sync-username").performScrollTo().performTextInput("user")
        compose.onNodeWithTag("sync-password").performScrollTo().performTextInput("secret")
    }

    private fun syncPreferences() =
        context.getSharedPreferences("reminder_sync", Context.MODE_PRIVATE)

    private fun resetSyncState() {
        syncPreferences().edit().clear().commit()
        database.openHelper.writableDatabase.apply {
            execSQL("DELETE FROM sync_connection")
            execSQL("DELETE FROM sync_records")
            execSQL("DELETE FROM sync_clock")
            execSQL("DELETE FROM sync_outbox")
        }
    }

    private fun syncConnectionCount(): Int {
        database.openHelper.readableDatabase
            .query("SELECT COUNT(*) FROM sync_connection")
            .use { cursor ->
                cursor.moveToFirst()
                return cursor.getInt(0)
            }
    }

    private class FakeSyncStore : ImmutableObjectStore {
        val files = linkedMapOf<String, String>()
        var failNextList = false
        @Volatile var failUploadsAfterBinding = false
        @Volatile var refusedUploads = 0
        var markerCreated = false
        var beforeList: suspend () -> Unit = {}
        var beforeWrite: suspend () -> Unit = {}

        override suspend fun listNames(): List<String> {
            beforeList()
            if (failNextList) {
                failNextList = false
                throw IOException("Unauthorized")
            }

            return files.keys.toList()
        }

        override suspend fun read(name: String): String =
            files[name] ?: throw IOException("Missing object")

        override suspend fun createIfAbsent(name: String, content: String) {
            beforeWrite()
            // Fail exactly at the queued object write, after confirmation.
            // The number of inventory requests is not a sync contract.
            if (failUploadsAfterBinding && markerCreated && name != "ph-space-v1.json") {
                refusedUploads++
                throw IOException("Network down")
            }
            val previous = files[name]
            require(previous == null || previous == content)
            files[name] = content
            if (name == "ph-space-v1.json") {
                markerCreated = true
            }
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
