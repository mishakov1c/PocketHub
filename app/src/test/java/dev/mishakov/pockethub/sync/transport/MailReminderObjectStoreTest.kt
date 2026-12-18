package dev.mishakov.pockethub.sync.transport

import dev.mishakov.pockethub.sync.SyncRevision
import dev.mishakov.pockethub.sync.SyncConfig
import dev.mishakov.pockethub.sync.SyncProvider
import dev.mishakov.pockethub.sync.defaultReminderObjectStore
import java.io.IOException
import kotlinx.coroutines.test.runTest
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.*
import org.junit.Test

class MailReminderObjectStoreTest {
    private val root = "https://webdav.cloud.mail.ru/isolated/"
    private val marker = SyncSpaceIdentity("12345678-1234-4123-8123-123456789abc")
    private val name = SyncWire.name(SyncRevision(1, "test"))
    private val markerPath = "/isolated/" + SyncSpaceIdentity.OBJECT_NAME
    private val eventPath = "/isolated/" + name

    private class Dav : SyncHttp {
        val files = mutableMapOf<String, String>()
        val requests = mutableListOf<Pair<String, String>>()
        var breakMove = false
        var loseReply = false
        var noOpPut = false
        var foreignPut = false
        var afterPut: () -> Unit = {}

        override suspend fun request(
            method: String, url: HttpUrl, authorization: String?, headers: Map<String, String>,
            body: String?, contentType: String
        ): SyncHttpResponse {
            val path = url.encodedPath
            requests += method to path
            fun response(status: Int, value: String = "") = SyncHttpResponse(status, value)
            return when (method) {
                // This fake intentionally ignores conditional PUT.
                "PUT" -> {
                    if (!noOpPut) files[path] = if (foreignPut) "foreign" else requireNotNull(body)
                    afterPut()
                    response(201)
                }
                "MKCOL" -> response(201)
                "GET" -> files[path]?.let { response(200, it) } ?: response(404)
                "DELETE" -> { files.remove(path); response(204) }
                "MOVE" -> {
                    assertEquals("F", headers["Overwrite"])
                    val target = requireNotNull(headers["Destination"]).toHttpUrl().encodedPath
                    if (!breakMove && target in files) return response(412)
                    files[target] = requireNotNull(files.remove(path))
                    if (loseReply && target.endsWith(".json")) throw IOException("Synthetic lost reply")
                    response(201)
                }
                else -> error(method)
            }
        }
    }

    @Test fun firstMarkerAndEventNeverUsePutAtDestination() = runTest {
        val dav = Dav()
        val store = MailReminderObjectStore(root, "fixture", "secret", {}, dav)
        assertTrue(dav.requests.isEmpty())
        store.createIfAbsent(SyncSpaceIdentity.OBJECT_NAME, marker.encode())
        assertEquals(marker.encode(), dav.files[markerPath])
        store.bindForWrite(marker)
        dav.loseReply = true
        store.createIfAbsent(name, "old immutable body")
        store.createIfAbsent(name, "different payload")
        assertEquals("old immutable body", store.read(name))
        assertFalse(dav.requests.any { (method, path) ->
            method in listOf("PUT", "DELETE") && path in listOf(eventPath, markerPath)
        })
    }

    @Test fun brokenMoveOrChangedSpaceCannotTouchExistingEvent() = runTest {
        val dav = Dav()
        val store = MailReminderObjectStore(root, "fixture", "secret", {}, dav)
        store.bindForWrite(marker)
        dav.files[markerPath] = marker.encode()
        dav.breakMove = true
        assertTrue(runCatching { store.createIfAbsent(name, "bad") }.isFailure)
        assertFalse(eventPath in dav.files)
        dav.breakMove = false
        dav.files[markerPath] = marker.encode().replace("12345678", "87654321")
        assertTrue(runCatching { store.createIfAbsent(name, "bad") }.isFailure)
        assertFalse(eventPath in dav.files)
    }
    @Test fun legacyWebDavRoutingCannotDowngradeMailProtection() = runTest {
        // A rehydrated pre-MAIL settings record uses an absolute WebDAV URL.
        val config = SyncConfig(SyncProvider.WEBDAV, root.removeSuffix("/"), "old-account", "secret")
        val legacy = defaultReminderObjectStore(config) { error("Saved account or host changed") }
        assertTrue(legacy is MailReminderObjectStore)
        assertEquals("Saved account or host changed",
            runCatching { legacy.read(SyncSpaceIdentity.OBJECT_NAME) }.exceptionOrNull()?.message)
        val invalid = listOf(
            "http://webdav.cloud.mail.ru/isolated/",
            "https://webdav.cloud.mail.ru:8443/isolated/",
            "https://webdav.cloud.mail.ru./isolated/",
            "https://webdav.cloud.mail.ru/",
            "https://webdav.cloud.mail.ru/isolated/%2e%2e/other/",
            "https://webdav.cloud.mail.ru/isolated%2Fother/",
            "https://bad@webdav.cloud.mail.ru/isolated/",
            "https://webdav.cloud.mail.ru/isolated/?alias=yes"
        )
        for (url in invalid) assertTrue(url,
            runCatching { defaultReminderObjectStore(config.copy(folder = url)) }.isFailure)
        assertTrue(defaultReminderObjectStore(config.copy(folder = "https://dav.example.test/other/"))
            is WebDavObjectStore)
    }

    @Test fun ambiguousStageAndChangedGenerationNeverDelete() = runTest {
        for (mode in listOf("no-op", "foreign", "switch")) {
            val dav = Dav()
            var current = true
            dav.noOpPut = mode == "no-op"
            dav.foreignPut = mode == "foreign"
            if (mode == "switch") dav.afterPut = { current = false }
            val store = MailReminderObjectStore(root, "fixture", "secret", { check(current) }, dav)
            assertTrue(runCatching {
                store.createIfAbsent(SyncSpaceIdentity.OBJECT_NAME, marker.encode())
            }.isFailure)
            assertFalse(dav.requests.any { it.first == "DELETE" || it.first == "MOVE" })
            assertFalse(markerPath in dav.files)
        }
    }
}
