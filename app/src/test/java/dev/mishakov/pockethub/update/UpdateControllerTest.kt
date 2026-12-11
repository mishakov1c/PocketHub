package dev.mishakov.pockethub.update

import android.content.Context
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class UpdateControllerTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val installed = ReleaseVersion(0, 12, 0, 1)
    private val digest = "b".repeat(64)
    private val catalog = """
        {"schema":1,"repository":"mishakov1c/PocketHub","releases":[{
          "tag_name":"v0.12.0-beta.2","draft":false,"prerelease":true,"body":"Notes","assets":[{
            "name":"PocketHub-0.12.0-beta.2.apk",
            "browser_download_url":"https://github.com/mishakov1c/PocketHub/releases/download/v0.12.0-beta.2/PocketHub-0.12.0-beta.2.apk",
            "size":1000,"digest":"sha256:$digest"
          }]
        }]}
    """.trimIndent()

    @Test fun cacheIsDistinguishedFromNetworkAndSurvivesClientRecreation() = runBlocking {
        val client = UpdateClient { catalog }
        assertFalse(client.check(context).cached)
        assertTrue(client.check(context).cached)
        val offline = UpdateClient { throw IOException("offline") }
        val cached = offline.check(context)
        assertTrue(cached.cached)
        assertEquals(ReleaseFeed.parse(catalog), cached.releases)
        assertEquals(cached, UpdateClient { "broken JSON" }.check(context, force = true))
        assertEquals(cached, UpdateClient { "$catalog trailing garbage" }.check(context, force = true))
        val invalidRelease = catalog.replace(digest, "bad digest")
        assertEquals(cached, UpdateClient { invalidRelease }.check(context, force = true))
    }

    @Test fun automaticFailureIsSilentAndManualFailureIsVisible() = runBlocking {
        var checks = 0
        val controller = UpdateController(context, installed, UpdateClient {
            checks++
            throw IOException("offline")
        })
        assertTrue(controller.preferences.automaticCheck)
        assertFalse(controller.preferences.includeBeta)
        controller.check()
        assertEquals(UpdateState.Idle, controller.state.value)
        controller.preferences.automaticCheck = false
        assertFalse(UpdatePreferences(context).automaticCheck)
        controller.check()
        assertEquals(1, checks)
        controller.check(manual = true)
        assertEquals(UpdateState.Failed(UpdateState.Operation.CHECK), controller.state.value)
    }

    @Test fun channelDownloadCancellationRetryAndSavedFile() = runBlocking {
        val started = CompletableDeferred<Unit>()
        var downloads = 0
        val controller = UpdateController(context, installed, UpdateClient { catalog }) { app, release, progress ->
            when (++downloads) {
                1 -> {
                    progress(20)
                    started.complete(Unit)
                    awaitCancellation()
                }
                2 -> throw IOException("disconnected")
            }
            ApkDownloader.verifiedFile(app, release).apply {
                parentFile!!.mkdirs()
                writeText("cached test APK")
            }
        }
        controller.check(manual = true)
        assertEquals(UpdateState.Current(false), controller.state.value)
        controller.changeChannel(true)
        assertTrue(UpdatePreferences(context).includeBeta)
        val available = controller.state.value as UpdateState.Available
        assertTrue(available.cached)
        val download = launch { controller.download() }
        started.await()
        assertEquals(UpdateState.Downloading(available.release, 20), controller.state.value)
        controller.download()
        assertEquals(1, downloads)
        download.cancelAndJoin()
        assertEquals(available, controller.state.value)
        controller.download()
        assertEquals(UpdateState.Failed(UpdateState.Operation.DOWNLOAD, available.release, true), controller.state.value)
        controller.download()
        val ready = controller.state.value as UpdateState.Ready
        try {
            controller.check(manual = true)
            assertEquals(ready.copy(cached = false), controller.state.value)
            controller.changeChannel(false)
            assertEquals(UpdateState.Current(true), controller.state.value)
            controller.download()
            assertEquals(3, downloads)
            controller.changeChannel(true)
            assertEquals(ready, controller.state.value)
        } finally {
            ready.file.delete()
        }
    }
}
