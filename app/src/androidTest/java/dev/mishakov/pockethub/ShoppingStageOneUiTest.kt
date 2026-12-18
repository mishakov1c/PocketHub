package dev.mishakov.pockethub

import android.graphics.Bitmap
import androidx.activity.compose.setContent
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.mishakov.pockethub.shopping.*
import dev.mishakov.pockethub.ui.shopping.ShoppingScreen
import dev.mishakov.pockethub.ui.theme.PocketHubTheme
import java.io.File
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ShoppingStageOneUiTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext
    private fun tag(value: String) = compose.onNodeWithTag("shopping-" + value)
    private fun awaitTag(value: String) = compose.waitUntil(10_000) {
        compose.onAllNodes(hasTestTag("shopping-" + value)).fetchSemanticsNodes().isNotEmpty()
    }

    private fun screenshot(name: String) {
        val args = InstrumentationRegistry.getArguments()
        if (args.getString("captureScreenshots") != "true") return
        compose.waitForIdle()
        val image = requireNotNull(instrumentation.uiAutomation.takeScreenshot())
        try {
            val dir = requireNotNull(app.getExternalFilesDir(args.getString("screenshotDirectory") ?: "screenshots"))
            File(dir, "lists-stage-one-$name.png").outputStream().use {
                check(image.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
        } finally {
            image.recycle()
        }
    }

    @Test fun emptyAndPopulatedScreensUseRealComposablesAndKeepLocalData() {
        check(app.packageName == "dev.mishakov.pockethub.release.dev")
        val file = File(app.noBackupFilesDir, "shopping-local-v1.json")
        val files = listOf(file, File(file.path + ".bak"), File(file.path + ".new"))
        assertTrue(files.none(File::exists))
        val local = ShoppingLocal(app)
        val offline = ShoppingCloud(local) { null }
        fun runScreen(dark: Boolean, action: () -> Unit) {
            ActivityScenario.launch(MainActivity::class.java).use { activity ->
                activity.onActivity { screen ->
                    screen.setContent {
                        PocketHubTheme(dark) { ShoppingScreen(onBack = {}, local = local, transfer = offline) }
                    }
                }
                awaitTag("cloud")
                action()
            }
        }
        try {
            runScreen(true) {
                tag("quick-name").assertDoesNotExist()
                screenshot("01-empty-dark")
                tag("add").performClick()
                awaitTag("save")
                screenshot("02-create-dark")
                tag("name").performTextInput("Travel")
                tag("save").performClick()
                awaitTag("quick-name")
                screenshot("03-empty-list-dark")
                tag("quick-name").performTextInput("Charging cable")
                tag("composer-quantity").performTextInput("2 шт.")
                tag("quick-add").performClick()
                awaitTag("row")
                tag("progress").assertIsDisplayed()
                compose.onNodeWithText("2 шт.").assertIsDisplayed()
                val rowHeight = tag("row").fetchSemanticsNode().boundsInRoot.height
                tag("row").performTouchInput { swipeLeft() }
                awaitTag("swipe-edit")
                tag("swipe-delete").assertIsDisplayed()
                assertEquals(rowHeight, tag("row").fetchSemanticsNode().boundsInRoot.height, 0.5f)
                screenshot("03b-swipe-dark")
                tag("row").performTouchInput { swipeRight() }
                tag("swipe-edit").assertDoesNotExist()
                assertEquals("2 шт.", local.read().lists.single().items.single().quantity)
                tag("check").performClick()
                awaitTag("purchased")
                screenshot("04-completed-dark")
            }
            runScreen(false) {
                assertEquals("2 шт.", local.read().lists.single().items.single().quantity)
                assertTrue(local.read().lists.single().items.single().purchased)
                screenshot("05-reopened-light")
                tag("list-menu").performClick()
                awaitTag("clear-completed")
                screenshot("06-menu-light")
            }
            runScreen(false) {
                tag("cloud").performClick()
                awaitTag("cloud-status")
                screenshot("07-cloud-off-light")
                assertNull(local.read().history)
            }
        } finally {
            files.forEach { it.delete() }
        }
    }
    @Test fun unsafeCloudShowsErrorAndLeavesLocalListUnbound() {
        check(app.packageName == "dev.mishakov.pockethub.release.dev")
        val file = File(app.noBackupFilesDir, "shopping-local-v1.json")
        val files = listOf(file, File(file.path + ".bak"), File(file.path + ".new"))
        assertTrue(files.none(File::exists))
        val local = ShoppingLocal(app)
        var writes = 0
        val remote = object : ShoppingRemote {
            override suspend fun list(): List<String>? = null
            override suspend fun read(name: String): String = error("No remote files")
            override suspend fun prove(create: Boolean) {
                throw dev.mishakov.pockethub.sync.transport.ShoppingCreateOnlyUnverified(
                    dev.mishakov.pockethub.sync.transport.ShoppingCreateOnlyFailure.CONFLICT_ACCEPTED)
            }
            override suspend fun upload(name: String, body: String) { writes++; error("Unexpected remote write") }
        }
        val cloud = ShoppingCloud(local) {
            ShoppingEndpoint("00000000-0000-4000-8000-000000000064", "a".repeat(64), remote)
        }
        try {
            local.mutate { it.copy(lists = listOf(ShoppingLocalList(title = "Travel"))) }
            ActivityScenario.launch(MainActivity::class.java).use { activity ->
                activity.onActivity { screen ->
                    screen.setContent { PocketHubTheme(true) { ShoppingScreen(onBack = {}, local = local, transfer = cloud) } }
                }
                awaitTag("cloud")
                tag("cloud").performClick()
                awaitTag("confirm-private")
                tag("confirm-private").performScrollTo().performClick()
                tag("preview-cloud").performScrollTo().performClick()
                awaitTag("enable-cloud")
                screenshot("08-cloud-preview-dark")
                tag("enable-cloud").performScrollTo().performClick()
                val error = app.getString(R.string.shopping_unsafe_provider)
                compose.waitUntil(10_000) { compose.onAllNodesWithText(error).fetchSemanticsNodes().isNotEmpty() }
                screenshot("09-cloud-error-dark")
                assertNull(local.read().history)
                assertEquals("Travel", local.read().lists.single().title)
                assertEquals(0, writes)
            }
        } finally {
            files.forEach { it.delete() }
        }
    }

    @Test fun cloudShowsSuccessOnlyAfterVerifiedReadbackAndNeverForUnresolvedConflict() {
        check(app.packageName == "dev.mishakov.pockethub.release.dev")
        val file = File(app.noBackupFilesDir, "shopping-local-v1.json")
        val files = listOf(file, File(file.path + ".bak"), File(file.path + ".new"))
        assertTrue(files.none(File::exists))
        val local = ShoppingLocal(app)
        val item = ShoppingLocalItem(title = "Original")
        val list = ShoppingLocalList(title = "Travel", items = listOf(item))
        val entity = ShoppingEntity(list.id, item.id)
        val docs = java.util.concurrent.ConcurrentHashMap<String, String>()
        val uploadStarted = java.util.concurrent.atomic.AtomicBoolean()
        val release = java.util.concurrent.CountDownLatch(1)
        val space = "00000000-0000-4000-8000-000000000064"
        val remote = object : ShoppingRemote {
            @Volatile var exists = false
            override suspend fun list(): List<String>? = if (exists) docs.keys.toList() else null
            override suspend fun read(name: String): String = docs.getValue(name)
            override suspend fun prove(create: Boolean) {
                check(exists || create)
                exists = true
            }
            override suspend fun upload(name: String, body: String) {
                uploadStarted.set(true)
                check(release.await(15, java.util.concurrent.TimeUnit.SECONDS))
                check(docs.putIfAbsent(name, body) == null)
            }
        }
        val cloud = ShoppingCloud(local) { ShoppingEndpoint(space, "a".repeat(64), remote) }
        val complete = app.getString(R.string.shopping_sync_complete)
        val running = app.getString(R.string.shopping_sync_running)
        try {
            local.mutate { it.copy(lists = listOf(list), selectedListId = list.id) }
            ActivityScenario.launch(MainActivity::class.java).use { activity ->
                activity.onActivity { screen ->
                    screen.setContent { PocketHubTheme(true) { ShoppingScreen(onBack = {}, local = local, transfer = cloud) } }
                }
                awaitTag("cloud")
                compose.onNodeWithContentDescription(complete).assertDoesNotExist()
                tag("cloud").performClick()
                tag("confirm-private").performScrollTo().performClick()
                tag("preview-cloud").performScrollTo().performClick()
                awaitTag("enable-cloud")
                tag("enable-cloud").performScrollTo().performClick()
                compose.waitUntil(8_000) { uploadStarted.get() }
                assertTrue(docs.isEmpty())
                assertTrue(requireNotNull(local.read().history).pending > 0)
                compose.onNodeWithText(running).assertIsDisplayed()
                compose.onNodeWithText(complete).assertDoesNotExist()
                compose.onNodeWithContentDescription(complete).assertDoesNotExist()
                screenshot("10-cloud-running-dark")
                release.countDown()
                awaitTag("sync-now")
                assertEquals(0, requireNotNull(local.read().history).pending)
                assertEquals(2, docs.size)
                compose.onNodeWithText(complete).assertIsDisplayed()
                screenshot("11-cloud-synced-dark")
                val heads = requireNotNull(local.read().history).replica().projection.getValue(entity).heads
                local.mutate { snapshot ->
                    snapshot.copy(lists = listOf(list.copy(items = listOf(item.copy(title = "Phone edit")))))
                }
                val peer = ShoppingOperation(space, "00000000-0000-4000-8000-000000000099",
                    entity, heads, ShoppingPatch(title = "PC edit"))
                docs[peer.filename] = peer.json()
                tag("sync-now").performScrollTo().performClick()
                val conflictLabel = app.getString(R.string.shopping_conflicts, 1)
                compose.waitUntil(10_000) {
                    compose.onAllNodesWithText(conflictLabel).fetchSemanticsNodes().isNotEmpty()
                }
                val state = requireNotNull(local.read().history)
                assertEquals(0, state.pending)
                assertEquals(setOf("Phone edit", "PC edit"), state.replica().projection.getValue(entity)
                    .conflicts.getValue(ShoppingField.TITLE).map { it.value }.toSet())
                compose.onNodeWithText(complete).assertDoesNotExist()
                compose.onNodeWithContentDescription(complete).assertDoesNotExist()
                screenshot("12-cloud-conflict-dark")
            }
        } finally {
            release.countDown()
            files.forEach { it.delete() }
        }
    }

}
