package dev.mishakov.pockethub

import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.view.WindowManager
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.compose.setContent
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.core.app.ActivityOptionsCompat
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.mishakov.pockethub.modules.PocketHubModule
import dev.mishakov.pockethub.ui.theme.PocketHubTheme
import dev.mishakov.pockethub.ui.wallet.WalletScreen
import dev.mishakov.pockethub.ui.wallet.WalletWindowProtection
import dev.mishakov.pockethub.wallet.*
import java.io.ByteArrayOutputStream
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

internal fun walletSystemCaptureMatches(matches: (Bitmap) -> Boolean): Boolean {
    val screenshot = InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot() ?: return false
    try {
        val pixels = if (screenshot.config == Bitmap.Config.HARDWARE)
            screenshot.copy(Bitmap.Config.ARGB_8888, false) ?: return false else screenshot
        return try { matches(pixels) } finally { if (pixels !== screenshot) pixels.recycle() }
    } finally { screenshot.recycle() }
}

@RunWith(AndroidJUnit4::class)
class WalletUiTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val app get() = InstrumentationRegistry.getInstrumentation().targetContext
    private fun tag(id: String) = compose.onNodeWithTag("wallet-" + id)
    private fun waitFor(id: String) = compose.waitUntil(10_000) {
        compose.onAllNodes(hasTestTag("wallet-" + id)).fetchSemanticsNodes().isNotEmpty()
    }
    private fun waitForCard(id: java.util.UUID, favorite: Boolean) = compose.waitUntil(10_000) {
        runBlocking { WalletStore(app).load().any { it.id == id && it.favorite == favorite } }
    }
    private fun waitForImage(tag: String) = compose.waitUntil(10_000) {
        compose.onAllNodes(hasTestTag("wallet-" + tag), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
    }
    private fun nameAbove(first: String, second: String) {
        compose.waitForIdle()
        assertTrue(compose.onNodeWithText(first).fetchSemanticsNode().boundsInRoot.top <
            compose.onNodeWithText(second).fetchSemanticsNode().boundsInRoot.top)
    }
    private fun back() = compose.onNodeWithContentDescription("Назад").performClick()
    private fun toggle(enabled: Boolean) {
        compose.onNodeWithContentDescription("Настройки").performClick()
        compose.onNodeWithTag("settings-wallet").performScrollTo().performClick()
        val switch = compose.onNodeWithTag("settings-wallet-enabled")
        if (enabled) switch.assertIsOff().performClick().assertIsOn()
        else switch.assertIsOn().performClick().assertIsOff()
        back()
        back()
    }

    private fun isolated(body: () -> Unit) {
        val file = File(app.noBackupFilesDir, WalletStore.FILENAME)
        // Do not touch a pre-existing wallet or change an existing opted-in profile.
        assertFalse(file.exists())
        assertFalse(File(app.noBackupFilesDir, "wallet-icons").exists())
        assertFalse(PocketHubModule.isEnabled(app, PocketHubModule.WALLET))
        try {
            body()
        } finally {
            PocketHubModule.setEnabled(app, PocketHubModule.WALLET, false)
            file.delete()
            // This test never runs against an existing icon folder. Only synthetic thumbnails were added.
            File(app.noBackupFilesDir, "wallet-icons").delete()
        }
    }

    @Test fun manualCardValidatesAndBrightnessRestoresOnExitAndPause() = isolated {
        val prefs = app.getSharedPreferences("wallet-display-ui", 0)
        assertTrue(!prefs.contains("fullscreen-bright"))
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity { it.window.attributes = it.window.attributes.apply { screenBrightness = 0.37f } }
                toggle(true)
                compose.onNodeWithText("Кошелёк").performScrollTo().performClick()
                waitFor("add")
                tag("add").performClick()
                tag("manual").performScrollTo().performClick()
                tag("name").performScrollTo().performTextInput("Синтетическая карта")
                tag("manual-payload").performTextInput("0036000291453")
                tag("save").performScrollTo().assertIsNotEnabled()
                tag("manual-payload").performScrollTo().performTextClearance()
                tag("manual-payload").performTextInput("0036000291452")
                tag("save").performScrollTo().assertIsEnabled().performClick()
                waitFor("open-0")
                assertEquals("0036000291452", runBlocking { WalletStore(app).load().single().code.payload })
                compose.onNode(hasTestTag("wallet-count") and (hasText("Всего карт: 1") or hasText("Total cards: 1"))).assertIsDisplayed()
                tag("search").performTextInput("несуществующее")
                waitFor("search")
                tag("open-0").assertDoesNotExist()
                tag("search").performTextClearance()
                waitFor("open-0")
                tag("open-0").performClick()
                waitFor("symbol")
                compose.waitUntil(10_000) {
                    var applied = false
                    scenario.onActivity { applied = it.window.attributes.screenBrightness == 1f }
                    applied
                }
                tag("brightness").assertIsOn().performClick().assertIsOff()
                scenario.onActivity { assertEquals(0.37f, it.window.attributes.screenBrightness, 0.001f) }
                tag("brightness").performClick().assertIsOn()
                scenario.onActivity { assertEquals(1f, it.window.attributes.screenBrightness, 0.001f) }
                scenario.moveToState(androidx.lifecycle.Lifecycle.State.STARTED)
                scenario.onActivity { assertEquals(0.37f, it.window.attributes.screenBrightness, 0.001f) }
                scenario.moveToState(androidx.lifecycle.Lifecycle.State.RESUMED)
                back()
                scenario.onActivity { assertEquals(0.37f, it.window.attributes.screenBrightness, 0.001f) }
            }
        } finally { check(prefs.edit().remove("fullscreen-bright").commit()) }
    }

    @Test fun localPhotoIsPrivateOptionalAndDoesNotLeaveWalletOrReachWear() {
        val folder = java.nio.file.Files.createTempDirectory(app.cacheDir.toPath(), "wallet-local-photo-ci").toFile()
        try {
            val store = WalletStore(File(folder, WalletStore.FILENAME))
            val source = Bitmap.createBitmap(48, 36, Bitmap.Config.ARGB_8888).apply { eraseColor(android.graphics.Color.GREEN) }
            val image = try { dev.mishakov.pockethub.wallet.WalletLocalPhoto.sanitized(source) } finally { source.recycle() }
            runBlocking {
                val first = store.add("Синтетическая", WalletCode(CardFormat.EAN8, "96385074"), true,
                    photo = dev.mishakov.pockethub.wallet.WalletPhotoChange.Replace(image)).single()
                val photoId = requireNotNull(first.localPhotoId)
                val bitmap = requireNotNull(store.localPhoto(photoId))
                assertEquals(48, bitmap.width)
                assertEquals(36, bitmap.height)
                bitmap.recycle()
                val outbound = store.privateJournal.snapshot().records.single().value
                assertNull(outbound!!.icon)
                val wear = store.favoriteSnapshot(java.util.Locale.ROOT).bytes().decodeToString()
                assertTrue("96385074" in wear)
                assertFalse(photoId.toString() in wear || "photo" in wear.lowercase())
                val replaced = store.edit(first, first.name, first.favorite,
                    photo = dev.mishakov.pockethub.wallet.WalletPhotoChange.Replace(image)).single()
                assertEquals(first.id, replaced.id)
                assertEquals(first.updatedAt, replaced.updatedAt)
                assertNotEquals(photoId, replaced.localPhotoId)
                assertNull(store.localPhoto(photoId))
                val removed = store.edit(replaced, replaced.name, replaced.favorite,
                    photo = dev.mishakov.pockethub.wallet.WalletPhotoChange.Remove).single()
                assertNull(removed.localPhotoId)
                assertNull(store.localPhoto(requireNotNull(replaced.localPhotoId)))
                assertEquals("96385074", store.load().single().code.payload)
            }
        } finally { folder.deleteRecursively() }
    }

    @Test fun optInReopenRenameDisableAndConfirmedDelete() = isolated {
        val store = WalletStore(app)
        val card = runBlocking { store.add("Клуб", WalletCode(CardFormat.EAN8, "96385074")).single() }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            compose.onNodeWithText("Кошелёк").assertDoesNotExist()
            toggle(true)
            compose.onNodeWithText("Кошелёк").performScrollTo().performClick()
            waitFor("open-0")
            tag("favorite-0").assertIsDisplayed().assertIsOff().performClick()
            waitForCard(card.id, true)
            compose.onNodeWithContentDescription("Убрать из избранного: Клуб").assertIsOn()
            tag("open-0").performClick()
            tag("symbol").assertIsDisplayed()
            assertSecure(scenario, false)
            scenario.recreate()
            waitFor("symbol")
            assertSecure(scenario, false)
            back()
            tag("edit-0").performClick()
            assertSecure(scenario, true)
            tag("name").performTextClearance()
            tag("name").performTextInput("Новый клуб")
            tag("save").performScrollTo().performClick()
            waitFor("open-0")
            val updated = runBlocking { store.load().single() }
            assertTrue(updated.id == card.id && updated.code.payload == card.code.payload)
            assertEquals("Новый клуб", updated.name)
            assertTrue(updated.favorite)
            back()
            compose.waitForIdle()
            assertSecure(scenario, false)
            toggle(false)
            compose.onNodeWithText("Кошелёк").assertDoesNotExist()
            val extra = runBlocking { store.add("Аптека", WalletCode(CardFormat.UPCA, "036000291452")).first() }
            toggle(true)
            compose.onNodeWithText("Кошелёк").performScrollTo().performClick()
            waitFor("favorite-1")
            nameAbove("Новый клуб", "Аптека")
            tag("favorite-0").assertIsOn().performClick()
            waitForCard(card.id, false)
            nameAbove("Аптека", "Новый клуб")
            tag("delete-0").performClick()
            tag("confirm-delete").performClick()
            compose.waitUntil(10_000) { runBlocking { store.load().none { it.id == extra.id } } }
            waitFor("delete-0")
            tag("delete-0").performClick()
            tag("cancel-delete").performClick()
            assertTrue(runBlocking { store.load().single().id == card.id })
            tag("delete-0").performClick()
            tag("confirm-delete").performClick()
            waitFor("empty")
            assertTrue(runBlocking { store.load().isEmpty() })
        }
    }

    private fun assertSecure(scenario: ActivityScenario<MainActivity>, expected: Boolean) {
        compose.waitForIdle()
        scenario.onActivity {
            assertEquals(expected, it.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0)
        }
    }

    private fun awaitSystemCapture(matches: (Bitmap) -> Boolean) {
        compose.waitUntil(8_000) { walletSystemCaptureMatches(matches) }
    }

    @Test fun systemScreenCaptureAndProtectedTransitions() = isolated {
        val store = WalletStore(app)
        val code = WalletCode(CardFormat.QR, "PocketHub CI synthetic loyalty QR")
        val icon = WalletIconChange.Replace(WalletThumbnail.fromImage(iconPng().inputStream()))
        val card = runBlocking { store.add("PocketHub CI card", code, icon = icon).single() }
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                toggle(true)
                compose.onNodeWithText("Кошелёк").performScrollTo().performClick()
                waitForImage("avatar-0-image")
                assertSecure(scenario, false)
                awaitSystemCapture { bitmap ->
                    // The synthetic card avatar contains a solid-red image not present elsewhere.
                    val row = IntArray(bitmap.width)
                    var red = 0
                    for (y in 0 until bitmap.height step 3) {
                        bitmap.getPixels(row, 0, row.size, 0, y, row.size, 1)
                        red += row.count { it == android.graphics.Color.RED }
                        if (red >= 24) break
                    }
                    red >= 24
                }
                tag("open-0").performClick()
                tag("symbol").assertIsDisplayed()
                assertSecure(scenario, false)
                awaitSystemCapture { bitmap ->
                    val png = ByteArrayOutputStream()
                    check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, png))
                    val captured = readWalletImage(png.toByteArray().inputStream())
                    captured != null && captured.format == code.format && captured.payload == code.payload
                }
                back()

                // Leaving the wallet editor must not release a second active owner.
                tag("edit-0").performClick()
                assertSecure(scenario, true)
                lateinit var second: AutoCloseable
                scenario.onActivity { second = WalletWindowProtection.acquire(it.window) }
                try {
                    back()
                    assertSecure(scenario, true)
                } finally {
                    scenario.onActivity { second.close() }
                }
                assertSecure(scenario, false)

                // An inherited flag (not set through our helper) must never be overridden.
                scenario.onActivity { it.window.addFlags(WindowManager.LayoutParams.FLAG_SECURE) }
                try {
                    tag("open-0").performClick()
                    assertSecure(scenario, true)
                    back()
                    tag("add").performClick()
                    assertSecure(scenario, true)
                    back()
                    assertSecure(scenario, true)
                } finally {
                    scenario.onActivity { it.window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE) }
                }
                back()
                assertSecure(scenario, false)
            }
        } finally {
            // Remove just this synthetic fixture and its icon, not any other data.
            runBlocking { store.delete(card) }
        }
    }

    /** Inject only Android's external results and an in-memory stream; no camera/media access. */
    @Test fun deniedCameraThenPickAndOpenWithBothThemes() = isolated {
        val fixture = WalletCode(CardFormat.QR, "  Клуб № 001 Б  ")
        val png = qrPng(fixture)
        val icon = iconPng()
        var failIcon = false
        val dark = mutableStateOf(false)
        val selected = Uri.parse("content://wallet-fixture/synthetic.png")
        var requests = 0
        val owner = object : ActivityResultRegistryOwner {
            override val activityResultRegistry = object : ActivityResultRegistry() {
                override fun <I, O> onLaunch(requestCode: Int, contract: ActivityResultContract<I, O>,
                    input: I, options: ActivityOptionsCompat?) {
                    when (contract) {
                        is ActivityResultContracts.RequestPermission -> {
                            assertEquals(android.Manifest.permission.CAMERA, input)
                            dispatchResult(requestCode, Activity.RESULT_CANCELED, null)
                        }
                        is ActivityResultContracts.PickVisualMedia -> {
                            assertEquals(ActivityResultContracts.PickVisualMedia.ImageOnly, (input as PickVisualMediaRequest).mediaType)
                            requests++
                            if (requests == 1) dispatchResult(requestCode, Activity.RESULT_CANCELED, null)
                            else dispatchResult(requestCode, Activity.RESULT_OK, Intent().setData(selected))
                        }
                        else -> error("Unexpected wallet contract")
                    }
                }
            }
        }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                activity.setContent {
                    CompositionLocalProvider(LocalActivityResultRegistryOwner provides owner) {
                        PocketHubTheme(dark.value) {
                            WalletScreen(onBack = {}, readPhoto = { _, uri ->
                                check(uri == selected)
                                readWalletImage(png.inputStream())
                            }, readIcon = { _, uri ->
                                check(uri == selected)
                                val input = if (failIcon) byteArrayOf(1, 2, 3) else icon
                                WalletThumbnail.fromImage(input.inputStream())
                            })
                        }
                    }
                }
            }
            waitFor("empty")
            tag("add").performClick()
            tag("camera").performScrollTo().performClick()
            waitFor("error")
            tag("photo").performScrollTo().performClick()
            assertTrue(runBlocking { WalletStore(app).load().isEmpty() })
            tag("photo").performScrollTo().performClick()
            waitFor("name")
            tag("name").performTextInput("Клуб")
            assertEquals(2, requests)
            tag("editor-favorite").performScrollTo().assertIsOff().performClick()
            tag("icon-pick").performScrollTo().assertIsDisplayed().performClick()
            waitForImage("preview-image")
            assertEquals(3, requests)
            failIcon = true
            tag("icon-pick").performScrollTo().performClick()
            waitFor("icon-error")
            waitForImage("preview-image")
            tag("save").performScrollTo().performClick()
            waitFor("open-0")
            waitForImage("avatar-0-image")
            tag("favorite-0").assertIsOn()
            val store = WalletStore(app)
            val added = runBlocking { store.load().single() }
            val id = requireNotNull(added.iconId)
            val stored = File(app.noBackupFilesDir, "wallet-icons/$id.png")
            assertTrue(stored.isFile && stored.length() in 1..81920)
            assertFalse(stored.readBytes().contentEquals(icon))
            assertFalse(File(app.noBackupFilesDir, WalletStore.FILENAME).readText().contains("wallet-fixture"))
            val thumbnail = requireNotNull(runBlocking { store.thumbnail(id) })
            try {
                assertEquals(128, thumbnail.width)
                assertEquals(128, thumbnail.height)
                assertEquals(0, android.graphics.Color.alpha(thumbnail.getPixel(64, 4)))
                assertEquals(android.graphics.Color.RED, thumbnail.getPixel(64, 64))
            } finally { thumbnail.recycle() }
            assertTrue(runBlocking { WalletStore(app).load().single().code.payload == fixture.payload })
            tag("open-0").performClick()
            tag("symbol").assertIsDisplayed()
            compose.runOnIdle { dark.value = true }
            tag("symbol").assertIsDisplayed()
            back()
            tag("open-0").assertIsDisplayed()
            tag("edit-0").performClick()
            tag("icon-remove").performScrollTo().performClick()
            waitForImage("preview-letter")
            back()
            waitForImage("avatar-0-image")
            assertTrue(stored.exists())
            tag("edit-0").performClick()
            tag("icon-remove").performScrollTo().performClick()
            tag("save").performScrollTo().performClick()
            waitForImage("avatar-0-letter")
            assertFalse(stored.exists())
            val cleared = runBlocking { store.load().single() }
            assertTrue(cleared.favorite && cleared.id == added.id && cleared.iconId == null &&
                cleared.code.payload == fixture.payload)
            // Decoration failures must not hide a code or leave old files after removal.
            val selectedIcon = WalletIconChange.Replace(WalletThumbnail.fromImage(icon.inputStream()))
            val updated = runBlocking { store.edit(cleared, cleared.name, true, selectedIcon).single() }
            assertTrue(runBlocking { runCatching { store.edit(cleared, "Старый", false, selectedIcon) }.exceptionOrNull() is CardChanged })
            val saved = File(app.noBackupFilesDir, "wallet-icons/" + updated.iconId + ".png")
            assertTrue(saved.isFile)
            saved.writeBytes(byteArrayOf(7, 8, 9))
            assertNull(runBlocking { store.thumbnail(requireNotNull(updated.iconId)) })
            assertTrue(runBlocking { store.load().single().code.payload == fixture.payload })
            runBlocking { store.delete(updated) }
            assertFalse(saved.exists())
            assertTrue(File(app.noBackupFilesDir, "wallet-icons").listFiles().orEmpty().isEmpty())
        }
    }

    private fun iconPng(): ByteArray {
        val bitmap = Bitmap.createBitmap(1024, 512, Bitmap.Config.ARGB_8888)
        return try {
            bitmap.eraseColor(android.graphics.Color.RED)
            ByteArrayOutputStream().also { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }.toByteArray()
        } finally { bitmap.recycle() }
    }

    private fun qrPng(code: WalletCode): ByteArray {
        val pixels = IntArray(512 * 512) { android.graphics.Color.WHITE }
        assertTrue(forEachInk(code.modules(), 512, 512) { x, y, w, h ->
            for (row in y until y + h) pixels.fill(android.graphics.Color.BLACK, row * 512 + x, row * 512 + x + w)
        })
        val bitmap = Bitmap.createBitmap(pixels, 512, 512, Bitmap.Config.ARGB_8888)
        return try {
            ByteArrayOutputStream().also { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }.toByteArray()
        } finally {
            bitmap.recycle()
        }
    }
}
