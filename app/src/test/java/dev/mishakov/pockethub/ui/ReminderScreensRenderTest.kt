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
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.room.Room
import dev.mishakov.pockethub.data.NEW_DEADLINE_REQUIRED
import dev.mishakov.pockethub.data.ReminderDatabase
import dev.mishakov.pockethub.data.ReminderEntity
import dev.mishakov.pockethub.data.ReminderOccurrenceRepository
import dev.mishakov.pockethub.data.ReminderRepository
import dev.mishakov.pockethub.model.ReminderDates
import dev.mishakov.pockethub.notifications.ReminderOccurrenceController
import dev.mishakov.pockethub.notifications.ReminderScheduler
import dev.mishakov.pockethub.ui.home.HomeScreen
import dev.mishakov.pockethub.ui.theme.PocketHubTheme
import java.io.File
import java.time.LocalDate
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

/** Render real Compose screens with an isolated Room database and no cloud session. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "ru-rRU-w412dp-h915dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ReminderScreensRenderTest {
    private fun SemanticsNode.labels(): List<String> =
        config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text } + children.flatMap { it.labels() }

    private fun SemanticsNode.withText(text: String): SemanticsNode? =
        if (config.getOrNull(SemanticsProperties.Text).orEmpty().any { text in it.text }) this
        else children.firstNotNullOfOrNull { it.withText(text) }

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
            // Robolectric advances virtual frames faster than Room's real
            // query worker can supply its initial flow emission.
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(12)
            while (System.nanoTime() < deadline) {
                main.idleFor(32, TimeUnit.MILLISECONDS)
                labels = root.semanticsOwner.rootSemanticsNode.labels()
                if (labels.any { expected in it }) break
                java.util.concurrent.locks.LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(10))
            }
            assertTrue("$name missing '$expected' in $labels", labels.any { expected in it })
            assertFalse(labels.any { "Выполнено" in it || "Выполненные и пропущенные" in it })
            System.getenv("POCKETHUB_TEST_SHOTS")?.let { directory ->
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
            if (name == "PocketHub-Restart") {
                val tree = root.semanticsOwner.rootSemanticsNode
                val active = requireNotNull(tree.withText("Активно"))
                val hint = requireNotNull(tree.withText(NEW_DEADLINE_REQUIRED))
                assertTrue("Hint overlaps the switch", hint.boundsInRoot.bottom <= active.boundsInRoot.top)
                val save = requireNotNull(tree.withText("Сохранить"))
                assertTrue(save.config.contains(SemanticsProperties.Disabled))
                assertTrue(tree.labels().count { it == NEW_DEADLINE_REQUIRED } == 1)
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
                val today = renderAgenda("Today-fixture", false, fixture.rows, "Просроченные 2")
                assertTrue(today.any { "Предстоящие 3" in it })
                val week = renderAgenda("Week-fixture", true, fixture.rows, "Просроченные · 2")
                assertTrue(week.any { "План следующей недели" in it })
                assertTrue(week.none { "Избранные" in it })
                val dense = renderAgenda("Week-loaded-fixture", true, fixture.rows + fixture.dense, "Просроченные · 2")
                assertTrue(dense.any { "Подвести итоги" in it })
                renderAgenda("Week-loaded-tail-fixture", true, fixture.rows + fixture.dense, "Подвести итоги", tail = true)
                val empty = renderAgenda("Week-empty-fixture", true, emptyList(), "Нет дел")
                assertTrue(empty.none { "Просроченные" in it })
            }
            // Rendering a fixed synthetic clock only through the real composable
            // argument never starts a second scheduler, alarm or cloud exchange.
            assertTrue(runBlocking { db.occurrenceDao().getAll().isEmpty() })
            assertTrue(runBlocking { db.syncDao().pending(100).isEmpty() })
        } finally { db.close() }
    }

    @Test fun closedOnceLeavesTodayAndRemainsManageableWithANewDeadline() {
        val app = RuntimeEnvironment.getApplication()
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val db = Room.inMemoryDatabaseBuilder(app, ReminderDatabase::class.java)
            .allowMainThreadQueries().setQueryExecutor { it.run() }.build()
        try {
            val repository = ReminderRepository(db)
            val scheduler = ReminderScheduler(app, db.reminderDao(), db.occurrenceDao())
            val controller = ReminderOccurrenceController(app, db)
            fun slot(hour: Int, minute: Int = 0) =
                ReminderDates.formatStorage(LocalDate.now().atTime(hour, minute))
            val order = ReminderEntity("order", "Забрать заказ", slot(11), "once", true, null, null, favorite = true)
            val phone = ReminderEntity("phone", "Позвонить в мастерскую", slot(17, 30), "daily", true, null, null)
            val walk = ReminderEntity("walk", "Выйти на прогулку", slot(19), "once", true, null, null, favorite = true)
            val rows = runBlocking {
                listOf(order, phone, walk).forEach { repository.save(it) }
                assertTrue(ReminderOccurrenceRepository(db).complete(order.id, listOf(order.dueLocal), order.dueLocal).applied)
                db.reminderDao().getAllForBackup()
            }
            val today = render("PocketHub-Today", phone.title) {
                HomeScreen(rows, repository, scheduler, controller, 0, true, emptyList(),
                    {}, {}, null, null, null, {}, {})
            }
            assertFalse(order.title in today)
            assertTrue(walk.title in today)
            val managed = render("PocketHub-List", "Выключено") {
                RemindersScreen(repository, controller, scheduler, 0, null, {}, null, {}, {})
            }
            assertTrue(order.title in managed)
            render("PocketHub-Restart", NEW_DEADLINE_REQUIRED) {
                ReminderEditorScreen(rows.single { it.id == order.id }, completed = true, restart = true,
                    onClose = {}, onSave = { _, _ -> error("A new deadline is required") })
            }
        } finally {
            db.close()
        }
    }
}
