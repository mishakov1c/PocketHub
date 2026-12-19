package dev.mishakov.pockethub

import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.mishakov.pockethub.sync.ConflictProgress
import dev.mishakov.pockethub.sync.ConflictKind
import dev.mishakov.pockethub.sync.SyncConflictView
import dev.mishakov.pockethub.ui.settings.SyncConflictDialog
import dev.mishakov.pockethub.ui.theme.PocketHubTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SyncConflictDialogTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test
    fun compactDialogScrollsToEveryActionAndShowsProgressAndFeedback() {
        val conflict = SyncConflictView(
            kind = ConflictKind.OCCURRENCE, recordId = "test", snapshot = null, series = null,
            title = "Длинное название напоминания для проверки переноса текста ".repeat(4),
            original = "14 декабря, 08:00", local = "отложено до 21:04", remote = "выполнено",
            localChanged = "14 декабря, 12:00", remoteChanged = "14 декабря, 12:01",
            device = "ПК", detected = "14 декабря, 12:05",
            consequence = "Выбранный вариант будет отправлен на другие устройства."
        )
        val busy = mutableStateOf(false)
        val phase = mutableStateOf(ConflictProgress.WAITING)
        val feedback = mutableStateOf<String?>(null)
        val decisions = mutableListOf<Boolean>()
        var deferred = false
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                activity.setContent {
                    PocketHubTheme {
                        CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 2f)) {
                            SyncConflictDialog(
                                conflict = conflict,
                                busy = busy.value,
                                progress = phase.value,
                                feedback = feedback.value,
                                modifier = Modifier.sizeIn(maxWidth = 280.dp, maxHeight = 280.dp),
                                onResolve = {
                                    decisions.add(it)
                                    feedback.value = null
                                    phase.value = ConflictProgress.WAITING
                                    busy.value = true
                                },
                                onDismiss = { deferred = true }
                            )
                        }
                    }
                }
            }

            val keep = compose.onNodeWithTag("sync-conflict-keep")
            val accept = compose.onNodeWithTag("sync-conflict-accept")
            val later = compose.onNodeWithTag("sync-conflict-later")
            keep.assertTextEquals("Оставить · телефон\nотложено до 21:04")
            accept.assertTextEquals("Принять · облако\nвыполнено")
            later.assertTextEquals("Решить позже")
            for ((button, error) in listOf(keep to "Запись изменилась.", accept to "Нет связи с облаком.")) {
                button.performScrollTo().assertIsDisplayed().performTouchInput { click() }
                for ((step, label) in listOf(
                    ConflictProgress.WAITING to "Ждём завершения другого обмена…",
                    ConflictProgress.CHECKING to "Проверяем изменения в облаке…",
                    ConflictProgress.APPLYING to "Сохраняем решение на телефоне…"
                )) {
                    compose.runOnIdle { phase.value = step }
                    val progress = compose.onNodeWithText(label).assertIsDisplayed()
                    assertEquals(LiveRegionMode.Polite, progress.fetchSemanticsNode().config[SemanticsProperties.LiveRegion])
                    listOf(keep, accept, later).forEach { it.assertIsNotEnabled() }
                }
                compose.runOnIdle {
                    feedback.value = error
                    busy.value = false
                }
                compose.onNodeWithText(error).assertIsDisplayed()
                compose.onNodeWithText("Сохраняем решение на телефоне…").assertDoesNotExist()
            }
            later.performScrollTo().assertIsDisplayed().performTouchInput { click() }
            compose.runOnIdle {
                assertTrue(deferred)
                assertEquals(listOf(true, false), decisions)
            }
        }
    }
}
