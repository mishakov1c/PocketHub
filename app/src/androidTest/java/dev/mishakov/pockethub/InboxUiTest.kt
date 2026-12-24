package dev.mishakov.pockethub

import android.content.Context
import android.graphics.Bitmap
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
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
    private fun awaitInboxRow(title: String) {
        // The draft input itself may contain the same title before commit. Wait
        // for the real saved row and its exact semantic key, not any matching text.
        compose.waitUntil(15000) {
            val saved = runBlocking { database.reminderDao().getAllForBackup().singleOrNull { it.title == title && it.kind == "inbox" } }
            saved != null && compose.onAllNodesWithTag("inbox-row-${saved.id}").fetchSemanticsNodes().isNotEmpty()
        }
    }
    private fun awaitClearedInput() {
        val clearAndEditable = hasTestTag("inbox-title")
            .and(SemanticsMatcher.expectValue(SemanticsProperties.EditableText, AnnotatedString("")))
            .and(hasSetTextAction())
        compose.waitUntil(15000) { compose.onAllNodes(clearAndEditable).fetchSemanticsNodes().isNotEmpty() }
        compose.onNode(clearAndEditable).assertIsFocused()
    }
    private fun clean() = runBlocking {
        database.reminderDao().getAllForBackup().filter { it.title in titles }.forEach { repository.delete(it.id) }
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
        input.performClick(); input.performTextInput(titles[0]); compose.onNodeWithTag("inbox-add").performClick()
        awaitInboxRow(titles[0]); awaitClearedInput()
        input.performTextInput(titles[1]); input.performImeAction(); awaitInboxRow(titles[1]); awaitClearedInput()
        input.performTextInput(titles[2]); input.performImeAction(); awaitInboxRow(titles[2]); awaitClearedInput()
        val first = row(titles[0]); assertNull(first.dueLocal); assertEquals("inbox", first.kind)
        // Hide keyboard for a full native screenshot, not for actual repeated input.
        activity?.onActivity { a ->
            val ime = a.getSystemService(android.view.inputmethod.InputMethodManager::class.java)
            ime.hideSoftInputFromWindow(a.window.decorView.windowToken, 0)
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
        awaitTitle(titles[0]); awaitTitle(titles[1]); capture("inbox-all")
        compose.onNodeWithText(titles[0]).performClick(); awaitTag("reminder-title")
        compose.onNodeWithTag("editor-inbox").performClick(); capture("inbox-editor")
        compose.onNodeWithText("Сохранить").performClick(); awaitTitle("Переместить в Inbox?")
        capture("inbox-return"); compose.onNodeWithText("В Inbox").performClick()
        compose.waitUntil(15000) { runBlocking { database.reminderDao().getById(first.id)?.kind == "inbox" } }
        assertNull(row(titles[0]).dueLocal); assertEquals(first.id, row(titles[0]).id)
        awaitTag("reminder-mode-2"); compose.onNodeWithTag("reminder-mode-2").performClick()
        val done = row(titles[1]); compose.onNode(hasContentDescription("Выполнить").and(hasAnyAncestor(hasTestTag("inbox-row-${done.id}")))).performClick()
        compose.waitUntil(15000) { runBlocking { database.reminderDao().getById(done.id) == null } }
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
            moveTo(Offset(start.x, (start.y + end.y) / 2f), delayMillis = 120)
            moveTo(end, delayMillis = 120)
            up()
        }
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
}
