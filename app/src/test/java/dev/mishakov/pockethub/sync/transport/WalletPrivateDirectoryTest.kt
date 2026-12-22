package dev.mishakov.pockethub.sync.transport

import dev.mishakov.pockethub.sync.SyncConfig
import dev.mishakov.pockethub.sync.SyncProvider
import dev.mishakov.pockethub.ui.wallet.walletEnableProblemText
import dev.mishakov.pockethub.wallet.*
import java.time.Instant
import java.util.UUID
import javax.crypto.KeyGenerator
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class WalletPrivateDirectoryTest {
    private val space = UUID.randomUUID()
    private val card = UUID.randomUUID()
    private val localKey = KeyGenerator.getInstance("HmacSHA256").generateKey()
    private val config = SyncConfig(SyncProvider.WEBDAV, "https://example.invalid/private/", "synthetic", "synthetic")
    private val sample = WalletReplica("Test only", CardFormat.QR, "SYNTHETIC-SAMPLE", false, 1, Instant.EPOCH)
    private class Local(var state: WalletJournal = WalletJournal()) : WalletJournalPort {
        override fun snapshot() = state
        override fun commit(expected: WalletJournal, next: WalletJournal): Boolean {
            if (state != expected) return false
            state = next
            return true
        }
    }

    /** All protocol responses, including signed links, are handled in memory. No HTTP client. */
    private inner class Provider(val yandex: Boolean) : SyncHttp {
        val folders = mutableSetOf<String>()
        val objects = linkedMapOf<String, String>()
        var marker = SyncSpaceIdentity(space.toString()).encode()
        var beforeUpload: () -> Unit = {}
        var unsafePage = false
        var overwrites = false
        var ignoresConditionInEvents = false
        var probeHttpError: Int? = null
        var writes = 0
        private var signedPath = ""
        private val base = if (yandex) "disk:/private/" else "/private/"

        private fun entries(path: String): List<String> = objects.keys.filter { it.startsWith("$path/") }
            .map { it.substringAfterLast('/') }

        private fun dav(folder: String): String {
            fun item(path: String, kind: String) = """
                <d:response><d:href>$path</d:href><d:propstat>
                <d:prop><d:resourcetype>$kind</d:resourcetype></d:prop>
                <d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>
            """.trimIndent()
            val paths = entries(folder).joinToString("") { item("$folder/$it", "") }
            val unexpected = if (unsafePage) item("$folder/unexpected-v2", "") else ""
            return "<d:multistatus xmlns:d=\"DAV:\">" + item("$folder/", "<d:collection/>") +
                paths + unexpected + "</d:multistatus>"
        }

        private fun page(folder: String, offset: Int): String {
            val names = entries(folder)
            val items = JSONArray()
            if (offset < names.size) items.put(JSONObject().put("name", names[if (unsafePage) 0 else offset])
                .put("type", "file"))
            return JSONObject().put("type", "dir").put("_embedded", JSONObject().put("items", items)
                .put("total", names.size).put("offset", offset)).toString()
        }

        override suspend fun request(
            method: String, url: HttpUrl, authorization: String?, headers: Map<String, String>,
            body: String?, contentType: String
        ): SyncHttpResponse {
            val signed = url.host == "synthetic.yandex.net"
            if (signed) assertNull(authorization)
            else if (yandex) assertTrue(authorization?.startsWith("OAuth ") == true)
            else assertTrue(authorization?.startsWith("Basic ") == true)
            val path = when {
                signed -> signedPath
                yandex -> requireNotNull(url.queryParameter("path"))
                else -> url.encodedPath.trimEnd('/')
            }
            val rootMarker = path == base + SyncSpaceIdentity.OBJECT_NAME
            val own = WalletArea.entries.singleOrNull {
                path == base + it.folder || path.startsWith(base + it.folder + "/")
            }
            if (!rootMarker) requireNotNull(own)
            if (yandex && !signed && url.encodedPath.endsWith("/download")) {
                signedPath = path
                return SyncHttpResponse(200, link("GET"))
            }
            if (rootMarker) {
                assertEquals("GET", method)
                return SyncHttpResponse(200, marker)
            }
            val area = requireNotNull(own)
            if (path == base + area.folder) {
                if (method == if (yandex) "PUT" else "MKCOL") {
                    writes++
                    return SyncHttpResponse(if (folders.add(path)) 201 else if (yandex) 409 else 405, "")
                }
                if (path !in folders) return SyncHttpResponse(404, "")
                if (yandex) {
                    assertEquals("GET", method)
                    return SyncHttpResponse(200, page(path, url.queryParameter("offset")!!.toInt()))
                }
                assertEquals("PROPFIND", method)
                assertEquals("1", headers["Depth"])
                return SyncHttpResponse(207, dav(path))
            }
            require(area.allowsFile(path.substringAfterLast('/')))
            if (yandex && !signed) {
                require(method == "GET" && url.encodedPath.endsWith("/upload"))
                assertEquals("false", url.queryParameter("overwrite"))
                signedPath = path
                beforeUpload()
                return SyncHttpResponse(200, link("PUT"))
            }
            if (method == "GET") return SyncHttpResponse(200, objects.getValue(path))
            assertEquals("PUT", method)
            if (!yandex) assertEquals("*", headers["If-None-Match"])
            if (!yandex && path.endsWith("/$CONDITION_PROBE")) {
                probeHttpError?.let { return SyncHttpResponse(it, "synthetic-private-response") }
            }
            if (path in objects && !overwrites && !(ignoresConditionInEvents && area == WalletArea.EVENTS))
                return SyncHttpResponse(if (yandex) 409 else 412, "")
            writes++
            objects[path] = requireNotNull(body)
            return SyncHttpResponse(if (yandex) 202 else 201, "")
        }
        private fun link(method: String) = JSONObject().put("method", method).put("templated", false)
            .put("href", "https://synthetic.yandex.net/mock").toString()
    }

    private fun profile(provider: SyncProvider): SyncConfig = when (provider) {
        SyncProvider.YANDEX -> config.copy(provider = provider, folder = "disk:/private", username = "")
        SyncProvider.MAIL -> config.copy(provider = provider, folder = "private")
        else -> config.copy(provider = provider)
    }

    @Test fun allProvidersRestoreOnlyTheSamePrivateSpaceAndRefuseIncompleteViews() = runBlocking<Unit> {
        for (provider in SyncProvider.entries) {
            val cfg = profile(provider)
            val http = Provider(provider == SyncProvider.YANDEX)
            val pin = walletPin(space, "synthetic-first", cfg, localKey)
            val first = Local(WalletJournal().edit(card, sample, emptyList()))
            val remote = WalletPrivateDirectory(cfg, pin, http) { pin }
            val client = WalletCloud(first, remote)
            val preview = client.preview()
            assertEquals(0, http.writes)
            client.enable(preview)
            first.state = first.state.edit(card, sample.copy(favorite = true),
                first.state.history.tips.getValue(card).map { it.id })
            client.synchronize()
            assertEquals(2, http.folders.size)
            assertEquals(5, http.objects.size)
            assertTrue(http.objects.none { (path, value) ->
                path.contains(card.toString()) || value.contains(sample.payload) || value.contains(sample.name)
            })

            val fresh = Local()
            val newPin = walletPin(space, "synthetic-next", cfg, localKey)
            val other = WalletCloud(fresh, WalletPrivateDirectory(cfg, newPin, http) { newPin })
            val count = http.writes
            other.enable(other.preview())
            assertEquals(first.state.history.live, fresh.state.history.live)
            assertNotEquals(pin, newPin)
            assertEquals(count, http.writes)
            http.unsafePage = true
            assertTrue(runCatching { other.synchronize() }.isFailure)
            http.unsafePage = false
            http.marker = SyncSpaceIdentity(UUID.randomUUID().toString()).encode()
            assertTrue(runCatching { client.synchronize() }.isFailure)
            assertTrue(runCatching { remote.read(WalletArea.EVENTS, SyncSpaceIdentity.OBJECT_NAME) }.isFailure)
            assertTrue(runCatching { remote.createOnly(WalletArea.KEYS, "../bad", "x") }.isFailure)
            assertEquals(count, http.writes)
        }
    }

    @Test fun providerIgnoringCreateOnlyIsRejectedWithOnlyAnInertMarkerWritten() = runBlocking<Unit> {
        for (provider in SyncProvider.entries) {
            val cfg = profile(provider)
            val http = Provider(provider == SyncProvider.YANDEX).apply { overwrites = true }
            val pin = walletPin(space, "synthetic", cfg, localKey)
            val disk = Local(WalletJournal().edit(card, sample, emptyList()))
            val client = WalletCloud(disk, WalletPrivateDirectory(cfg, pin, http) { pin })
            val preview = client.preview()
            assertTrue(runCatching { client.enable(preview) }.isFailure)
            assertEquals(listOf(PROBE_CONTENT), http.objects.values.toList())
            assertFalse(disk.state.active)
            assertEquals(1, disk.state.pending)
        }
    }

    @Test fun evenAnUnsafeEventsFolderStopsBeforeTheFirstKeyOrConsentCommit() = runBlocking<Unit> {
        for (provider in SyncProvider.entries) {
            val cfg = profile(provider)
            val http = Provider(provider == SyncProvider.YANDEX).apply { ignoresConditionInEvents = true }
            val pin = walletPin(space, "synthetic", cfg, localKey)
            val disk = Local(WalletJournal().edit(card, sample, emptyList()))
            val client = WalletCloud(disk, WalletPrivateDirectory(cfg, pin, http) { pin })
            val preview = client.preview()
            assertEquals(0, http.writes)
            assertTrue(runCatching { client.enable(preview) }.isFailure)
            assertEquals(listOf(PROBE_CONTENT, PROBE_CONTENT), http.objects.values.toList())
            assertFalse(disk.state.active)
            assertTrue(disk.state.keys.isEmpty())
            assertEquals(1, disk.state.pending)
        }
    }

    private fun sixLocalCards(): Local {
        val local = Local()
        for (index in 1..6) {
            local.state = local.state.edit(UUID.randomUUID(), sample.copy(payload = "SYNTHETIC-$index"), emptyList())
        }
        return local
    }

    @Test fun mailPreviewOfSixCardsDoesNotEnableWhenConditionalOverwriteIsAccepted() = runBlocking<Unit> {
        val cfg = profile(SyncProvider.MAIL)
        val http = Provider(false)
        val pin = walletPin(space, "synthetic", cfg, localKey)
        val local = sixLocalCards()
        val before = local.state
        val client = WalletCloud(local, WalletPrivateDirectory(cfg, pin, http) { pin })
        val preview = client.preview()
        assertEquals(6, preview.outgoing)
        assertEquals(0, http.writes)
        http.overwrites = true
        val error = runCatching { client.enable(preview) }.exceptionOrNull() as WalletEnableFailed
        assertEquals(WalletEnableStep.CONDITIONAL_WRITE, error.step)
        assertEquals(WalletEnableProblem.CREATE_ONLY_UNVERIFIED, error.problem)
        assertTrue(walletEnableProblemText(error, true).contains("не подтвердило запрет перезаписи"))
        assertNull(error.cause)
        assertEquals(before, local.state)
        assertFalse(local.state.active)
        assertEquals(6, local.state.pending)
        assertEquals(listOf(PROBE_CONTENT), http.objects.values.toList())
    }

    @Test fun mailWriteDenialAfterReadablePreviewHasNoProviderPayloadInDiagnostic() = runBlocking<Unit> {
        val cfg = profile(SyncProvider.MAIL)
        val http = Provider(false)
        val pin = walletPin(space, "synthetic", cfg, localKey)
        val local = sixLocalCards()
        val client = WalletCloud(local, WalletPrivateDirectory(cfg, pin, http) { pin })
        val preview = client.preview()
        assertEquals(6, preview.outgoing)
        http.probeHttpError = 403
        val error = runCatching { client.enable(preview) }.exceptionOrNull() as WalletEnableFailed
        assertEquals(WalletEnableStep.CONDITIONAL_WRITE, error.step)
        assertEquals(WalletEnableProblem.ACCESS, error.problem)
        val display = walletEnableProblemText(error, true) + walletEnableProblemText(error, false)
        assertTrue(display.contains("не дало доступ"))
        assertFalse(display.contains("synthetic-private-response"))
        assertNull(error.cause)
        assertFalse(local.state.active)
        assertEquals(6, local.state.pending)
        assertTrue(http.objects.isEmpty())
    }

    @Test fun mailUnverifiedListingAfterFolderCreationStopsBeforeKeysAndConsent() = runBlocking<Unit> {
        val cfg = profile(SyncProvider.MAIL)
        val http = Provider(false)
        val pin = walletPin(space, "synthetic", cfg, localKey)
        val local = sixLocalCards()
        val client = WalletCloud(local, WalletPrivateDirectory(cfg, pin, http) { pin })
        val preview = client.preview()
        assertEquals(6, preview.outgoing)
        http.unsafePage = true
        val error = runCatching { client.enable(preview) }.exceptionOrNull() as WalletEnableFailed
        assertEquals(WalletEnableStep.FOLDERS, error.step)
        assertEquals(WalletEnableProblem.UNVERIFIED, error.problem)
        assertTrue(http.folders.isNotEmpty())
        assertTrue(http.objects.isEmpty())
        assertFalse(local.state.active)
        assertEquals(6, local.state.pending)
    }

    @Test fun credentialReplacementDuringSignedLinkAcquisitionStopsBeforeUpload() = runBlocking<Unit> {
        val cfg = profile(SyncProvider.YANDEX)
        val http = Provider(true)
        val pin = walletPin(space, "synthetic", cfg, localKey)
        var current = pin
        val remote = WalletPrivateDirectory(cfg, pin, http) { current }
        val disk = Local(WalletJournal().edit(card, sample, emptyList()))
        val client = WalletCloud(disk, remote)
        val preview = client.preview()
        http.beforeUpload = { current = walletPin(space, "synthetic", cfg.copy(password = "other"), localKey) }
        assertTrue(runCatching { client.enable(preview) }.isFailure)
        assertTrue(http.objects.isEmpty())
        assertFalse(disk.state.active)
        assertEquals(1, disk.state.pending)
    }

    @Test fun pinIncludesUniqueEpochAndDoesNotDependOnlyOnCloudFolder() {
        val first = walletPin(space, "device", config, localKey)
        assertEquals(first, walletPin(space, "device", config, localKey))
        for (variant in listOf(config.copy(provider = SyncProvider.NEXTCLOUD), config.copy(username = "copy"),
            config.copy(folder = "https://example.invalid/other/"), config.copy(password = "copy"))) {
            assertNotEquals(first, walletPin(space, "device", variant, localKey))
        }
        assertNotEquals(first, walletPin(space, "device", config, KeyGenerator.getInstance("HmacSHA256").generateKey()))
        assertNotEquals(first, walletPin(space, "new-device", config, localKey))
        assertFalse(first.toString().contains(config.password))
    }
}
