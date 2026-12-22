package dev.mishakov.pockethub

import android.content.ContextWrapper
import android.graphics.Bitmap
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.mishakov.pockethub.shopping.ShoppingCloud
import dev.mishakov.pockethub.shopping.ShoppingLocal
import dev.mishakov.pockethub.shopping.ShoppingLocalList
import java.io.File
import dev.mishakov.pockethub.ui.shopping.*
import dev.mishakov.pockethub.ui.theme.PocketHubTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SharedListsPaneTest {
    @get:Rule val compose = createEmptyComposeRule()

    private fun withContent(content: @Composable () -> Unit, verify: () -> Unit) {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { it.setContent(content = content) }
            verify()
        }
    }

    @Test fun pairCheckStartsOnlyOnRequestAndHidesRowsAfterDeniedAccess() {
        var calls = 0
        withContent(content = {
            PocketHubTheme(true) {
                PairCheckDialog(onClose = {}) {
                    calls++
                    throw dev.mishakov.pockethub.shopping.PairFailure(
                        dev.mishakov.pockethub.shopping.PairProblem.ACCESS
                    )
                }
            }
        }) {
            compose.onNodeWithTag("pair-refresh").assertIsNotEnabled()
            compose.onNodeWithTag("pair-code").performTextInput("012345678901")
            compose.onNodeWithText("AS-Test-012345678901").assertExists()
            compose.onNodeWithTag("pair-start").assertIsEnabled()
            compose.runOnIdle { assertEquals(0, calls) }
            compose.onNodeWithTag("pair-refresh").performScrollTo().performClick()
            compose.waitUntil(5_000) { compose.onAllNodes(hasTestTag("pair-error")).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("pair-mark-egg").assertDoesNotExist()
            compose.runOnIdle { assertEquals(1, calls) }
        }
    }

    @Test fun unknownProviderDoesNotExposeUnverifiedRowsOrWriteActions() {
        withContent(content = {
            PocketHubTheme(true) {
                SharedListsPane(SharedListsUi(rows = listOf(SharedListsRowUi("stale", "Stale")),
                    create = { error("Unverified create called") }))
            }
        }) {
            compose.onNodeWithTag("shopping-shared-disconnected").assertIsDisplayed()
            compose.onNodeWithTag("shopping-shared-list-stale").assertDoesNotExist()
            compose.onNodeWithTag("pair-open").performClick()
            compose.onNodeWithTag("pair-code").assertExists()
        }
    }

    @Test fun openingGroupDoesNotAcknowledgeAListButOpeningRowPassesExactCursor() {
        val opened = mutableListOf<Pair<String, String?>>()
        withContent(content = {
            PocketHubTheme(true) {
                var show by remember { mutableStateOf(false) }
                Column {
                    SharedListsSelector(show, true) { show = it }
                    if (show) SharedListsPane(SharedListsUi(
                        connection = SharedListsConnection.VERIFIED,
                        rows = listOf(SharedListsRowUi("one", "Trip", "seen-up-to-this-revision")),
                        openList = { id, cursor -> opened += id to cursor },
                    ))
                }
            }
        }) {
            compose.onNodeWithTag("shopping-shared-segment").performClick()
            compose.runOnIdle { assertEquals(0, opened.size) }
            compose.onNodeWithTag("shopping-shared-list-one").performClick()
            compose.runOnIdle { assertEquals(listOf("one" to "seen-up-to-this-revision"), opened) }
        }
    }

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext

    private fun capture(name: String) {
        val args = InstrumentationRegistry.getArguments()
        if (args.getString("captureScreenshots") != "true") return
        compose.waitForIdle()
        val image = requireNotNull(instrumentation.uiAutomation.takeScreenshot())
        try {
            val directory = requireNotNull(app.getExternalFilesDir(args.getString("screenshotDirectory") ?: "screenshots"))
            File(directory, "shared-lists-$name.png").outputStream().use {
                check(image.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
        } finally {
            image.recycle()
        }
    }

    private fun settings(label: Int) = compose.onNodeWithText(app.getString(label))

    @Test fun syntheticSharedPanelsInBothThemes() {
        val directory = java.nio.file.Files.createTempDirectory(app.cacheDir.toPath(), "shared-screen-fixture").toFile()
        val fixtureContext = object : ContextWrapper(app) {
            override fun getNoBackupFilesDir(): File = directory
        }
        val local = ShoppingLocal(fixtureContext)
        val transfer = ShoppingCloud(local) { null }
        try {
            listOf(true, false).forEach { dark ->
                val theme = if (dark) "dark" else "light"
                withContent(content = {
                    PocketHubTheme(dark) {
                        ShoppingScreen(onBack = {}, local = local, transfer = transfer,
                            sharedUi = SharedListsUi())
                    }
                }) {
                    compose.onNodeWithTag("shopping-shared-segment").performClick()
                    compose.onNodeWithTag("shopping-shared-disconnected").assertIsDisplayed()
                    capture("unbound-$theme")
                }

                val preferences = SharedListsPreferences()
                var opened: Pair<String, String?>? = null
                withContent(content = {
                    PocketHubTheme(dark) {
                        var prefs by remember { mutableStateOf(preferences) }
                        ShoppingScreen(onBack = {}, local = local, transfer = transfer, sharedUi = SharedListsUi(
                                connection = SharedListsConnection.VERIFIED,
                                provider = "Fixture", folder = "Совместная папка · тест",
                                participants = "2",
                                rows = listOf(SharedListsRowUi("market", "Продукты", "fixture-r7", listOf(
                                    SharedListsItemUi("milk", "Молоко", "2 л", false, true),
                                    SharedListsItemUi("bread", "Хлеб", null, true),
                                )), SharedListsRowUi("trip", "В поездку")),
                                preferences = prefs, savePreferences = { prefs = it },
                                openList = { id, cursor -> opened = id to cursor },
                        ))
                    }
                }) {
                    compose.onNodeWithTag("shopping-shared-segment").performClick()
                    compose.onNodeWithTag("shopping-shared-list-market").assertIsDisplayed()
                    compose.runOnIdle { assertEquals(null, opened) }
                    capture("unread-$theme")
                    compose.onNodeWithTag("shopping-shared-list-market").performClick()
                    compose.onNodeWithText("Молоко").assertIsDisplayed()
                    compose.runOnIdle { assertEquals("market" to "fixture-r7", opened) }
                    capture("row-$theme")
                    settings(R.string.shopping_share_sync).performClick()
                    compose.onNodeWithText(app.getString(R.string.shopping_share_folder, "Совместная папка · тест")).assertIsDisplayed()
                    settings(R.string.shopping_share_manage_access).assertDoesNotExist()
                    capture("folder-$theme")
                    settings(android.R.string.cancel).performClick()
                    settings(R.string.shopping_share_notifs).performClick()
                    settings(R.string.shopping_share_notify_added).assertIsDisplayed()
                    settings(R.string.shopping_share_notify_names).assertIsDisplayed()
                    capture("preferences-$theme")
                    settings(android.R.string.cancel).performClick()
                }
            }
        } finally {
            check(directory.deleteRecursively())
        }
    }

    @Test fun personalToSharedPrivacyConsentDoesNotShareOnDismiss() {
        check(app.packageName == "dev.mishakov.pockethub.release.dev")
        val directory = java.nio.file.Files.createTempDirectory(app.cacheDir.toPath(), "shared-ui-fixture").toFile()
        val fixtureContext = object : ContextWrapper(app) {
            override fun getNoBackupFilesDir(): File = directory
        }
        val local = ShoppingLocal(fixtureContext)
        val transfer = ShoppingCloud(local) { null }
        val personal = ShoppingLocalList(title = "Личный список · тест")
        local.mutate { it.copy(lists = listOf(personal), selectedListId = personal.id) }
        var calls = 0
        try {
            listOf(true, false).forEach { dark ->
                withContent(content = {
                    PocketHubTheme(dark) {
                        ShoppingScreen(onBack = {}, local = local, transfer = transfer, sharedUi = SharedListsUi(
                            connection = SharedListsConnection.VERIFIED,
                            makeShared = { calls++ },
                        ))
                    }
                }) {
                    compose.waitUntil(10_000) {
                        compose.onAllNodes(hasTestTag("shopping-list-menu")).fetchSemanticsNodes().isNotEmpty()
                    }
                    compose.onNodeWithTag("shopping-list-menu").performClick()
                    compose.onNodeWithTag("shopping-make-shared").assertIsEnabled().performClick()
                    compose.onNodeWithText(app.getString(R.string.shopping_share_consent, personal.title)).assertIsDisplayed()
                    compose.runOnIdle { assertEquals(0, calls) }
                    capture("privacy-${if (dark) "dark" else "light"}")
                    settings(android.R.string.cancel).performClick()
                    compose.runOnIdle { assertEquals(0, calls) }
                    assertEquals(personal.id, local.read().lists.single().id)
                }
            }
        } finally {
            check(directory.deleteRecursively())
        }
    }

}
