package dev.mishakov.pockethub.sync.transport

import dev.mishakov.pockethub.sync.SyncChange
import dev.mishakov.pockethub.sync.SyncEnvelope
import dev.mishakov.pockethub.sync.SyncRevision
import java.io.IOException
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
                    assertEquals("OAuth token", r.auth)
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
