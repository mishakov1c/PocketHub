package dev.mishakov.pockethub

import android.graphics.Bitmap
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.mishakov.pockethub.data.ReminderEntity
import dev.mishakov.pockethub.data.ReminderOccurrenceEntity
import dev.mishakov.pockethub.sync.ConflictProgress
import dev.mishakov.pockethub.sync.ConflictKind
import dev.mishakov.pockethub.sync.SyncConflictView
import dev.mishakov.pockethub.sync.SeriesConflictCodec
import dev.mishakov.pockethub.sync.SeriesConflictSnapshot
import dev.mishakov.pockethub.sync.ReminderSyncCodec
import dev.mishakov.pockethub.ui.settings.SyncConflictDialog
import dev.mishakov.pockethub.ui.theme.PocketHubTheme
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SyncConflictDialogTest {
    @get:Rule val compose = createEmptyComposeRule()

    private val comparisonWidth get() = if (InstrumentationRegistry.getArguments().getString("conflictWidth430") == "true") 430.dp else 320.dp

    private fun capture(name: String) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        if (InstrumentationRegistry.getArguments().getString("captureScreenshots") != "true") return
        compose.waitForIdle()
        val bmp = requireNotNull(instrumentation.uiAutomation.takeScreenshot())
        try {
            val folder = InstrumentationRegistry.getArguments().getString("screenshotDirectory") ?: "screenshots"
            File(requireNotNull(instrumentation.targetContext.getExternalFilesDir(folder)), "$name.png").outputStream().use {
                check(bmp.compress(Bitmap.CompressFormat.PNG,100,it))
            }
        } finally { bmp.recycle() }
    }

    @Test fun historicalReviewDisplaysAllActualVariantsAndOneChoiceWithoutRevertingSeries() {
        val old = ReminderOccurrenceEntity("old-review","series","2026-12-20T09:00:00","skipped")
        val move = old.copy(state="moved",effectiveLocal="2026-12-20T11:00:00")
        val snooze = old.copy(state="snoozed",effectiveLocal="2026-12-20T09:30:00")
        fun variant(item: ReminderOccurrenceEntity,counter: Long,device: String) =
            dev.mishakov.pockethub.sync.HistoricalOccurrenceVariant(dev.mishakov.pockethub.sync.ReminderOccurrenceCodec.encode(item),counter,device,1)
        val v1=variant(move,20,"synthetic-a")
        val v2=variant(snooze,21,"synthetic-b")
        val conflict=SyncConflictView(ConflictKind.OCCURRENCE,old.id,null,null,"Книга 10 мин",
            "20 декабря, 09:00","пропущено","перенесено","время не указано","время не указано","ПК",
            "26 декабря, 10:00","Текущее расписание не изменится.",localAction=old,remoteAction=move,
            invalidOccurrence=true,historicalActions=listOf(v1 to move,v2 to snooze))
        val dark=mutableStateOf(true)
        val decisions=mutableListOf<dev.mishakov.pockethub.sync.HistoricalOccurrenceVariant?>()
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity -> activity.setContent { PocketHubTheme(dark=dark.value) {
                SyncConflictDialog(conflict,false,onResolve={ error("ordinary choice not expected") },onDismiss={},
                    modifier=Modifier.sizeIn(maxWidth=comparisonWidth),
                    onResolveHistorical={ decisions.add(it) })
            } } }
            compose.onNodeWithText("Прежнее срабатывание требует проверки").assertIsDisplayed()
            compose.onNodeWithText("Книга 10 мин").assertIsDisplayed()
            compose.onNodeWithText("Исходный срок:",substring=true).assertIsDisplayed()
            compose.onNodeWithTag("sync-historical-closed").performScrollTo().assertTextContains("Сохранить закрытое состояние")
            compose.onNodeWithTag("sync-historical-variant-0").performScrollTo().assertTextContains("Действие: Перенесено")
            compose.onNodeWithTag("sync-historical-variant-1").performScrollTo().assertTextContains("Действие: Отложено")
            compose.onNodeWithTag("sync-conflict-apply").assertIsNotEnabled()
            compose.onNodeWithTag("sync-historical-variant-1").performScrollTo().performClick()
            compose.onNodeWithText("Выбранный срок сохранится отдельно",substring=true).performScrollTo().assertIsDisplayed()
            capture("sync-historical-review-dark")
            compose.onNodeWithTag("sync-conflict-apply").performScrollTo().performClick()
            compose.runOnIdle { assertEquals(listOf(v2),decisions);dark.value=false }
            compose.onNodeWithTag("sync-historical-closed").performScrollTo().performClick()
            capture("sync-historical-review-light")
            compose.onNodeWithTag("sync-conflict-apply").performScrollTo().performClick()
            compose.runOnIdle { assertEquals(listOf(v2,null),decisions) }
        }
    }

    @Test
    fun compactDialogScrollsToEveryActionAndShowsProgressAndFeedback() {
        val conflict = SyncConflictView(
            kind = ConflictKind.OCCURRENCE, recordId = "test", snapshot = null, series = null,
            title = "Длинное название напоминания для проверки переноса текста ".repeat(4),
            original = "14 декабря, 08:00", local = "отложено до 21:04", remote = "выполнено",
            localChanged = "14 декабря, 12:00", remoteChanged = "14 декабря, 12:01",
            device = "ПК", detected = "14 декабря, 12:05",
            consequence = "Выбранный вариант будет отправлен на другие устройства.",
            localAction = ReminderOccurrenceEntity("test", "work", "2026-12-14T08:00:00", "snoozed", "2099-12-14T21:04:00"),
            remoteAction = ReminderOccurrenceEntity("test", "work", "2026-12-14T08:00:00", "completed", "2026-12-14T12:01:00")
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
                                conflict = conflict, busy = busy.value,
                                progress = phase.value, feedback = feedback.value,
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
            val apply = compose.onNodeWithTag("sync-conflict-apply")
            val later = compose.onNodeWithTag("sync-conflict-later")
            keep.assertTextContains("На этом устройстве")
            keep.assertTextContains("Действие: Отложено")
            accept.assertTextContains("Действие: Выполнено")
            accept.assertTextContains("В облаке")
            later.assertTextEquals("Решить позже")
            apply.assertIsNotEnabled()
            val metadata = compose.onNodeWithText("Изменено на телефоне · 14 декабря, 12:00")
            metadata.assertDoesNotExist()
            compose.onNodeWithText("Подробнее").performScrollTo().performClick()
            metadata.performScrollTo().assertIsDisplayed()
            compose.onNodeWithText(conflict.consequence).performScrollTo().assertIsDisplayed()
            compose.onNodeWithText("Скрыть подробности").performScrollTo().performClick()
            metadata.assertDoesNotExist()
            compose.runOnIdle { assertTrue(decisions.isEmpty() && !deferred) }
            for ((button, error) in listOf(keep to "Запись изменилась.", accept to "Нет связи с облаком.")) {
                button.performScrollTo().assertIsDisplayed().performTouchInput { click() }
                button.assertIsSelected()
                compose.runOnIdle { assertEquals(if (button == keep) 0 else 1,decisions.size) }
                apply.performScrollTo().assertIsEnabled().performTouchInput { click() }
                for ((step, label) in listOf(
                    ConflictProgress.WAITING to "Ждём завершения другого обмена…",
                    ConflictProgress.CHECKING to "Проверяем изменения в облаке…",
                    ConflictProgress.APPLYING to "Сохраняем решение на телефоне…"
                )) {
                    compose.runOnIdle { phase.value = step }
                    val progress = compose.onNodeWithText(label).assertIsDisplayed()
                    assertEquals(LiveRegionMode.Polite, progress.fetchSemanticsNode().config[SemanticsProperties.LiveRegion])
                    listOf(keep, accept, later, apply).forEach { it.assertIsNotEnabled() }
                }
                compose.runOnIdle { feedback.value = error; busy.value = false }
                compose.onNodeWithText(error).assertIsDisplayed()
                compose.onNodeWithText("Сохраняем решение на телефоне…").assertDoesNotExist()
                apply.assertIsNotEnabled()
            }
            later.performScrollTo().assertIsDisplayed().performTouchInput { click() }
            compose.runOnIdle { assertTrue(deferred); assertEquals(listOf(true,false),decisions) }
        }
    }

    @Test fun seriesVersionCardsOfferBothChoicesAndExplainConsequencesInBothThemes() {
        val local = ReminderEntity("series","Оплатить коммунальные услуги", "2026-12-13T12:25:00","once",true,null,null)
        val remote = local.copy(dueLocal = "2026-12-26T12:25:00")
        val snapshot = SeriesConflictSnapshot("series",SeriesConflictCodec.SCHEDULE,
            ReminderSyncCodec.encode(local),ReminderSyncCodec.encode(remote),20L,"cloud-peer",10L,"local-peer",1L)
        val seed = SyncConflictView(ConflictKind.SERIES,"series",null,snapshot,local.title,"Изменение расписания",
            "расписание 13 декабря", "расписание 26 декабря", "—","—","cloud-peer","25 декабря, 09:30",
            "Нельзя заменить расписание с отметкой доставки. Можно оставить местное расписание.",deletionBlocked = true,
            cloudUnavailableReason = "Уведомление уже показано. Нельзя безопасно заменить срок. Оставьте местный вариант или проверьте обмен позже.")
        val view = mutableStateOf(seed)
        val dark = mutableStateOf(true)
        val decisions = mutableListOf<Boolean>()
        var later = false
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                activity.setContent { PocketHubTheme(dark = dark.value) {
                    SyncConflictDialog(view.value,false,
                        onResolve = { decisions.add(it) },onDismiss = { later = true },
                        modifier = Modifier.sizeIn(maxWidth = comparisonWidth))
                } }
            }
            val localCard = compose.onNodeWithTag("sync-conflict-keep")
            val cloudCard = compose.onNodeWithTag("sync-conflict-accept")
            val apply = compose.onNodeWithTag("sync-conflict-apply")
            compose.onNodeWithTag("sync-conflict-title").assertTextEquals(local.title)
            localCard.assertTextContains("Срок: 13 декабря 2026, 12:25")
            cloudCard.assertTextContains("Срок: 26 декабря 2026, 12:25")
            compose.onNodeWithText("Повторение:", substring = true).assertDoesNotExist()
            compose.onNodeWithText("Название:", substring = true).assertDoesNotExist()
            compose.onNodeWithText("Активность:", substring = true).assertDoesNotExist()
            localCard.assertIsEnabled(); cloudCard.assertIsEnabled()
            apply.assertIsNotEnabled()
            capture("sync-conflict-series-dark-verified")
            compose.onNodeWithTag("sync-conflict-details").performScrollTo().performClick()
            compose.onNodeWithText("Другое устройство · cloud-peer").performScrollTo().assertIsDisplayed()
            capture("sync-conflict-series-dark-details")
            compose.onNodeWithTag("sync-conflict-details").performScrollTo().performClick()
            compose.runOnIdle { view.value = seed.copy(deletionBlocked = false) }
            localCard.assertIsEnabled(); cloudCard.assertIsEnabled()
            // A normal one-field conflict fits in one compact portrait dialog.
            // At the standard font size the 48dp controls share one footer row.
            compose.onNodeWithTag("sync-conflict-title").performScrollTo()
            capture("sync-conflict-series-dark-normal")
            val laterButton = compose.onNodeWithTag("sync-conflict-later")
            val applyBounds = apply.performScrollTo().fetchSemanticsNode().boundsInRoot
            val laterBounds = laterButton.fetchSemanticsNode().boundsInRoot
            assertTrue("Footer actions share a horizontal row at normal font size", kotlin.math.abs(applyBounds.top - laterBounds.top) < 2f && laterBounds.right <= applyBounds.left)
            compose.runOnIdle { dark.value = false }
            cloudCard.performScrollTo().assertIsEnabled().performClick()
            cloudCard.assertIsSelected()
            compose.runOnIdle { assertTrue(decisions.isEmpty()) }
            compose.onNodeWithText("Выбранное расписание будет отправлено всем устройствам. Несовместимые открытые срабатывания отменятся.").performScrollTo().assertIsDisplayed()
            capture("sync-conflict-series-light-selected")
            apply.performScrollTo().performClick()
            compose.runOnIdle { assertEquals(listOf(false),decisions) }
            // A previously held local deletion and its cloud alternative are both explicit decisions.
            compose.runOnIdle {
                view.value = seed.copy(series = snapshot.copy(kind = SeriesConflictCodec.QUEUED_DELETE,
                    localPayload = null),local = "удаление приостановлено",remote = "напоминание в облаке",deletionBlocked = false)
            }
            localCard.assertIsEnabled(); cloudCard.assertIsEnabled()
            apply.assertIsNotEnabled()
            localCard.performScrollTo().performClick()
            compose.onNodeWithText("Напоминание будет удалено на всех устройствах.").performScrollTo().assertIsDisplayed()
            capture("sync-conflict-queued-delete-light")
            apply.performScrollTo().assertIsEnabled().performClick()
            compose.runOnIdle { assertEquals(listOf(false,true),decisions) }
            cloudCard.performScrollTo().performClick()
            compose.onNodeWithText("Облачная версия восстановит напоминание; местное удаление отменится.").performScrollTo().assertIsDisplayed()
            compose.onNodeWithTag("sync-conflict-later").performScrollTo().performClick()
            compose.runOnIdle { assertTrue(later); assertEquals(listOf(false,true),decisions) }
        }
    }

    @Test fun ordinaryOccurrenceComparisonUsesSingleApplyAndCompactScreenshots() {
        val local = ReminderOccurrenceEntity("occ","work","2026-12-25T12:00:00","moved","2099-12-25T14:00:00")
        val cloud = local.copy(state = "snoozed",effectiveLocal = "2099-12-25T13:30:00")
        val view = SyncConflictView(ConflictKind.OCCURRENCE,"occ",null,null,"Позвонить в мастерскую",
            "25 декабря, 12:00","перенесено","отложено","25 декабря, 09:00","25 декабря, 09:01","peer","25 декабря, 09:05",
            "Решение отправится всем устройствам.",local,cloud)
        val dark = mutableStateOf(true)
        val decisions = mutableListOf<Boolean>()
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                activity.setContent { PocketHubTheme(dark = dark.value) {
                    SyncConflictDialog(view,false,onResolve = { decisions.add(it) },onDismiss = {},
                        modifier = Modifier.sizeIn(maxWidth = comparisonWidth))
                } }
            }
            val keep = compose.onNodeWithTag("sync-conflict-keep")
            val accept = compose.onNodeWithTag("sync-conflict-accept")
            keep.assertTextContains("Действие: Перенесено"); accept.assertTextContains("Действие: Отложено")
            capture("sync-conflict-occurrence-dark")
            compose.runOnIdle { dark.value = false }
            keep.performScrollTo().performClick()
            keep.assertIsSelected()
            capture("sync-conflict-occurrence-light-selected")
            compose.runOnIdle { assertTrue(decisions.isEmpty()) }
            compose.onNodeWithTag("sync-conflict-apply").performScrollTo().performClick()
            compose.runOnIdle { assertEquals(listOf(true),decisions) }
        }
    }
    @Test fun invalidOccurrenceChoiceExplainsStandaloneAndCanChooseEither() {
        val local = ReminderOccurrenceEntity("occ","work","2026-12-25T12:00:00","moved","2099-12-25T14:00:00")
        val cloud = local.copy(state = "snoozed",effectiveLocal = "2099-12-25T13:30:00")
        val view = SyncConflictView(ConflictKind.OCCURRENCE,"occ",null,null,"Проверить Inbox",
            "25 декабря, 12:00","перенесено","отложено","—","—","peer","25 декабря, 09:05",
            "Серия не изменится.",local,cloud,detachedLocal = true,detachedCloud = true,invalidOccurrence = true)
        val decisions = mutableListOf<Boolean>()
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                activity.setContent { PocketHubTheme(dark = true) {
                    SyncConflictDialog(view,false,onResolve = { decisions.add(it) },onDismiss = {},
                        modifier = Modifier.sizeIn(maxWidth = comparisonWidth))
                } }
            }
            val apply = compose.onNodeWithTag("sync-conflict-apply")
            apply.assertIsNotEnabled()
            for ((tag,choice) in listOf("sync-conflict-keep" to true,"sync-conflict-accept" to false)) {
                val card = compose.onNodeWithTag(tag).performScrollTo().assertIsEnabled()
                card.performClick(); card.assertIsSelected()
                compose.onNodeWithText("Выбранный срок сохранится как отдельное одноразовое напоминание. Старое срабатывание закроется; серия не изменится.")
                    .performScrollTo().assertIsDisplayed()
                capture(if (choice) "sync-conflict-detached-local" else "sync-conflict-detached-cloud")
                apply.performScrollTo().assertIsEnabled().performClick()
            }
            compose.runOnIdle { assertEquals(listOf(true,false),decisions) }
        }
    }

}
