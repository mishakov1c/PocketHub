package dev.mishakov.pockethub

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.view.WindowManager
import androidx.activity.compose.setContent
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.mishakov.pockethub.ui.theme.PocketHubTheme
import dev.mishakov.pockethub.ui.wallet.WalletScreen
import dev.mishakov.pockethub.wallet.*
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.security.KeyStore
import java.util.UUID
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** No account, device cloud settings, application wallet path or test back door. */
@RunWith(AndroidJUnit4::class)
class WalletPrivateCloudUiTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val app get() = InstrumentationRegistry.getInstrumentation().targetContext
    private fun tag(id: String) = compose.onNodeWithTag("wallet-cloud-$id")
    private fun ready() = compose.waitUntil(20_000) {
        compose.onAllNodes(hasTestTag("wallet-cloud-busy")).fetchSemanticsNodes().isEmpty()
    }
    private fun waitFor(id: String) = compose.waitUntil(20_000) {
        compose.onAllNodes(hasTestTag(id)).fetchSemanticsNodes().isNotEmpty()
    }
    private fun scroll(id: String) {
        tag("list").performScrollToNode(hasTestTag("wallet-cloud-$id"))
        tag(id).assertIsDisplayed()
    }
    private fun tap(id: String) {
        scroll(id)
        tag(id).assertIsEnabled().performClick()
        compose.waitForIdle()
        ready()
    }
    private fun open() {
        waitFor("wallet-cloud")
        compose.onNodeWithTag("wallet-cloud").performClick()
        waitFor("wallet-cloud-list")
        ready()
    }
    private fun back() = compose.onNodeWithContentDescription("Назад").performClick()

    private fun assertSystemCapture(scenario: ActivityScenario<MainActivity>) {
        scenario.onActivity {
            assertEquals(0, it.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE)
        }
        compose.waitUntil(8_000) {
            walletSystemCaptureMatches { bitmap ->
                // Sample the light application surface and its rendered content, not the
                // system bars. A primary action can cover an entire single scanline.
                val left = bitmap.width / 8
                val row = IntArray(bitmap.width - left * 2)
                var sampled = 0
                var light = 0
                for (y in bitmap.height / 8 until bitmap.height * 7 / 8 step 4) {
                    bitmap.getPixels(row, 0, row.size, left, y, row.size, 1)
                    sampled += row.size
                    light += row.count { (it and 0x00ffffff) > 0x00cccccc }
                }
                light >= sampled / 5 && sampled - light >= sampled / 250
            }
        }
    }

    private class Memory : WalletPrivateSpace {
        override val pin = WalletPin(UUID.randomUUID(), "a".repeat(64))
        @Volatile var online = true
        @Volatile var requests = 0
        val areas = mutableMapOf<WalletArea, MutableMap<String, String>>()
        val events get() = areas[WalletArea.EVENTS].orEmpty()
        override suspend fun checkIdentity() {
            requests++
            if (!online) throw IOException()
        }
        override suspend fun names(area: WalletArea): List<String>? {
            checkIdentity()
            return areas[area]?.keys?.toList()
        }
        var rejectWrites = false
        override suspend fun verifyCreateOnly(area: WalletArea) {
            checkIdentity()
            if (rejectWrites) throw WalletConditionalWriteUnverified()
        }
        override suspend fun createFolder(area: WalletArea) {
            checkIdentity()
            areas.getOrPut(area) { linkedMapOf() }
        }
        override suspend fun read(area: WalletArea, name: String): String {
            checkIdentity()
            return areas.getValue(area).getValue(name)
        }
        override suspend fun createOnly(area: WalletArea, name: String, body: String) {
            checkIdentity()
            val existing = areas.getValue(area).putIfAbsent(name, body)
            check(existing == null || existing == body)
        }
    }

    private fun isolated(body: (WalletStore, WalletStore) -> Unit) {
        check(app.packageName == "dev.mishakov.pockethub.release.dev")
        val root = Files.createTempDirectory(app.cacheDir.toPath(), "wallet-ui-").toFile()
        val keys = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val aliases = mutableListOf<String>()
        fun profile(name: String): WalletStore {
            val alias = "temporary-wallet-test-" + UUID.randomUUID()
            require(!keys.containsAlias(alias))
            aliases.add(alias)
            val directory = File(root, name).also { check(it.mkdir()) }
            val local = WalletLocalJournal(directory) { create ->
                val existing = keys.getKey(alias, null) as SecretKey?
                if (existing != null || !create) existing else {
                    val spec = KeyGenParameterSpec.Builder(alias,
                        KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                        .setKeySize(256).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                        .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build()
                    KeyGenerator.getInstance("AES", "AndroidKeyStore").run { init(spec); generateKey() }
                }
            }
            return WalletStore(File(directory, WalletStore.FILENAME), local)
        }
        try {
            body(profile("first"), profile("second"))
        } finally {
            aliases.forEach { if (keys.containsAlias(it)) keys.deleteEntry(it) }
            check(root.deleteRecursively())
        }
    }

    @Test fun manualLeadingZeroCardsRestoreEncryptedAndWearHasNoPhoto() = isolated { local, peer ->
        val memory = Memory()
        val connection = WalletConnection("Synthetic", memory)
        val controller = WalletController(local, { connection })
        val other = WalletController(peer, { connection })
        fun node(id: String) = compose.onNodeWithTag("wallet-$id")
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                activity.setContent { PocketHubTheme(false) { WalletScreen(onBack = {}, local = local, transfer = controller) } }
            }
            waitFor("wallet-add")
            fun enter(name: String, format: CardFormat, value: String) {
                node("add").performClick()
                waitFor("wallet-manual")
                node("manual").performScrollTo().performClick()
                if (format != CardFormat.EAN13) {
                    node("manual-format").performScrollTo().performClick()
                    node("format-" + format.name).performClick()
                }
                node("manual-payload").performScrollTo().performTextInput(value)
                node("name").performScrollTo().performTextInput(name)
                node("editor-favorite").performScrollTo().performClick()
                node("save").performScrollTo().assertIsEnabled().performClick()
                compose.waitUntil(10_000) { runBlocking { local.load().any { it.name == name } } }
                waitFor("wallet-open-0")
            }
            enter("Synthetic manual EAN", CardFormat.EAN13, "0036000291452")
            enter("Synthetic manual QR", CardFormat.QR, "000123456789")
            val original = runBlocking { local.load().associateBy { it.code.format } }
            assertEquals("0036000291452", original.getValue(CardFormat.EAN13).code.payload)
            assertEquals("000123456789", original.getValue(CardFormat.QR).code.payload)
            val pixels = android.graphics.Bitmap.createBitmap(24, 24, android.graphics.Bitmap.Config.ARGB_8888)
            val copy = try { WalletLocalPhoto.sanitized(pixels) } finally { pixels.recycle() }
            val photo = runBlocking {
                val qr = original.getValue(CardFormat.QR)
                local.edit(qr, qr.name, qr.favorite, photo = WalletPhotoChange.Replace(copy))
                    .single { it.id == qr.id }.localPhotoId
            }
            assertNotNull(photo)
            open()
            tap("check")
            tap("preview")
            assertTrue(memory.events.isEmpty())
            tap("enable")
            assertEquals(2, memory.events.size)
            for (body in memory.events.values) {
                assertFalse("0036000291452" in body || "000123456789" in body || photo.toString() in body)
            }
            runBlocking {
                other.enable(other.preview(true))
                val restored = peer.load()
                assertEquals(original.values.map { it.id }.toSet(), restored.map { it.id }.toSet())
                assertEquals(original.mapValues { it.value.code.payload },
                    restored.associate { it.code.format to it.code.payload })
                assertTrue(restored.all { it.favorite && it.localPhotoId == null })
                assertEquals(photo, local.load().single { it.code.format == CardFormat.QR }.localPhotoId)
                val wear = org.json.JSONObject(local.favoriteSnapshot(java.util.Locale.ROOT).bytes().decodeToString())
                    .getJSONArray("cards")
                assertEquals(2, wear.length())
                for (i in 0 until wear.length()) {
                    val item = wear.getJSONObject(i)
                    assertEquals(setOf("id", "name", "format", "payload"), item.keys().asSequence().toSet())
                    val format = CardFormat.valueOf(item.getString("format"))
                    assertEquals(original.getValue(format).code.payload, item.getString("payload"))
                }
            }
        }
    }

    @Test fun previewFirstOfflineFavoriteCompetingEditAndExplicitChoice() = isolated { local, peer ->
        val memory = Memory()
        val connection = WalletConnection("Synthetic", memory)
        val controller = WalletController(local, { connection })
        val other = WalletController(peer, { connection })
        val card = runBlocking { local.add("Test A", WalletCode(CardFormat.EAN8, "96385074")).single() }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                activity.setContent {
                    PocketHubTheme(false) {
                        WalletScreen(onBack = {}, local = local, transfer = controller)
                    }
                }
            }
            open()
            assertSystemCapture(scenario)
            scroll("preview")
            tag("preview").assertIsNotEnabled()
            assertEquals(0, memory.requests)
            tap("check")
            tap("preview")
            scroll("previewed")
            assertSystemCapture(scenario)
            assertTrue(memory.requests > 0 && memory.areas.isEmpty() && !local.hasPrivateJournal())
            tap("enable")
            waitFor("wallet-cloud-status")
            assertEquals(1, memory.events.size)
            assertTrue(memory.events.values.none { "Test A" in it || "96385074" in it })
            runBlocking {
                other.enable(other.preview(true))
                assertEquals(card.id, peer.load().single().id)
                assertEquals(card.code.payload, peer.load().single().code.payload)
            }
            back()
            waitFor("wallet-favorite-0")
            memory.online = false
            compose.onNodeWithTag("wallet-favorite-0").assertIsOff().performClick()
            compose.waitUntil(15_000) { runBlocking { local.load().single().favorite } }
            open()
            tap("sync")
            waitFor("wallet-cloud-error")
            scroll("error")
            assertSystemCapture(scenario)
            assertEquals(1, runBlocking { controller.status().pending })
            assertEquals(1, memory.events.size)
            memory.online = true
            runBlocking {
                peer.edit(peer.load().single(), "Test B", false)
                other.sync()
            }
            tap("sync")
            val heads = runBlocking { controller.status().conflicts.getValue(card.id) }
            assertEquals(2, heads.size)
            assertTrue(runBlocking { local.load().single().favorite })
            val remote = heads.indexOfFirst { it.value?.name == "Test B" }
            assertTrue(remote >= 0)
            tap("variant-$remote")
            assertEquals("Test A", runBlocking { local.load().single().name })
            tag("confirm").performClick()
            compose.waitForIdle()
            ready()
            waitFor("wallet-cloud-result")
            runBlocking {
                other.sync()
                assertTrue(controller.status().conflicts.isEmpty())
                assertEquals("Test B", local.load().single().name)
                assertEquals("Test B", peer.load().single().name)
                assertFalse(local.load().single().favorite)
                assertEquals(4, memory.events.size)
            }
            tap("disable")
            assertFalse(runBlocking { controller.status().active })
            val before = memory.requests
            runBlocking {
                local.delete(local.load().single())
                controller.sync()
                assertTrue(local.load().isEmpty())
                assertEquals(1, peer.load().size)
            }
            assertEquals(before, memory.requests)
            assertEquals(4, memory.events.size)
        }
    }

    @Test fun sixLocalCardsRemainIntactWhenCloudCannotGuaranteeCreateOnly() = isolated { local, _ ->
        val memory = Memory().apply { rejectWrites = true }
        val connection = WalletConnection("Mail.ru fixture", memory)
        val controller = WalletController(local, { connection })
        runBlocking { repeat(6) { local.add("Synthetic " + it, WalletCode(CardFormat.EAN8, "96385074")) } }
        val before = runBlocking { local.load().map { Triple(it.id, it.name, it.code.payload) } }
        assertEquals(6, before.size)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { it.setContent {
                PocketHubTheme(false) { WalletScreen(onBack = {}, local = local, transfer = controller) }
            } }
            open()
            tap("check")
            tap("preview")
            scroll("previewed")
            tap("enable")
            scroll("error")
            compose.onNode(hasTestTag("wallet-cloud-error") and (hasText("Sync remains off", substring = true) or
                hasText("Обмен не включён", substring = true))).assertIsDisplayed()
            compose.onNode(hasTestTag("wallet-cloud-error") and (hasText("checking that writes cannot replace files", substring = true) or
                hasText("проверка записи без перезаписи", substring = true))).assertIsDisplayed()
            compose.onNode(hasTestTag("wallet-cloud-error") and hasText("96385074", substring = true)).assertDoesNotExist()
            assertFalse(runBlocking { controller.status().active })
            assertFalse(local.hasPrivateJournal())
            assertTrue(memory.areas.values.all { it.isEmpty() })
            assertEquals(before, runBlocking { local.load().map { Triple(it.id, it.name, it.code.payload) } })
        }
    }

    @Test fun stalePreviewCannotEnableOrUploadToAnotherAccount() = isolated { local, _ ->
        val previous = Memory()
        val replacement = Memory()
        var selected = previous
        val controller = WalletController(local, {
            val expected = selected
            val guarded = object : WalletPrivateSpace by expected {
                override suspend fun checkIdentity() {
                    if (expected !== selected) throw WalletAccountChanged()
                    expected.checkIdentity()
                }
            }
            WalletConnection("Synthetic", guarded)
        })
        runBlocking { local.add("Sample", WalletCode(CardFormat.QR, "TEST-ONLY")) }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                activity.setContent {
                    PocketHubTheme(true) {
                        WalletScreen(onBack = {}, local = local, transfer = controller)
                    }
                }
            }
            open()
            tap("check")
            tap("preview")
            scroll("previewed")
            selected = replacement
            tap("enable")
            waitFor("wallet-cloud-error")
            assertFalse(local.hasPrivateJournal())
            assertTrue(previous.areas.isEmpty() && replacement.areas.isEmpty())
            assertEquals(0, replacement.requests)
            assertEquals("Sample", runBlocking { local.load().single().name })
        }
    }
}
