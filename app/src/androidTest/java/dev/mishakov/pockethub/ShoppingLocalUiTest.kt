package dev.mishakov.pockethub

import androidx.activity.compose.setContent
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.mishakov.pockethub.modules.PocketHubModule
import dev.mishakov.pockethub.shopping.*
import dev.mishakov.pockethub.ui.shopping.ShoppingScreen
import dev.mishakov.pockethub.ui.theme.PocketHubTheme
import java.io.File
import java.util.concurrent.ConcurrentHashMap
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
                val tile = hasText("Списки") or hasText("Lists")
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
                await("shopping-quick-name")
                compose.onNodeWithTag("shopping-quick-name").performTextInput("Чай")
                compose.onNodeWithTag("shopping-composer-quantity").performTextInput("2 пачки")
                compose.onNodeWithTag("shopping-quick-add").performClick()
                await("shopping-row")
                compose.onNodeWithText("2 пачки").assertIsDisplayed()
                compose.onNodeWithTag("shopping-check").performClick()
                await("shopping-purchased")
                compose.onNodeWithTag("shopping-purchased").performClick()
                compose.onNodeWithText("Чай").assertDoesNotExist()
                compose.onNode(hasContentDescription("Новый список") or hasContentDescription("New list")).performClick()
                add("Второй список")
                val quickName = compose.onNodeWithTag("shopping-quick-name")
                val quickAdd = compose.onNodeWithTag("shopping-quick-add")
                quickAdd.assertIsNotEnabled()
                quickName.performTextInput("Зарядное устройство")
                quickAdd.assertIsEnabled().performClick()
                compose.waitUntil(10_000) {
                    compose.onAllNodes(hasText("Зарядное устройство") and !hasTestTag("shopping-quick-name")).fetchSemanticsNodes().size == 1
                }
                quickAdd.assertIsNotEnabled()
                quickName.performTextInput("Документы")
                quickName.performImeAction()
                compose.waitUntil(10_000) {
                    compose.onAllNodes(hasText("Документы") and !hasTestTag("shopping-quick-name")).fetchSemanticsNodes().size == 1
                }
                activity.recreate()
                await("shopping-row")
                compose.onNodeWithText("Зарядное устройство").assertIsDisplayed()
                compose.onNodeWithText("Документы").assertIsDisplayed()
                compose.onNodeWithText("Тестовый список").performClick()
                await("shopping-purchased")
                compose.onNodeWithText("Чай").assertDoesNotExist()
                compose.onNodeWithTag("shopping-purchased").performClick()
                compose.onNodeWithText("Чай").assertIsDisplayed()
                compose.onNodeWithText("2 пачки").assertIsDisplayed()
                val lists = ShoppingLocal(context).read().lists
                assertEquals(2, lists.size)
                assertNull(lists.flatMap { it.items }.single { it.title == "Зарядное устройство" }.quantity)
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
    @Test fun cloudPreviewRequiresConsentAndDisableKeepsTheLocalList() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        check(app.packageName == "dev.mishakov.pockethub.release.dev")
        val file = File(app.noBackupFilesDir, "shopping-local-v1.json")
        assertFalse(file.exists())
        val local = ShoppingLocal(app)
        val data = ConcurrentHashMap<String, String>()
        val remote = object : ShoppingRemote {
            @Volatile var proved = false
            override suspend fun list(): List<String>? = if (proved) data.keys.toList() else null
            override suspend fun read(name: String) = data.getValue(name)
            override suspend fun prove(create: Boolean) { check(proved || create); proved = true }
            override suspend fun upload(name: String, body: String) { check(proved && data.putIfAbsent(name, body) == null) }
        }
        val cloud = ShoppingCloud(local) {
            ShoppingEndpoint("00000000-0000-4000-8000-000000000064", "a".repeat(64), remote)
        }
        fun tag(name: String) = compose.onNodeWithTag("shopping-" + name)
        fun await(name: String) = compose.waitUntil(10_000) {
            compose.onAllNodes(hasTestTag("shopping-" + name)).fetchSemanticsNodes().isNotEmpty()
        }
        try {
            local.mutate { it.copy(lists = listOf(ShoppingLocalList(
                title = "Synthetic cart", items = listOf(ShoppingLocalItem(title = "Synthetic apples", quantity = "2 kg"))))) }
            ActivityScenario.launch(MainActivity::class.java).use { activity ->
                activity.onActivity { screen ->
                    screen.setContent { PocketHubTheme(false) { ShoppingScreen(onBack = {}, local = local, transfer = cloud) } }
                }
                await("row")
                tag("cloud").performClick()
                await("preview-cloud")
                tag("preview-cloud").performScrollTo().assertIsNotEnabled()
                assertNull(local.read().history)
                assertFalse(remote.proved)
                tag("confirm-private").performScrollTo().performClick()
                tag("preview-cloud").performScrollTo().performClick()
                await("enable-cloud")
                assertNull(local.read().history)
                assertFalse(remote.proved)
                tag("enable-cloud").performScrollTo().performClick()
                await("disable-cloud")
                assertTrue(remote.proved)
                assertEquals(2, data.size)
                assertEquals(0, local.read().history!!.pending)
                tag("disable-cloud").performScrollTo().performClick()
                await("preview-cloud")
                assertFalse(local.read().history!!.active)
                assertEquals("2 kg", local.read().lists.single().items.single().quantity)
                assertEquals(2, data.size)
            }
        } finally {
            file.delete()
            File(file.path + ".bak").delete()
            File(file.path + ".new").delete()
        }
    }

}
