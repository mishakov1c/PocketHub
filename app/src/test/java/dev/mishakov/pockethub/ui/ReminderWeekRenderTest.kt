package dev.mishakov.pockethub.ui

import android.Manifest
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.mishakov.pockethub.ui.home.ReminderAgenda
import dev.mishakov.pockethub.ui.home.AgendaTabs
import dev.mishakov.pockethub.ui.home.homeAgenda
import dev.mishakov.pockethub.ui.theme.HubCard
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.room.Room
import dev.mishakov.pockethub.data.ReminderDatabase
import dev.mishakov.pockethub.data.ReminderEntity
import dev.mishakov.pockethub.data.ReminderRepository
import dev.mishakov.pockethub.notifications.ReminderOccurrenceController
import dev.mishakov.pockethub.notifications.ReminderScheduler
import dev.mishakov.pockethub.ui.theme.PocketHubTheme
import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Render the actual Today/Week composables with the shared fixed test fixture.
 * Kept in a separate class from the HomeScreen Room-flow regression. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "ru-rRU-w412dp-h915dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ReminderWeekRenderTest {
    private fun SemanticsNode.labels(): List<String> =
        config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text } + children.flatMap { it.labels() }

    private fun render(
        name: String, expected: String, dark: Boolean = false, content: @Composable () -> Unit
    ): List<String> {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            val activity = controller.get()
            lateinit var root: ViewRootForTest
            activity.setContent {
                root = LocalView.current as ViewRootForTest
                PocketHubTheme(dark = dark) { content() }
            }
            val main = shadowOf(Looper.getMainLooper())
            var labels = emptyList<String>()
            // Advance frames until the actual Compose semantics are available.
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(12)
            while (System.nanoTime() < deadline) {
                main.idleFor(32, TimeUnit.MILLISECONDS)
                labels = root.semanticsOwner.rootSemanticsNode.labels()
                if (labels.any { expected in it }) break
                java.util.concurrent.locks.LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(10))
            }
            assertTrue("$name missing '$expected' in $labels", labels.any { expected in it })
            assertFalse(labels.any { "Выполнено" in it || "Выполненные и пропущенные" in it })
            System.getenv("POCKETHUB_WEEK_TEST_SHOTS")?.let { directory ->
                main.idleFor(250, TimeUnit.MILLISECONDS)
                val view = activity.findViewById<android.view.View>(android.R.id.content)
                val image = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
                try {
                    view.draw(Canvas(image))
                    File(directory, "$name.png").outputStream().use {
                        check(image.compress(Bitmap.CompressFormat.PNG, 100, it))
                    }
                } finally {
                    image.recycle()
                }
            }
            return labels
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test fun canonicalWeekAndTodayRenderRealAgendaComponentInBothThemes() {
        val app = RuntimeEnvironment.getApplication()
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val db = Room.inMemoryDatabaseBuilder(app, ReminderDatabase::class.java)
            .allowMainThreadQueries().setQueryExecutor { it.run() }.build()
        try {
            val repository = ReminderRepository(db)
            val scheduler = ReminderScheduler(app, db.reminderDao(), db.occurrenceDao())
            val controller = ReminderOccurrenceController(app, db)
            val fixture = WeekFixture
            for (dark in listOf(true, false)) {
                val theme = if (dark) "dark" else "light"
                fun renderAgenda(name: String, week: Boolean, rows: List<ReminderEntity>, expected: String, tail: Boolean = false): List<String> =
                    render("PocketHub-$name-$theme", expected, dark) {
                        val series = rememberReminderSeriesActions(repository, scheduler)
                        val scroll = rememberScrollState()
                        LaunchedEffect(tail, scroll.maxValue) {
                            if (tail && scroll.maxValue in 1 until Int.MAX_VALUE) scroll.scrollTo(scroll.maxValue)
                        }
                        val today = homeAgenda(rows, fixture.actions, fixture.now)
                        Column(Modifier.fillMaxWidth().verticalScroll(scroll).padding(12.dp)) {
                            HubCard {
                                Column(Modifier.fillMaxWidth().padding(12.dp)) {
                                    AgendaTabs(today.today.size, week) {}
                                    ReminderAgenda(rows, fixture.actions, fixture.now, week, controller, series, today.today)
                                }
                            }
                        }
                    }
                val today = renderAgenda("Today-fixture", false, fixture.rows, "Просроченные")
                assertTrue(today.any { it == "Предстоящие" } && today.any { it == "3" } && today.any { it == "2" })
                val week = renderAgenda("Week-fixture", true, fixture.rows, "Просроченные · 2")
                assertTrue(week.any { "План следующей недели" in it })
                assertTrue(week.none { "Избранные" in it })
                val dense = renderAgenda("Week-loaded-fixture", true, fixture.rows + fixture.dense, "Просроченные · 2")
                assertTrue(dense.any { "Подвести итоги" in it })
                renderAgenda("Week-loaded-tail-fixture", true, fixture.rows + fixture.dense, "Подвести итоги", tail = true)
                val upcomingOnly = ReminderEntity("upcoming-only", "Предстоящее дело",
                    dev.mishakov.pockethub.model.ReminderDates.formatStorage(fixture.now.toLocalDateTime().plusHours(1)),
                    "once", true, null, null)
                val nonEmptyToday = renderAgenda("Today-no-overdue-fixture", false, listOf(upcomingOnly), "Предстоящие")
                assertTrue(nonEmptyToday.any { "Сегодня · 1" in it })
                assertTrue(nonEmptyToday.none { "Просроченные" in it })
                val emptyToday = renderAgenda("Today-empty-fixture", false, emptyList(), "На сегодня дел нет")
                assertTrue(emptyToday.any { "Сегодня · 0" in it })
                assertTrue(emptyToday.none { "Просроченные" in it })
                val nonEmptyWeek = renderAgenda("Week-no-overdue-fixture", true, listOf(upcomingOnly), "Предстоящее дело")
                assertTrue(nonEmptyWeek.none { "Просроченные" in it })
                val empty = renderAgenda("Week-empty-fixture", true, emptyList(), "Нет дел")
                assertTrue(empty.none { "Просроченные" in it })
            }
            // Rendering a fixed synthetic clock only through the real composable
            // argument never starts a second scheduler, alarm or cloud exchange.
            assertTrue(runBlocking { db.occurrenceDao().getAll().isEmpty() })
            assertTrue(runBlocking { db.syncDao().pending(100).isEmpty() })
        } finally { db.close() }
    }

}
