package dev.mishakov.pockethub

import android.graphics.Bitmap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.mishakov.pockethub.mediapc.MediaPcStore
import dev.mishakov.pockethub.mediapc.MediaPcConfig
import dev.mishakov.pockethub.mediapc.MediaPcPeer
import org.junit.*
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class MediaPcUiTest {
    @get:Rule val compose=createEmptyComposeRule()
    private val context get()=InstrumentationRegistry.getInstrumentation().targetContext
    @Test fun actualSettingsEntryOptInAndEncryptedPeerPersistWithoutWalletChanges() {
        val store=MediaPcStore(context)
        val pc=MediaPcPeer("11111111-1111-4111-8111-111111111111","Синтетический ПК","192.168.1.2","a".repeat(64),
            "22222222-2222-4222-8222-222222222222","A".repeat(43))
        store.update{MediaPcConfig(false,"synthetic-watch",listOf(pc))}
        try {
            Assert.assertTrue(MediaPcStore(context).read().pcs.single().same(pc))
            val file=File(context.noBackupFilesDir,"pw010-media-pc-v1")
            Assert.assertFalse(file.readBytes().toString(Charsets.ISO_8859_1).contains(pc.credential))
            ActivityScenario.launch(MainActivity::class.java).use {
                compose.onNodeWithContentDescription("Настройки").performClick()
                compose.onNodeWithTag("settings-media-pc").performScrollTo().performClick()
                compose.waitUntil(10000){compose.onAllNodesWithTag("media-pc-enabled").fetchSemanticsNodes().isNotEmpty()}
                compose.onNodeWithTag("media-pc-enabled").assertIsOff()
                compose.onNodeWithText("Синтетический ПК").assertIsDisplayed()
                if(InstrumentationRegistry.getArguments().getString("captureScreenshots")=="true"){
                    compose.waitForIdle()
                    val bitmap=requireNotNull(InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot())
                    try{File(requireNotNull(context.getExternalFilesDir("screenshots")),"pw010-media-pc-settings.png").outputStream().use{out->check(bitmap.compress(Bitmap.CompressFormat.PNG,100,out))}}finally{bitmap.recycle()}
                }
                compose.onNodeWithTag("media-pc-add").performScrollTo().performClick()
                compose.onNodeWithTag("media-pc-pair-code").assertExists()
                compose.onNodeWithText("Отмена").performClick()
                compose.onNodeWithTag("media-pc-enabled").assertIsOff()
            }
        } finally {store.update {MediaPcConfig()}}
    }
}
