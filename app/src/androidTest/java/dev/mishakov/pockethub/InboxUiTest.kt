package dev.mishakov.pockethub

import android.content.Context
import android.graphics.Bitmap
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.mishakov.pockethub.data.ReminderDatabase
import dev.mishakov.pockethub.data.ReminderRepository
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class InboxUiTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context: Context get() = instrumentation.targetContext
    private val database get() = ReminderDatabase.getInstance(context)
    private val repository get() = ReminderRepository(database)
    private var activity: ActivityScenario<MainActivity>? = null
    private val titles = listOf("Проверить батарейки REM002", "Позвонить в сервис REM002", "Забрать заказ REM002", "Купить чай REM002")
    private val longTitles = (1..20).map { "Дело REM002 прокрутка $it" }
    private fun capture(name: String) {
        if (InstrumentationRegistry.getArguments().getString("captureScreenshots") != "true") return
        compose.waitForIdle()
        val bmp = requireNotNull(instrumentation.uiAutomation.takeScreenshot())
        try {
            val folder = InstrumentationRegistry.getArguments().getString("screenshotDirectory") ?: "screenshots"
            File(requireNotNull(context.getExternalFilesDir(folder)), "$name.png").outputStream().use {
                check(bmp.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
        } finally { bmp.recycle() }
    }
    private fun theme(dark: Boolean) {
        instrumentation.uiAutomation.executeShellCommand("cmd uimode night " + if (dark) "yes" else "no").close()
        instrumentation.waitForIdleSync()
    }
    private fun awaitTag(tag: String) = compose.waitUntil(15000) { compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }
    private fun awaitTitle(title: String) = compose.waitUntil(15000) { compose.onAllNodesWithText(title).fetchSemanticsNodes().isNotEmpty() }
    private fun row(title: String) = runBlocking { database.reminderDao().getAllForBackup().single { it.title == title } }
    private fun awaitStoredInbox(title: String): dev.mishakov.pockethub.data.ReminderEntity {
        // A saved deal is distinct from its current visibility in LazyColumn.
        // On a narrow screen the visible IME may cover the third newly added row.
        compose.waitUntil(15000) {
            runBlocking { database.reminderDao().getAllForBackup().count {
                it.title == title && it.kind == "inbox" && it.dueLocal == null
            } == 1 }
        }
        return row(title)
    }
    private fun awaitInboxRow(title: String) {
        val saved = awaitStoredInbox(title)
        awaitTag("inbox-row-${saved.id}")
    }
    private fun imeVisible(): Boolean {
        var visible = false
        activity?.onActivity { a ->
            visible = ViewCompat.getRootWindowInsets(a.window.decorView)
                ?.isVisible(WindowInsetsCompat.Type.ime()) == true
        }
        return visible
    }
    private fun awaitClearedInput(keepVisibleIme: Boolean) {
        val clearAndEditable = hasTestTag("inbox-title")
            .and(SemanticsMatcher.expectValue(SemanticsProperties.EditableText, AnnotatedString("")))
            .and(hasSetTextAction())
        compose.waitUntil(15000) { compose.onAllNodes(clearAndEditable).fetchSemanticsNodes().isNotEmpty() }
        compose.onNode(clearAndEditable).assertIsFocused()
        if (keepVisibleIme) compose.waitUntil(5000) { imeVisible() }
    }
    private fun clean() = runBlocking {
        database.reminderDao().getAllForBackup().filter { it.title in titles || it.title in longTitles }.forEach { repository.delete(it.id) }
    }
    @Before fun prepare() { context.getSharedPreferences("reminder_list_ui", Context.MODE_PRIVATE).edit().clear().commit(); clean() }
    @After fun finish() { activity?.close(); clean(); theme(true) }
    private fun open() {
        activity = ActivityScenario.launch(MainActivity::class.java)
        compose.onNodeWithText("Напоминания").performScrollTo().performClick()
        awaitTag("reminder-mode-2")
        compose.onNodeWithTag("reminder-mode-2").performClick(); awaitTag("inbox-title")
        compose.waitUntil(15000) { runCatching { compose.onNodeWithTag("inbox-title").assertIsEnabled(); true }.getOrDefault(false) }
    }
    @Test fun actualEntryQuickInputConversionAndReturn() {
        theme(true); open()
        val input = compose.onNodeWithTag("inbox-title")
        input.performClick(); compose.waitForIdle()
        // Some emulator configurations use a hardware keyboard. When the
        // software keyboard was actually shown, assert it remains available
        // after each submission as well as checking focus and editability.
        val hadVisibleIme = imeVisible()
        input.performTextInput(titles[0]); compose.onNodeWithTag("inbox-add").performClick()
        val first = awaitStoredInbox(titles[0]); awaitClearedInput(hadVisibleIme)
        input.performTextInput(titles[1])
        input.assert(SemanticsMatcher.expectValue(SemanticsProperties.EditableText, AnnotatedString(titles[1])))
        input.performImeAction(); val second = awaitStoredInbox(titles[1]); awaitClearedInput(hadVisibleIme)
        input.performTextInput(titles[2])
        input.assert(SemanticsMatcher.expectValue(SemanticsProperties.EditableText, AnnotatedString(titles[2])))
        input.performImeAction(); val third = awaitStoredInbox(titles[2]); awaitClearedInput(hadVisibleIme)
        assertNull(first.dueLocal); assertEquals("inbox", first.kind)
        assertEquals(3, setOf(first.id, second.id, third.id).size)
        // Hide keyboard only after the three real saves and the three empty,
        // editable, focused states. Now verify every actual list row by normal
        // scrolling and restore the top before capturing the native screen.
        compose.waitForIdle()
        activity?.onActivity { a ->
            val ime = a.getSystemService(android.view.inputmethod.InputMethodManager::class.java)
            ime.hideSoftInputFromWindow(a.window.decorView.windowToken, 0)
        }
        val inboxList = compose.onNodeWithTag("inbox-list")
        listOf(third, second, first).forEach {
            val tag = "inbox-row-${it.id}"
            inboxList.performScrollToNode(hasTestTag(tag))
            compose.onNodeWithTag(tag).assertIsDisplayed()
        }
        capture("inbox-dark")
        val firstTag = "inbox-row-${first.id}"
        compose.onNode(hasTestTag(firstTag).and(hasAnyDescendant(hasContentDescription("Назначить срок"))))
            .assertIsDisplayed()
        compose.onNode(hasContentDescription("Назначить срок").and(hasAnyAncestor(hasTestTag(firstTag)))).performClick()
        awaitTitle("Выбрать дату и время…"); capture("inbox-schedule")
        compose.onNodeWithText("Завтра,", substring = true).performClick()
        compose.waitUntil(15000) { runBlocking { database.reminderDao().getById(first.id)?.kind == "scheduled" } }
        val scheduled = row(titles[0]); assertEquals(first.id, scheduled.id); assertNotNull(scheduled.dueLocal)
        compose.onNodeWithTag("reminder-mode-0").performClick(); awaitTag("reminder-list")
        val all = compose.onNodeWithTag("reminder-list")
        val otherInboxTag = "inbox-row-${row(titles[1]).id}"
        // All is a lazy list, and the converted reminder can be below other
        // scheduled fixtures. Navigate to each actual saved row using scrolling.
        all.performScrollToNode(hasTestTag(otherInboxTag))
        compose.onNodeWithTag(otherInboxTag).assertIsDisplayed()
        capture("inbox-all")
        val convertedTag = "reminder-card-${scheduled.id}"
        all.performScrollToNode(hasTestTag(convertedTag))
        compose.onNodeWithTag(convertedTag).assertIsDisplayed()
        compose.onNodeWithText(titles[0]).assertIsDisplayed().performClick(); awaitTag("reminder-title")
        compose.onNodeWithTag("editor-inbox").performClick(); capture("inbox-editor")
        compose.onNodeWithText("Сохранить").performClick(); awaitTitle("Перенести в Inbox?")
        capture("inbox-return"); compose.onNodeWithText("В Inbox").performClick()
        compose.waitUntil(15000) { runBlocking { database.reminderDao().getById(first.id)?.kind == "inbox" } }
        assertNull(row(titles[0]).dueLocal); assertEquals(first.id, row(titles[0]).id)
        compose.onNodeWithText("Перенести в Inbox?").assertDoesNotExist()
        awaitTag("reminder-mode-2"); compose.onNodeWithTag("reminder-mode-2").performClick()
        val done = row(titles[1]); compose.onNode(hasContentDescription("Выполнить").and(hasAnyAncestor(hasTestTag("inbox-row-${done.id}")))).performClick()
        compose.waitUntil(15000) { runBlocking { database.reminderDao().getById(done.id) == null } }
    }
    @Test fun listMenuReturnToInboxAsksExactlyOnceAndKeepsIdentity() {
        theme(true)
        runBlocking { repository.createInbox(titles[0]) }
        open()
        val before = row(titles[0])
        val tag = "inbox-row-${before.id}"
        compose.onNode(hasContentDescription("Назначить срок").and(hasAnyAncestor(hasTestTag(tag)))).performClick()
        awaitTitle("Выбрать дату и время…")
        compose.onNodeWithText("Завтра,", substring = true).performClick()
        compose.waitUntil(15000) { row(titles[0]).kind == "scheduled" }
        compose.onNodeWithTag("reminder-mode-0").performClick(); awaitTag("reminder-list")
        compose.onNodeWithTag("reminder-list").performScrollToNode(hasTestTag("reminder-card-${before.id}"))
        compose.onNodeWithTag("reminder-menu-${before.id}").performClick()
        awaitTitle("В Inbox"); compose.onNodeWithText("В Inbox").performClick()
        awaitTitle("Перенести в Inbox?")
        compose.onNodeWithText("Срок и уведомление будут сняты.").assertIsDisplayed(); capture("inbox-return-menu")
        compose.onNodeWithText("В Inbox").performClick()
        compose.waitUntil(15000) { row(titles[0]).kind == "inbox" }
        compose.onNodeWithText("Перенести в Inbox?").assertDoesNotExist()
        val after = row(titles[0]); assertEquals(before.id,after.id); assertNull(after.dueLocal)
    }

    @Test fun lightThemeShowsCompactOpenRowsAndOrder() {
        theme(false)
        runBlocking { titles.take(3).forEach { repository.createInbox(it) } }
        open(); awaitTitle(titles.first()); capture("inbox-light")
        val first = row(titles.first()); val last = row(titles[2]); assertTrue(first.inboxRank!! < last.inboxRank!!)
        compose.onNode(hasContentDescription("Действия").and(hasAnyAncestor(hasTestTag("inbox-row-${last.id}")))).performClick()
        compose.onNodeWithText("Выше").performClick()
        compose.waitUntil(15000) { row(titles[2]).inboxRank!! < row(titles[1]).inboxRank!! }
        val list = compose.onNodeWithTag("inbox-list")
        val source = compose.onNodeWithTag("inbox-grip-${last.id}")
        val target = compose.onNodeWithTag("inbox-grip-${first.id}")
        // Wait for the first committed reorder to be reflected in the actual
        // lazy layout, not just Room. Inject a real down, wait for the long
        // press to enter drag mode, then inject moves and up at the exact target.
        compose.waitUntil(15000) {
            source.fetchSemanticsNode().boundsInRoot.center.y >
                target.fetchSemanticsNode().boundsInRoot.center.y &&
            source.fetchSemanticsNode().boundsInRoot.center.y <
                compose.onNodeWithTag("inbox-grip-${row(titles[1]).id}").fetchSemanticsNode().boundsInRoot.center.y
        }
        val origin = list.fetchSemanticsNode().boundsInRoot.topLeft
        val start = source.fetchSemanticsNode().boundsInRoot.center - origin
        val end = target.fetchSemanticsNode().boundsInRoot.center - origin
        list.performTouchInput { down(start) }
        compose.waitUntil(5000) {
            compose.onAllNodes(hasTestTag("inbox-row-${last.id}").and(
                SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Перемещение")
            )).fetchSemanticsNodes().isNotEmpty()
        }
        list.performTouchInput {
            advanceEventTime(700)
            moveTo(Offset(start.x, (start.y + end.y) / 2f), delayMillis = 120)
            moveTo(end, delayMillis = 120)
        }
        compose.waitUntil(5000) {
            compose.onAllNodes(hasTestTag("inbox-row-${first.id}").and(
                SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Место перемещения")
            )).fetchSemanticsNodes().isNotEmpty()
        }
        list.performTouchInput { up() }
        compose.waitUntil(15000) { row(titles[2]).inboxRank!! < row(titles[0]).inboxRank!! }
        activity?.close(); activity = null
        open(); awaitInboxRow(titles[2]); awaitInboxRow(titles[0])
        compose.waitUntil(15000) {
            source.fetchSemanticsNode().boundsInRoot.center.y < target.fetchSemanticsNode().boundsInRoot.center.y
        }
        capture("inbox-reordered")
        compose.onNode(hasContentDescription("Действия").and(hasAnyAncestor(hasTestTag("inbox-row-${last.id}")))).performClick()
        compose.onNodeWithText("Изменить название").performClick()
        val rename = compose.onNodeWithTag("inbox-rename-field")
        rename.performTextClearance(); rename.performTextInput(titles[3]); compose.onNodeWithText("Сохранить").performClick()
        awaitInboxRow(titles[3]); assertEquals(last.id, row(titles[3]).id)
        compose.onNode(hasContentDescription("Действия").and(hasAnyAncestor(hasTestTag("inbox-row-${last.id}")))).performClick()
        compose.onNodeWithText("Удалить").performClick(); awaitTitle("Удалить дело?")
        compose.onNodeWithText("Удалить").performClick()
        compose.waitUntil(15000) { runBlocking { database.reminderDao().getById(last.id) == null } }
    }
    @Test fun ordinaryScrollAndGripEdgeDragWorkOnLongList() {
        theme(true)
        runBlocking { longTitles.forEach { repository.createInbox(it) } }
        open(); awaitInboxRow(longTitles.first())
        val rows = longTitles.map(::row)
        val list = compose.onNodeWithTag("inbox-list")
        val firstTag = "inbox-row-${rows.first().id}"
        list.performTouchInput { swipeUp() }
        compose.waitUntil(10000) {
            !compose.onNodeWithTag(firstTag).isDisplayed()
        }
        assertEquals(rows.map { it.inboxRank }, longTitles.map { row(it).inboxRank })
        list.performScrollToNode(hasTestTag(firstTag))
        compose.onNodeWithTag(firstTag).assertIsDisplayed()
        val viewport = list.fetchSemanticsNode().boundsInRoot
        val visibleTags = compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.TestTag))
            .fetchSemanticsNodes().filter { it.boundsInRoot.height > 0f &&
                it.boundsInRoot.center.y in viewport.top..viewport.bottom }
            .map { it.config[SemanticsProperties.TestTag] }.toSet()
        val initiallyLast = rows.indexOfLast { "inbox-row-${it.id}" in visibleTags }
        assertTrue("fixture must require scrolling", initiallyLast in 1 until rows.lastIndex)
        val grip = compose.onNodeWithTag("inbox-grip-${rows.first().id}")
        val start = grip.fetchSemanticsNode().boundsInRoot.center - viewport.topLeft
        val moving = hasTestTag(firstTag).and(
            SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Перемещение"))
        // Cancellation after an actual valid target must not change rank.
        val cancelTarget = compose.onNodeWithTag("inbox-grip-${rows[1].id}")
            .fetchSemanticsNode().boundsInRoot.center - viewport.topLeft
        list.performTouchInput { down(start) }
        compose.waitUntil(5000) { compose.onAllNodes(moving).fetchSemanticsNodes().isNotEmpty() }
        list.performTouchInput { advanceEventTime(700); moveTo(cancelTarget, delayMillis = 200) }
        compose.waitUntil(5000) {
            compose.onAllNodes(hasTestTag("inbox-row-${rows[1].id}").and(
                SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Место перемещения")
            )).fetchSemanticsNodes().isNotEmpty()
        }
        list.performTouchInput { cancel() }
        compose.waitUntil(5000) { compose.onAllNodes(moving).fetchSemanticsNodes().isEmpty() }
        assertEquals(rows.map { it.inboxRank }, longTitles.map { row(it).inboxRank })
        list.performTouchInput { down(start) }
        compose.waitUntil(5000) { compose.onAllNodes(moving).fetchSemanticsNodes().isNotEmpty() }
        list.performTouchInput {
            advanceEventTime(700)
            moveTo(Offset(start.x, viewport.height - 6f), delayMillis = 250)
        }
        // Hold the actual pointer near the bottom. The list must scroll while
        // dragging, allowing the target to be a row initially outside its viewport.
        compose.waitUntil(10000) {
            val targets = compose.onAllNodes(
                SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Место перемещения")
                    .and(SemanticsMatcher.keyIsDefined(SemanticsProperties.TestTag))
            ).fetchSemanticsNodes().map { it.config[SemanticsProperties.TestTag] }.toSet()
            rows.drop(initiallyLast + 1).any { "inbox-row-${it.id}" in targets }
        }
        list.performTouchInput { up() }
        compose.waitUntil(15000) {
            val rank = row(longTitles.first()).inboxRank!!
            longTitles.count { row(it).inboxRank!! < rank } > initiallyLast
        }
        capture("inbox-long-edge-reordered")
    }

}
