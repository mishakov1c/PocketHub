package dev.mishakov.pockethub

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.mishakov.pockethub.modules.PocketHubModule
import dev.mishakov.pockethub.shopping.ShoppingLocal
import java.io.File
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ShoppingLocalUiTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test fun disabledByDefaultAndTwoListsSurviveRestart() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName == "dev.mishakov.pockethub.release.dev")
        val file = File(context.noBackupFilesDir, "shopping-local-v1.json")
        assertFalse(file.exists())
        assertFalse(File(file.path + ".bak").exists())
        assertFalse(PocketHubModule.isEnabled(context, PocketHubModule.SHOPPING))
        fun await(tag: String) = compose.waitUntil(10_000) {
            compose.onAllNodes(hasTestTag(tag)).fetchSemanticsNodes().isNotEmpty()
        }
        fun add(name: String, quantity: String? = null) {
            compose.onNodeWithTag("shopping-name").performTextInput(name)
            if (quantity != null) compose.onNodeWithTag("shopping-quantity").performTextInput(quantity)
            compose.onNodeWithTag("shopping-save").performClick()
            compose.waitUntil(10_000) {
                compose.onAllNodes(hasTestTag("shopping-save")).fetchSemanticsNodes().isEmpty()
            }
        }
        try {
            ActivityScenario.launch(MainActivity::class.java).use { activity ->
                val tile = hasText("Списки покупок") or hasText("Shopping lists")
                compose.onNode(tile).assertDoesNotExist()
                compose.onNodeWithContentDescription("Настройки").performClick()
                compose.onNodeWithTag("settings-shopping").performScrollTo().performClick()
                compose.onNodeWithTag("settings-shopping-enabled").performClick()
                compose.onNodeWithContentDescription("Назад").performClick()
                compose.onNodeWithContentDescription("Назад").performClick()
                compose.onNode(tile).performScrollTo().performClick()
                await("shopping-add")
                compose.onNodeWithTag("shopping-add").performClick()
                add("Тестовый список")
                compose.onNodeWithTag("shopping-add").performClick()
                add("Чай", "2 пачки")
                compose.onNodeWithText("2 пачки").assertIsDisplayed()
                compose.onNodeWithTag("shopping-check").performClick()
                await("shopping-purchased")
                compose.onNodeWithTag("shopping-purchased").performClick()
                compose.onNodeWithText("Чай").assertDoesNotExist()
                compose.onNode(hasContentDescription("Новый список") or hasContentDescription("New list")).performClick()
                add("Второй список")
                compose.onNodeWithTag("shopping-add").performClick()
                add("Яблоки")
                activity.recreate()
                await("shopping-edit")
                compose.onNodeWithText("Яблоки").assertIsDisplayed()
                compose.onNodeWithText("Тестовый список").performClick()
                await("shopping-purchased")
                compose.onNodeWithText("Чай").assertDoesNotExist()
                compose.onNodeWithTag("shopping-purchased").performClick()
                compose.onNodeWithText("Чай").assertIsDisplayed()
                compose.onNodeWithText("2 пачки").assertIsDisplayed()
                assertEquals(2, ShoppingLocal(context).read().lists.size)
            }
        } finally {
            PocketHubModule.setEnabled(context, PocketHubModule.SHOPPING, false)
            check(context.getSharedPreferences("pockethub-modules", 0).edit()
                .remove("enabled-shopping").commit())
            file.delete()
            File(file.path + ".bak").delete()
            File(file.path + ".new").delete()
        }
    }
}
