package dev.mishakov.pockethub

import android.app.PendingIntent
import android.appwidget.AppWidgetHost
import android.appwidget.AppWidgetHostView
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProviderInfo
import android.content.ComponentName
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.mishakov.pockethub.data.ReminderDatabase
import dev.mishakov.pockethub.data.ReminderEntity
import dev.mishakov.pockethub.data.ReminderRepository
import dev.mishakov.pockethub.model.OccurrenceState
import dev.mishakov.pockethub.model.ReminderDates
import dev.mishakov.pockethub.sync.ReminderSyncCodec
import dev.mishakov.pockethub.sync.ReminderSyncCollections
import dev.mishakov.pockethub.sync.ReminderSyncStore
import dev.mishakov.pockethub.sync.SyncChange
import dev.mishakov.pockethub.sync.SyncRevision
import dev.mishakov.pockethub.widget.ReminderWidgetProvider
import dev.mishakov.pockethub.widget.ReminderWidgetViews
import dev.mishakov.pockethub.widget.widgetRows
import java.io.File
import java.time.ZonedDateTime
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ReminderWidgetUiTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val app get() = instrumentation.targetContext
    private val db get() = ReminderDatabase.getInstance(app)
    private val repository get() = ReminderRepository(db)
    private val now = ZonedDateTime.now()
    private fun sample(id: String, title: String, day: Long, hour: Int) = ReminderEntity(
        id, title, ReminderDates.formatStorage(now.toLocalDate().plusDays(day).atTime(hour, 30)),
        "daily", true, null, null
    )

    @Test fun widgetOpenEditsOnlyItsOwnReminderAndDeletedIdFallsBackToList() {
        val record = sample("widget-editor", "Widget Test", 2, 12)
        val other = sample("widget-other", "Other", 1, 10)
        val row = widgetRows(listOf(record), emptyList(), now).single()
        fun open() = ActivityScenario.launch<MainActivity>(ReminderWidgetViews.open(app, 41, row))
        fun await(tag: String) = compose.waitUntil(8_000) {
            compose.onAllNodes(hasTestTag(tag)).fetchSemanticsNodes().isNotEmpty()
        }
        try {
            runBlocking { repository.save(record); repository.save(other) }
            open().use {
                await("reminder-title")
                compose.onNodeWithTag("reminder-title").performTextClearance()
                compose.onNodeWithTag("reminder-title").performTextInput("Edited")
                compose.onNodeWithTag("reminder-title").performImeAction()
                compose.onNodeWithText("Сохранить").performScrollTo().performClick()
                await("reminder-list")
                assertEquals("Edited", runBlocking { repository.dao.getById(record.id)?.title })
                assertEquals(other.title, runBlocking { repository.dao.getById(other.id)?.title })
            }
            runBlocking { repository.delete(record.id) }
            open().use {
                await("reminder-list")
                compose.onNodeWithTag("reminder-title").assertDoesNotExist()
            }
        } finally {
            runBlocking { repository.delete(record.id); repository.delete(other.id) }
        }
    }

    private fun options(height: Int) = Bundle().apply {
        putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 160)
        putInt(AppWidgetManager.OPTION_APPWIDGET_MAX_WIDTH, 240)
        putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, height)
        putInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT, height)
        putInt(AppWidgetManager.OPTION_APPWIDGET_HOST_CATEGORY, AppWidgetProviderInfo.WIDGET_CATEGORY_HOME_SCREEN)
    }

    @Test fun nativeWidgetRendersAndCompletesOnlyTheDisplayedOccurrence() {
        val provider = ComponentName(app, ReminderWidgetProvider::class.java)
        val manager = AppWidgetManager.getInstance(app)
        val info = manager.installedProviders.single { it.provider == provider }
        assertEquals(0, info.updatePeriodMillis)
        assertEquals(AppWidgetProviderInfo.WIDGET_CATEGORY_HOME_SCREEN, info.widgetCategory)
        assertFalse(app.packageManager.getReceiverInfo(provider, 0).exported)
        val daily = sample("widget-daily", "Daily", 0, 12)
        val upcoming = sample("widget-upcoming", "Next", 1, 19)
        val third = sample("widget-third", "Another", 2, 18)
        val rows = widgetRows(listOf(daily, upcoming, third), emptyList(), now)
        val action = ReminderWidgetViews.done(app, 73, rows.first())
        assertTrue(action.isImmutable)
        assertNotEquals(action, ReminderWidgetViews.done(app, 74, rows.first()))
        instrumentation.runOnMainSync {
            val parent = FrameLayout(app)
            val compact = ReminderWidgetViews.render(app, 73, rows, options(92)).apply(app, parent)
            assertEquals(1, compact.findViewById<ViewGroup>(R.id.widget_rows).childCount)
            assertEquals(daily.title, compact.findViewById<TextView>(R.id.widget_title).text.toString())
            assertTrue(compact.findViewById<View>(R.id.widget_done).contentDescription.contains(daily.title))
            val full = ReminderWidgetViews.render(app, 73, rows, options(260)).apply(app, parent)
            val group = full.findViewById<ViewGroup>(R.id.widget_rows)
            assertEquals(3, group.childCount)
            assertEquals(View.GONE, group.getChildAt(1).findViewById<View>(R.id.widget_done).visibility)
            assertEquals(View.GONE, full.findViewById<View>(R.id.widget_empty).visibility)
        }
        if (InstrumentationRegistry.getArguments().getString("widgetHostFixture") != "true") return
        // Only a disposable CI AVD grants this test app temporary widget-host rights.
        // No launcher pin request, real account, permission or service in the shipped app.
        ActivityScenario.launch(MainActivity::class.java).use { activity ->
            lateinit var host: AppWidgetHost
            lateinit var view: AppWidgetHostView
            var id = AppWidgetManager.INVALID_APPWIDGET_ID
            fun waitFor(label: String, condition: (AppWidgetHostView) -> Boolean) {
                try {
                    compose.waitUntil(10_000) {
                        var found = false
                        instrumentation.runOnMainSync { found = condition(view) }
                        found
                    }
                } catch (error: Throwable) {
                    throw AssertionError(label, error)
                }
            }
            fun titleIs(name: String) = waitFor(name) { it.findViewById<TextView>(R.id.widget_title)?.text?.toString() == name }
            fun sendAndAwait(pi: PendingIntent) {
                val sent = CountDownLatch(1)
                pi.send(app, 0, null, { _, _, _, _, _ -> sent.countDown() }, null)
                assertTrue(sent.await(12, TimeUnit.SECONDS))
            }
            try {
                activity.onActivity {
                    host = AppWidgetHost(it, 817)
                    id = host.allocateAppWidgetId()
                    assertTrue("Temporary host bind", manager.bindAppWidgetIdIfAllowed(id, provider, options(188)))
                    view = host.createView(it, id, info)
                    val scale = it.resources.displayMetrics.density
                    it.addContentView(view, FrameLayout.LayoutParams((240 * scale).toInt(), (222 * scale).toInt()))
                    host.startListening()
                }
                waitFor("Empty widget") { it.findViewById<View>(R.id.widget_empty)?.isShown == true }
                runBlocking { repository.save(daily) }
                titleIs(daily.title)
                val stale = ReminderWidgetViews.done(app, id, rows.first())
                val renamed = daily.copy(title = "Morning walk")
                runBlocking {
                    repository.save(renamed)
                    repository.save(third)
                    ReminderSyncStore(db).applyRemote(SyncChange(
                        upcoming.id, SyncRevision(1000, "synthetic-pc"), ReminderSyncCodec.encode(upcoming)
                    ))
                }
                titleIs(renamed.title)
                waitFor("Imported reminder") { hostView ->
                    val group = hostView.findViewById<ViewGroup>(R.id.widget_rows)
                    group?.childCount == 3 && group.getChildAt(1).findViewById<TextView>(R.id.widget_title).text.toString() == upcoming.title
                }
                sendAndAwait(stale)
                assertTrue(runBlocking { db.occurrenceDao().getForSeries(daily.id).isEmpty() })
                activity.onActivity {
                    val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
                    view.draw(Canvas(bitmap))
                    File(app.getExternalFilesDir(null), "widget-host.png").outputStream().use { out ->
                        assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, out))
                    }
                    bitmap.recycle()
                }
                manager.updateAppWidgetOptions(id, options(92))
                waitFor("Host resize") { it.findViewById<ViewGroup>(R.id.widget_rows)?.childCount == 1 }
                val current = ReminderWidgetViews.done(app, id, widgetRows(listOf(renamed), emptyList(), now).single())
                assertNotEquals(stale, current)
                activity.onActivity { assertTrue(view.findViewById<View>(R.id.widget_done).performClick()) }
                waitFor("Tomorrow read-only") { it.findViewById<View>(R.id.widget_done)?.visibility == View.GONE }
                sendAndAwait(current)
                runBlocking {
                    val completed = db.occurrenceDao().getForSeries(daily.id).single()
                    assertEquals(OccurrenceState.COMPLETED, completed.stateValue())
                    assertEquals(daily.dueLocal, completed.originalSlot)
                    assertEquals(daily.dueLocal, completed.effectiveLocal)
                    val live = requireNotNull(repository.dao.getById(daily.id))
                    assertTrue(live.explicitlyActive && live.active)
                    assertEquals("daily", live.repeat)
                    assertEquals(daily.dueLocal, live.dueLocal)
                    assertTrue(db.occurrenceDao().getForSeries(upcoming.id).isEmpty())
                    val outbox = db.syncDao().pending(100)
                    assertEquals(1, outbox.count { it.collection == ReminderSyncCollections.OCCURRENCES && it.recordId == completed.id })
                    assertFalse(outbox.any { it.recordId == upcoming.id })
                    assertEquals(sample(daily.id, daily.title, 1, 12).dueLocal, widgetRows(listOf(live), listOf(completed), now).single().slot)
                    repository.delete(daily.id)
                    repository.delete(upcoming.id)
                    repository.delete(third.id)
                }
                waitFor("Empty again") { it.findViewById<View>(R.id.widget_empty)?.isShown == true }
                sendAndAwait(current)
                assertTrue(runBlocking { db.occurrenceDao().getForSeries(daily.id).isEmpty() })
            } finally {
                if (id != AppWidgetManager.INVALID_APPWIDGET_ID) activity.onActivity {
                    host.deleteAppWidgetId(id)
                    host.stopListening()
                }
            }
        }
    }
}
