package dev.mishakov.pockethub.shopping

import dev.mishakov.pockethub.sync.SyncConfig
import dev.mishakov.pockethub.sync.SyncProvider
import dev.mishakov.pockethub.sync.transport.*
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
class ShoppingDirectoryTest {
    private val space = "00000000-0000-4000-8000-000000000064"
    private val name = "phs2-00000000-0000-4000-8000-000000000001.json"
    @Test fun shoppingCannotShareWorkoutAliasOrJournalTransportMode() {
        val policy = ShoppingObjectPolicy(1) { it == name }
        for (journal in listOf(true, false)) {
            val aliases = !journal
            assertThrows(IllegalArgumentException::class.java) {
                WebDavObjectStore("https://synthetic.example/dav", "user", "password",
                    journal = journal, aliases = aliases, shopping = policy)
            }
            assertThrows(IllegalArgumentException::class.java) {
                YandexDiskObjectStore("disk:/synthetic", "token",
                    journal = journal, aliases = aliases, shopping = policy)
            }
        }
    }

    private class FakeHttp(val space: String, val yandex: Boolean, val unsafe: Boolean = false) : SyncHttp {
        var exists = false
        val docs = linkedMapOf<String, String>()
        var uploads = 0
        var signedPath = ""
        var requests = 0
        private fun link(method: String) = JSONObject().put("method", method).put("templated", false)
            .put("href", "https://synthetic.yandex.net/mock").toString()

        override suspend fun request(
            method: String, url: HttpUrl, authorization: String?, headers: Map<String, String>,
            body: String?, contentType: String
        ): SyncHttpResponse {
            requests++
            val signed = url.host == "synthetic.yandex.net"
            val path = when {
                signed -> signedPath
                yandex -> requireNotNull(url.queryParameter("path"))
                else -> url.encodedPath.trimEnd('/')
            }
            if (signed) assertNull(authorization)
            if (yandex && !signed && url.encodedPath.endsWith("/download")) {
                signedPath = path
                return SyncHttpResponse(200, link("GET"))
            }
            if (path.endsWith("/" + SyncSpaceIdentity.OBJECT_NAME)) {
                assertEquals("GET", method)
                return SyncHttpResponse(200, SyncSpaceIdentity(space).encode())
            }
            val folder = "/$SHOPPING_V2_NAMESPACE"
            assertTrue(path.contains(folder))
            if (path.endsWith(folder)) {
                if (method == if (yandex) "PUT" else "MKCOL") {
                    val status = if (exists) if (yandex) 409 else 405 else 201
                    exists = true
                    return SyncHttpResponse(status, "")
                }
                if (!exists) return SyncHttpResponse(404, "")
                if (yandex) {
                    val offset = url.queryParameter("offset")!!.toInt()
                    val entries = docs.keys.drop(offset).map { JSONObject().put("name", it).put("type", "file") }
                    return SyncHttpResponse(200, JSONObject().put("type", "dir")
                        .put("_embedded", JSONObject().put("items", JSONArray(entries)).put("total", docs.size)
                            .put("offset", offset)).toString())
                }
                assertEquals("PROPFIND", method)
                val respond = { full: String, type: String ->
                    "<d:response><d:href>$full</d:href><d:propstat><d:prop><d:resourcetype>$type</d:resourcetype></d:prop>" +
                        "<d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>"
                }
                return SyncHttpResponse(207, "<d:multistatus xmlns:d=\"DAV:\">" +
                    respond("$path/", "<d:collection/>") + docs.keys.joinToString("") { respond("$path/$it", "") } +
                    "</d:multistatus>")
            }
            val file = path.substringAfterLast('/')
            assertTrue(file == SHOPPING_V2_PROBE || shoppingV2File(file))
            if (yandex && !signed) {
                assertEquals("GET", method)
                assertEquals("false", url.queryParameter("overwrite"))
                if (file in docs && !unsafe) return SyncHttpResponse(409, "")
                signedPath = path
                return SyncHttpResponse(200, link("PUT"))
            }
            if (method == "GET") return SyncHttpResponse(200, docs.getValue(file))
            assertEquals("PUT", method)
            if (!yandex) assertEquals("*", headers["If-None-Match"])
            if (file in docs && !unsafe) return SyncHttpResponse(if (yandex) 409 else 412, "")
            if (file != SHOPPING_V2_PROBE) uploads++
            docs[file] = requireNotNull(body)
            return SyncHttpResponse(201, "")
        }
    }

    private fun endpoint(provider: SyncProvider, http: FakeHttp, isCurrent: suspend () -> Boolean = { true }): ShoppingDirectory {
        val config = SyncConfig(provider, when (provider) {
            SyncProvider.WEBDAV, SyncProvider.NEXTCLOUD -> "https://example.invalid/private/"
            SyncProvider.MAIL -> "private"
            SyncProvider.YANDEX -> "disk:/private"
        }, "synthetic", "synthetic")
        return ShoppingDirectory(config, http, space, SHOPPING_V2_NAMESPACE, SHOPPING_V2_PROBE,
            SHOPPING_V2_PROBE_BODY, SHOPPING_V2_PROBE_ATTEMPT, ::shoppingV2File, SHOPPING_V2_LIMIT, isCurrent)
    }

    @Test fun allTransportsRequireAProvenIsolatedCreateOnlyDirectory() = runBlocking<Unit> {
        for (provider in SyncProvider.entries) {
            val http = FakeHttp(space, provider == SyncProvider.YANDEX)
            var current = true
            val d = endpoint(provider, http) { current }
            assertNull(d.list())
            assertFalse(http.exists)
            assertTrue(runCatching { d.upload(name, "TEST") }.isFailure)
            d.proveCreateOnly(true)
            d.upload(name, "TEST")
            assertEquals(listOf(name), d.list())
            assertEquals(1, http.uploads)
            assertEquals(SHOPPING_V2_PROBE_BODY, http.docs.getValue(SHOPPING_V2_PROBE))
            current = false
            val calls = http.requests
            assertTrue(runCatching { d.upload(name, "CHANGED") }.isFailure)
            assertEquals(calls, http.requests)
            assertEquals("TEST", http.docs[name])
        }
    }

    @Test fun overwriteProbeFailsClosedAndNeverWritesShoppingEvents() = runBlocking<Unit> {
        for (provider in SyncProvider.entries) {
            val http = FakeHttp(space, provider == SyncProvider.YANDEX, unsafe = true)
            val d = endpoint(provider, http)
            val error = runCatching { d.proveCreateOnly(true) }.exceptionOrNull() as ShoppingCreateOnlyUnverified
            assertEquals(ShoppingCreateOnlyFailure.CONFLICT_ACCEPTED, error.reason)
            assertTrue(runCatching { d.upload(name, "TEST") }.isFailure)
            assertEquals(0, http.uploads)
            assertEquals(SHOPPING_V2_PROBE_ATTEMPT, http.docs[SHOPPING_V2_PROBE])
            val retry = runCatching { d.list() }.exceptionOrNull() as ShoppingCreateOnlyUnverified
            assertEquals(ShoppingCreateOnlyFailure.INITIAL_READBACK_MISMATCH, retry.reason)
        }
    }
}
