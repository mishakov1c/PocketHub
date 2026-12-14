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
import dev.mishakov.pockethub.wallet.*
import java.io.ByteArrayOutputStream
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class WalletUiTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val app get() = InstrumentationRegistry.getInstrumentation().targetContext
    private fun tag(id: String) = compose.onNodeWithTag("wallet-" + id)
    private fun waitFor(id: String) = compose.waitUntil(10_000) {
        compose.onAllNodes(hasTestTag("wallet-" + id)).fetchSemanticsNodes().isNotEmpty()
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
        assertFalse(PocketHubModule.isEnabled(app, PocketHubModule.WALLET))
        try {
            body()
        } finally {
            PocketHubModule.setEnabled(app, PocketHubModule.WALLET, false)
            file.delete()
        }
    }

    @Test fun optInSecureReopenRenameDisableAndConfirmedDelete() = isolated {
        val store = WalletStore(app)
        val card = runBlocking { store.add("Клуб", WalletCode(CardFormat.EAN8, "96385074")).single() }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            compose.onNodeWithText("Кошелёк").assertDoesNotExist()
            toggle(true)
            compose.onNodeWithText("Кошелёк").performScrollTo().performClick()
            waitFor("open-0")
            tag("open-0").performClick()
            tag("symbol").assertIsDisplayed()
            scenario.onActivity { assertTrue(it.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0) }
            scenario.recreate()
            waitFor("symbol")
            back()
            tag("edit-0").performClick()
            tag("name").performTextClearance()
            tag("name").performTextInput("Новый клуб")
            tag("save").performScrollTo().performClick()
            waitFor("open-0")
            val updated = runBlocking { store.load().single() }
            assertTrue(updated.id == card.id && updated.code.payload == card.code.payload)
            assertEquals("Новый клуб", updated.name)
            back()
            compose.waitForIdle()
            scenario.onActivity { assertEquals(0, it.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE) }
            toggle(false)
            compose.onNodeWithText("Кошелёк").assertDoesNotExist()
            toggle(true)
            compose.onNodeWithText("Кошелёк").performScrollTo().performClick()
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

    /** Inject only Android's external results and an in-memory stream; no camera/media access. */
    @Test fun deniedCameraThenPickAndOpenWithBothThemes() = isolated {
        val fixture = WalletCode(CardFormat.QR, "  Клуб № 001 Б  ")
        val png = qrPng(fixture)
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
            tag("save").performScrollTo().performClick()
            waitFor("open-0")
            assertEquals(2, requests)
            assertTrue(runBlocking { WalletStore(app).load().single().code.payload == fixture.payload })
            tag("open-0").performClick()
            tag("symbol").assertIsDisplayed()
            compose.runOnIdle { dark.value = true }
            tag("symbol").assertIsDisplayed()
            back()
            tag("open-0").assertIsDisplayed()
        }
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
