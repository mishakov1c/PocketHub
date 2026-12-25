package dev.mishakov.pockethub

import android.graphics.Bitmap
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import dev.mishakov.pockethub.sync.InboxLocalState
import dev.mishakov.pockethub.sync.InboxStatus
import dev.mishakov.pockethub.sync.InboxCommand
import dev.mishakov.pockethub.ui.settings.InboxTransitionCard
import dev.mishakov.pockethub.ui.theme.HubCard
import dev.mishakov.pockethub.ui.theme.HubSpacing
import dev.mishakov.pockethub.ui.theme.PocketHubTheme
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class InboxCompatibilityCardTest {
    @get:Rule val compose = createEmptyComposeRule()

    private fun capture(name: String) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        if (InstrumentationRegistry.getArguments().getString("captureScreenshots") != "true") return
        compose.waitForIdle()
        val bitmap = requireNotNull(instrumentation.uiAutomation.takeScreenshot())
        try {
            val folder = InstrumentationRegistry.getArguments().getString("screenshotDirectory") ?: "screenshots"
            File(requireNotNull(instrumentation.targetContext.getExternalFilesDir(folder)), "$name.png").outputStream().use {
                check(bitmap.compress(Bitmap.CompressFormat.PNG,100,it))
            }
        } finally { bitmap.recycle() }
    }

    @Test fun activeCardMatchesOtherCardsAndHidesObsoleteReadinessWithoutHidingWarnings() {
        val local = mutableStateOf(InboxLocalState(prepared = "pre", active = "active"))
        val status = InboxStatus("active", true, 2, 2, true, false, false, 0, emptyList(), 0, 0, false)
        val width = mutableStateOf(320.dp)
        val commands = mutableListOf<InboxCommand>()
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                activity.setContent {
                    PocketHubTheme {
                        Column(Modifier.widthIn(max = width.value).fillMaxWidth().verticalScroll(rememberScrollState())) {
                            HubCard(Modifier.fillMaxWidth().padding(horizontal = HubSpacing.page)) {
                                Column(Modifier.fillMaxWidth().testTag("reference-card").padding(HubSpacing.card)) {
                                    Text("Диагностика")
                                }
                            }
                            InboxTransitionCard(local.value, status, true, null, { commands.add(it) }, { commands.add(it) })
                        }
                    }
                }
            }
            for (size in listOf(320.dp, 430.dp)) {
                compose.runOnIdle { width.value = size }
                val reference = compose.onNodeWithTag("reference-card").fetchSemanticsNode().boundsInRoot
                val card = compose.onNodeWithTag("inbox-compatibility-card").fetchSemanticsNode().boundsInRoot
                assertEquals(reference.left, card.left, 1f)
                assertEquals(reference.right, card.right, 1f)
                compose.onNodeWithText("Новый формат активирован.").assertIsDisplayed()
                compose.onNodeWithText("Проверить готовность").assertDoesNotExist()
                compose.onNodeWithText("Проверить совместимость").assertDoesNotExist()
                compose.onNodeWithText("Устройств:", substring = true).assertDoesNotExist()
                compose.onNodeWithText("Начать подготовку").assertDoesNotExist()
                compose.onNodeWithText("Активировать новый формат").assertDoesNotExist()
                capture("inbox-compatibility-active-${size.value.toInt()}")
            }
            compose.runOnIdle { local.value = local.value.copy(blocked = true) }
            compose.onNodeWithText("Обнаружено несовместимое состояние.", substring = true).assertIsDisplayed()
            capture("inbox-compatibility-blocked")
            compose.onNodeWithText("Проверить совместимость").performScrollTo().performClick()
            compose.runOnIdle { assertEquals(listOf(InboxCommand.CHECK), commands.toList()) }
            compose.runOnIdle { local.value = local.value.copy(stale = setOf("stale-head")) }
            compose.onNodeWithText("Обнаружено устройство со старой версией.", substring = true).assertIsDisplayed()
            compose.onNodeWithText("Проверить восстановление").performScrollTo().performClick()
            compose.runOnIdle { assertEquals(listOf(InboxCommand.CHECK, InboxCommand.RECOVER), commands.toList()) }
            compose.runOnIdle { local.value = InboxLocalState() }
            compose.onNodeWithText("Проверить готовность").performScrollTo().assertIsDisplayed()
            compose.onNodeWithText("Начать подготовку").performScrollTo().assertIsDisplayed()
        }
    }
}
