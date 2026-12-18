package dev.mishakov.pockethub.sync.transport

import dev.mishakov.pockethub.sync.SyncConfig
import dev.mishakov.pockethub.sync.SyncProvider
import dev.mishakov.pockethub.sync.SyncChange
import dev.mishakov.pockethub.sync.SyncEnvelope
import dev.mishakov.pockethub.sync.SyncRevision
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.HttpUrl
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class CloudTransportTest {
    private val envelope = SyncEnvelope("reminders", SyncChange(
        "r1", SyncRevision(4_000_000_001, "device/α"), "payload"
    ))
    private val name = SyncWire.name(envelope.revision)
    private val encoded = SyncWire.encode(envelope)

    private class Request(
        val method: String, val url: HttpUrl, val auth: String?,
        val headers: Map<String, String>, val body: String?
    )
    private class FakeHttp(
        private val respond: (Request) -> SyncHttpResponse
    ) : SyncHttp {
        override suspend fun request(
            method: String, url: HttpUrl, authorization: String?,
            headers: Map<String, String>, body: String?, contentType: String
        ): SyncHttpResponse = respond(Request(method, url, authorization, headers, body))
    }

    @Test fun stoppedRequestCancelsTheUnderlyingHttpCallWithoutSendingTraffic() = runBlocking<Unit> {
        val started = CompletableDeferred<okhttp3.Call>()
        val release = CountDownLatch(1)
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            started.complete(chain.call())
            release.await(10, TimeUnit.SECONDS)
            throw IOException("No network in this test")
        }.build()
        val job = launch {
            OkHttpSyncHttp(client = client).request("GET", "https://cloud.example.test/".toHttpUrl())
        }
        try {
            val call = withTimeout(10_000) { started.await() }
            job.cancelAndJoin()
            assertTrue(call.isCanceled())
        } finally {
            release.countDown()
            client.dispatcher.executorService.shutdown()
        }
    }

    @Test fun historyReadsAreBoundedCompleteAndFailClosedOnOneMissingObject() = runBlocking<Unit> {
        val all = (1L..8L).map {
            envelope.copy(change = envelope.change.copy(revision = SyncRevision(it, "sender")))
        }
        val inventory = all.associateBy { SyncWire.name(it.revision) }
        var active = 0
        var peak = 0
        var bad: String? = null
        val store = object : ImmutableObjectStore {
            override suspend fun listNames() = inventory.keys.toList()
            override suspend fun read(name: String): String {
                peak = maxOf(peak, ++active)
                try {
                    yield()
                    if (name == bad) throw IOException("Missing immutable object")
                    return SyncWire.encode(inventory.getValue(name))
                } finally { active-- }
            }
            override suspend fun createIfAbsent(name: String, content: String) = error("read only")
        }
        val transport = ImmutableObjectTransport(store)
        assertEquals(all, transport.readAll())
        assertEquals(3, peak)
        bad = inventory.keys.elementAt(4)
        try {
            transport.readAll()
            fail("Partial inventory returned")
        } catch (_: IOException) {}
        assertEquals(0, active)
        bad = null
        assertEquals(all, transport.readAll())
    }

    @Test fun wireRoundTripIncludesTombstonesAndChecksObjectIdentity() {
        assertTrue(SyncWire.isChangeName(name))
        assertEquals(envelope, SyncWire.decode(name, encoded))
        val deleted = envelope.copy(change = envelope.change.copy(payload = null))
        assertEquals(deleted, SyncWire.decode(name, SyncWire.encode(deleted)))
        try {
            SyncWire.decode(SyncWire.name(SyncRevision(1, "different")), encoded)
            fail("Expected identity mismatch")
        } catch (_: IllegalArgumentException) {}
    }

    @Test fun windowsWireEnvelopeFixtureAndDuplicateFields() {
        val name = "ph1-ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad-42.json"
        val fixture = """{"collection":"reminders","counter":42,"deviceId":"abc","payload":null,"recordId":"r-123","schemaVersion":1}"""
        assertEquals(name, SyncWire.name(SyncRevision(42, "abc")))
        assertEquals(SyncEnvelope("reminders", SyncChange("r-123", SyncRevision(42, "abc"), null)),
            SyncWire.decode(name, fixture))
        assertThrows(IllegalArgumentException::class.java) {
            SyncWire.decode(name, fixture.replace("\"counter\":42", "\"counter\":42,\"counter\":42"))
        }
    }

    @Test fun davListsOwnDirectoryUsesConditionalPutAndChecksReadBack() = runBlocking {
        val dir = "/remote.php/dav/files/alice/PocketHub/"
        var stored: String? = null
        val http = FakeHttp { request ->
            assertTrue(request.auth!!.startsWith("Basic "))
            when (request.method) {
                "PROPFIND" -> {
                    assertEquals("1", request.headers["Depth"])
                    assertEquals(dir, request.url.encodedPath)
                    SyncHttpResponse(207, multistatus(dir, if (stored == null) null else name))
                }
                "PUT" -> {
                    assertEquals("$dir$name", request.url.encodedPath)
                    assertEquals("*", request.headers["If-None-Match"])
                    if (stored == null) {
                        stored = request.body
                        SyncHttpResponse(201, "")
                    } else SyncHttpResponse(412, "")
                }
                "GET" -> SyncHttpResponse(200, requireNotNull(stored))
                else -> error("Unexpected request")
            }
        }
        val transport = ImmutableObjectTransport(WebDavObjectStore("https://dav.example.test$dir", "alice", "pw", http))
        assertTrue(transport.readAll().isEmpty())
        transport.putImmutable(envelope)
        transport.putImmutable(envelope)
        assertEquals(listOf(envelope), transport.readAll())
        val conflict = envelope.copy(change = envelope.change.copy(payload = "different"))
        try {
            transport.putImmutable(conflict)
            fail("Expected immutable conflict")
        } catch (_: IllegalArgumentException) {}
        assertEquals(encoded, stored)
    }

    @Test fun legacyReminderInventoryIgnoresPhysicalAuditChild() = runBlocking {
        val dir = "/PocketHub/"
        val child = """<d:response><d:href>${dir}occurrence-audit-v1/</d:href><d:propstat>
            <d:prop><d:resourcetype><d:collection/></d:resourcetype></d:prop>
            <d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>"""
        val http = FakeHttp { request ->
            when (request.method) {
                "PROPFIND" -> SyncHttpResponse(207, multistatus(dir, name)
                    .replace("</d:multistatus>", child + "</d:multistatus>"))
                "GET" -> {
                    assertEquals(dir + name, request.url.encodedPath)
                    SyncHttpResponse(200, encoded)
                }
                else -> error("Legacy reminder reader should not touch the audit namespace")
            }
        }
        val transport = ImmutableObjectTransport(WebDavObjectStore("https://dav.example.test$dir", "a", "b", http))
        assertEquals(listOf(envelope), transport.readAll())
    }

    @Test fun davFailedOrIncompleteListingIsNotEmptyCloud() = runBlocking {
        val dir = "/PocketHub/"
        val http = FakeHttp { SyncHttpResponse(207, multistatus("/other/", name)) }
        val transport = ImmutableObjectTransport(WebDavObjectStore("https://dav.example.test$dir", "a", "b", http))
        try {
            transport.readAll()
            fail("Expected unexpected directory to fail")
        } catch (_: IllegalArgumentException) {}
    }

    @Test fun yandexUsesNoOverwriteAndReadBackWithoutLeakingUploadCredentials() = runBlocking {
        var stored: String? = null
        val http = FakeHttp { r ->
            when (r.url.host) {
                "cloud-api.yandex.net" -> {
                    assertEquals("OAuth token", r.auth)
                    when (r.url.pathSegments.last()) {
                        "upload" -> {
                            assertEquals("false", r.url.queryParameter("overwrite"))
                            assertEquals("disk:/PocketHub/$name", r.url.queryParameter("path"))
                            if (stored != null) SyncHttpResponse(409, "")
                            else SyncHttpResponse(200, link("https://uploader.dst.yandex.net/upload", "PUT"))
                        }
                        "download" -> SyncHttpResponse(200, link("https://downloader.dst.yandex.ru/download", "GET"))
                        "resources" -> {
                            assertEquals("disk:/PocketHub", r.url.queryParameter("path"))
                            val items = JSONArray()
                            if (stored != null) items.put(JSONObject().put("name", name).put("type", "file"))
                            SyncHttpResponse(200, page(0, items.length(), items))
                        }
                        else -> error("Unexpected API")
                    }
                }
                "uploader.dst.yandex.net" -> {
                    assertNull(r.auth)
                    assertEquals("PUT", r.method)
                    stored = r.body
                    SyncHttpResponse(202, "")
                }
                "downloader.dst.yandex.ru" -> {
                    assertNull(r.auth)
                    SyncHttpResponse(200, requireNotNull(stored))
                }
                else -> error("Unexpected host")
            }
        }
        val transport = ImmutableObjectTransport(YandexDiskObjectStore("disk:/PocketHub", "token", http))
        assertTrue(transport.readAll().isEmpty())
        transport.putImmutable(envelope)
        transport.putImmutable(envelope)
        assertEquals(listOf(envelope), transport.readAll())
        assertEquals(encoded, stored)
    }

    @Test fun yandexFollowsPaginationAndRejectsIncompleteResponse() = runBlocking {
        val next = SyncWire.name(SyncRevision(5, "device"))
        var calls = 0
        val http = FakeHttp { r ->
            val offset = r.url.queryParameter("offset")!!.toInt()
            calls++
            val items = JSONArray().put(JSONObject().put("name", if (offset == 0) name else next).put("type", "file"))
            SyncHttpResponse(200, page(offset, 2, items))
        }
        val store = YandexDiskObjectStore("disk:/PocketHub", "token", http)
        assertEquals(listOf(name, next), store.listNames())
        assertEquals(2, calls)
        val incomplete = YandexDiskObjectStore("disk:/PocketHub", "token",
            FakeHttp { SyncHttpResponse(200, page(0, 2, JSONArray())) })
        try {
            incomplete.listNames()
            fail("Expected incomplete page")
        } catch (_: IOException) {}
    }

    @Test fun yandexRefusesToSendDataToUnexpectedSignedLinkHost() = runBlocking {
        var requests = 0
        val store = YandexDiskObjectStore("disk:/PocketHub", "token", FakeHttp {
            requests++
            SyncHttpResponse(200, link("https://evil.invalid/upload", "PUT"))
        })
        try {
            store.createIfAbsent(name, encoded)
            fail("Expected rejection of non-Yandex URL")
        } catch (_: IllegalArgumentException) {}
        assertEquals(1, requests)
    }

    @Test fun journalDavHasItsOwnFolderAndCannotWriteReminderNames() = runBlocking {
        val dir = "/PocketHub/workout-v1/"
        val file = "phw1-00000000-0000-4000-8000-000000000010.json"
        var created = false
        var uploaded = false
        val http = FakeHttp { request ->
            assertTrue(request.auth!!.startsWith("Basic "))
            when (request.method) {
                "PROPFIND" -> {
                    assertEquals(dir, request.url.encodedPath)
                    if (!created) SyncHttpResponse(404, "")
                    else SyncHttpResponse(207, multistatus(dir, if (uploaded) file else null))
                }
                "MKCOL" -> {
                    assertEquals(dir, request.url.encodedPath)
                    created = true
                    SyncHttpResponse(201, "")
                }
                "PUT" -> {
                    assertEquals(dir + file, request.url.encodedPath)
                    assertEquals("*", request.headers["If-None-Match"])
                    uploaded = true
                    SyncHttpResponse(201, "")
                }
                else -> error("Unexpected request")
            }
        }
        for (provider in listOf(SyncProvider.MAIL, SyncProvider.NEXTCLOUD, SyncProvider.WEBDAV)) {
            created = false
            uploaded = false
            val path = if (provider == SyncProvider.MAIL) "PocketHub" else "https://example.test/PocketHub/"
            val folder = workoutDirectory(SyncConfig(provider, path, "user", "pw"), http)
            assertNull(folder.listIfPresent())
            assertFalse(created)
            assertTrue(runCatching { folder.createIfAbsent(name, "x") }.isFailure)
            folder.createFolder()
            assertTrue(folder.listNames().isEmpty())
            folder.createIfAbsent(file, "x")
            assertEquals(listOf(file), folder.listNames())
        }
        val parent = WebDavObjectStore("https://example.test/PocketHub/", "user", "pw", http)
        assertTrue(runCatching { parent.createIfAbsent(file, "x") }.isFailure)
        assertTrue(runCatching { parent.createFolder() }.isFailure)
    }

    @Test fun journalYandexCreatesOnlyChildAndFailsOnRepeatedOrInconsistentPages() = runBlocking {
        val path = "disk:/PocketHub/workout-v1"
        val file = "phw1-00000000-0000-4000-8000-000000000010.json"
        var exists = false
        var changed = false
        val http = FakeHttp { request ->
            assertEquals(path, request.url.queryParameter("path"))
            when (request.method) {
                "PUT" -> { exists = true; SyncHttpResponse(201, "") }
                "GET" -> if (!exists) SyncHttpResponse(404, "") else {
                    val offset = request.url.queryParameter("offset")!!.toInt()
                    val total = if (changed && offset == 1) 3 else 2
                    val items = JSONArray().put(JSONObject().put("name", file).put("type", "file"))
                    SyncHttpResponse(200, page(offset, total, items))
                }
                else -> error("Unexpected API")
            }
        }
        val folder = workoutDirectory(SyncConfig(SyncProvider.YANDEX, "disk:/PocketHub", "", "token"), http)
        assertNull(folder.listIfPresent())
        folder.createFolder()
        assertTrue(exists)
        assertTrue(runCatching { folder.listNames() }.isFailure)
        changed = true
        assertTrue(runCatching { folder.listNames() }.isFailure)
        assertTrue(runCatching { folder.read("../" + name) }.isFailure)
    }

    private fun link(url: String, method: String) = JSONObject()
        .put("href", url).put("method", method).put("templated", false).toString()

    private fun page(offset: Int, total: Int, items: JSONArray) = JSONObject()
        .put("type", "dir").put("_embedded", JSONObject()
            .put("offset", offset).put("total", total).put("items", items)).toString()

    private fun multistatus(dir: String, file: String?): String {
        fun response(path: String, kind: String) = """
            <d:response><d:href>$path</d:href><d:propstat>
            <d:prop><d:resourcetype>$kind</d:resourcetype></d:prop>
            <d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>
        """.trimIndent()
        return "<d:multistatus xmlns:d=\"DAV:\">" +
            response(dir, "<d:collection/>") +
            (file?.let { response(dir + it, "") } ?: "") + "</d:multistatus>"
    }
}
