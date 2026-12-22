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
        val staging = linkedMapOf<String, String>()
        var stageExists = false
        var directMailWrites = 0
        var stagedMoves = 0
        var lieOnMoveConflict = false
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
            if (url.host == "webdav.cloud.mail.ru" && path.contains("/shopping-stage-v2")) {
                if (path.endsWith("/shopping-stage-v2")) {
                    assertEquals("MKCOL", method)
                    val result = if (stageExists) 405 else 201
                    stageExists = true
                    return SyncHttpResponse(result, "")
                }
                assertTrue(stageExists)
                val temporary = path.substringAfterLast('/')
                assertTrue(temporary.matches(Regex("stage-[0-9a-f-]{36}[.]dat")))
                return when (method) {
                    "PUT" -> {
                        assertEquals("*", headers["If-None-Match"])
                        assertNull(staging.put(temporary, requireNotNull(body)))
                        SyncHttpResponse(201, "")
                    }
                    "GET" -> SyncHttpResponse(200, staging.getValue(temporary))
                    "DELETE" -> {
                        assertNotNull(staging.remove(temporary))
                        SyncHttpResponse(200, "")
                    }
                    "MOVE" -> {
                        assertEquals("F", headers["Overwrite"])
                        val destination = requireNotNull(headers["Destination"])
                        assertTrue(destination.startsWith("https://webdav.cloud.mail.ru/private/shopping-v1/"))
                        val file = destination.substringAfterLast('/')
                        assertTrue(file == SHOPPING_V2_PROBE || shoppingV2File(file))
                        stagedMoves++
                        if (file in docs && !unsafe) {
                            if (lieOnMoveConflict) docs[file] = staging.getValue(temporary)
                            SyncHttpResponse(412, "")
                        } else {
                            if (file != SHOPPING_V2_PROBE) uploads++
                            docs[file] = requireNotNull(staging.remove(temporary))
                            SyncHttpResponse(201, "")
                        }
                    }
                    else -> error(method)
                }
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
                    respond("$path/", "<d:collection/>") +
                    (if (stageExists) respond("$path/shopping-stage-v2/", "<d:collection/>") else "") +
                    docs.keys.joinToString("") { respond("$path/$it", "") } +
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
            val mail = url.host == "webdav.cloud.mail.ru"
            if (mail) directMailWrites++
            if (file in docs && !unsafe && !mail) return SyncHttpResponse(if (yandex) 409 else 412, "")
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

    @Test fun mailRepairsKnownPoisonedProbeWithoutResettingEventHistory() = runBlocking<Unit> {
        val http = FakeHttp(space, yandex = false).apply {
            exists = true
            docs[SHOPPING_V2_PROBE] = SHOPPING_V2_PROBE_ATTEMPT
            docs[name] = "Previously uploaded event"
        }
        val d = endpoint(SyncProvider.MAIL, http)
        assertEquals(listOf(name), d.list())
        d.proveCreateOnly(false)
        val next = "phs2-00000000-0000-4000-8000-000000000002.json"
        d.upload(next, "Queued edit")
        assertTrue(runCatching { d.upload(name, "MUST NOT REPLACE") }.isFailure)
        assertEquals("Previously uploaded event", http.docs[name])
        assertEquals("Queued edit", http.docs[next])
        assertEquals(SHOPPING_V2_PROBE_ATTEMPT, http.docs[SHOPPING_V2_PROBE])
        assertEquals(0, http.directMailWrites)
        assertEquals(3, http.stagedMoves)
        assertTrue(http.staging.isEmpty())
    }

    @Test fun mailRejectsUnknownMarkerOrFalseConflictWithoutSendingData() = runBlocking<Unit> {
        val http = FakeHttp(space, yandex = false).apply {
            exists = true
            docs[SHOPPING_V2_PROBE] = "Unknown content"
        }
        val d = endpoint(SyncProvider.MAIL, http)
        assertEquals(ShoppingCreateOnlyFailure.INITIAL_READBACK_MISMATCH,
            (runCatching { d.proveCreateOnly(true) }.exceptionOrNull() as ShoppingCreateOnlyUnverified).reason)
        assertEquals(0, http.stagedMoves)
        http.docs[SHOPPING_V2_PROBE] = SHOPPING_V2_PROBE_ATTEMPT
        http.lieOnMoveConflict = true
        assertEquals(ShoppingCreateOnlyFailure.CONFLICT_READBACK_MISMATCH,
            (runCatching { d.proveCreateOnly(false) }.exceptionOrNull() as ShoppingCreateOnlyUnverified).reason)
        assertTrue(runCatching { d.upload(name, "Do not upload") }.isFailure)
        assertEquals(0, http.uploads)
        assertEquals(0, http.directMailWrites)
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
            if (provider == SyncProvider.MAIL) {
                // The exact old sentinel is readable, but never sufficient to open writes.
                assertEquals(emptyList<String>(), d.list())
                val retry = runCatching { d.proveCreateOnly(false) }.exceptionOrNull() as ShoppingCreateOnlyUnverified
                assertEquals(ShoppingCreateOnlyFailure.CONFLICT_ACCEPTED, retry.reason)
                assertTrue(runCatching { d.upload(name, "STILL BLOCKED") }.isFailure)
                assertEquals(0, http.uploads)
            } else {
                val retry = runCatching { d.list() }.exceptionOrNull() as ShoppingCreateOnlyUnverified
                assertEquals(ShoppingCreateOnlyFailure.INITIAL_READBACK_MISMATCH, retry.reason)
            }
        }
    }
}
