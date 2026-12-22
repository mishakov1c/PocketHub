package dev.mishakov.pockethub.sync.transport

import dev.mishakov.pockethub.sync.SyncChange
import dev.mishakov.pockethub.sync.SyncEnvelope
import dev.mishakov.pockethub.sync.SyncRevision
import java.io.File
import java.io.IOException
import java.net.SocketTimeoutException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = android.app.Application::class)
class ReminderHistoryCacheTest {
    @get:Rule val root = TemporaryFolder()

    private class History : ValidatedInventoryStore {
        var downloads = 0
        var fail: String? = null
        var useValidators = true
        val records = linkedMapOf<String, String>()
        override var cacheScope = "folder"
        override fun validator(name: String) = if (useValidators) historyDigest(records.getValue(name)) else null
        override suspend fun listNames() = records.keys.toList()
        override suspend fun createIfAbsent(name: String, content: String) = error("Unexpected upload")
        override suspend fun read(name: String): String = error("Unexpected marker or receipt")
        override suspend fun readHistory(name: String): String {
            if (fail == name) throw SocketTimeoutException()
            downloads++
            return records.getValue(name)
        }
        fun append(index: Long): String {
            val revision = SyncRevision(index, "pc")
            val name = SyncWire.name(revision)
            records[name] = SyncWire.encode(SyncEnvelope("reminders", SyncChange("item", revision, null)))
            return name
        }
        suspend fun fetch(cache: File, space: String = "space"): List<SyncEnvelope> =
            ImmutableObjectTransport(this, cache).readListed(listNames(), space)
    }

    @Test fun checkedCacheSurvivesTransientFailureAndNeverSubstitutesAnIncompleteListing() = runBlocking<Unit> {
        val store = History()
        val cache = root.newFolder()
        val first = store.append(1)
        store.append(2)
        store.append(3)
        store.fail = store.append(4)
        assertTrue(runCatching { store.fetch(cache) }.exceptionOrNull() is SocketTimeoutException)
        assertEquals(3, store.downloads)
        store.fail = null
        assertEquals(4, store.fetch(cache).size)
        assertEquals(4, store.downloads)
        store.fetch(cache)
        assertEquals(4, store.downloads)
        cache.listFiles()!!.single().writeText("corrupt")
        store.fetch(cache)
        assertEquals(8, store.downloads)
        store.records.remove(first)
        assertTrue(runCatching { store.fetch(cache) }.exceptionOrNull() is IOException)
    }

    @Test fun nameIsNeverEnoughAndAReplacedRevisionIsRejected() = runBlocking<Unit> {
        val store = History()
        val cache = root.newFolder()
        val first = store.append(1)
        store.fetch(cache)
        store.fetch(cache, "other-space")
        store.cacheScope = "other-folder"
        store.fetch(cache)
        store.useValidators = false
        store.fetch(cache)
        store.fetch(cache)
        assertEquals(5, store.downloads)
        store.records[first] = store.records.getValue(first).replace("item", "other")
        assertTrue(runCatching { store.fetch(cache) }.exceptionOrNull() is IllegalArgumentException)
    }

    @Test fun forbiddenOptionalDavPropertiesFallBackToDownloadsButNeverAuthorizeAReplacement() = runBlocking<Unit> {
        val cache = root.newFolder()
        val records = History()
        val name = records.append(1)
        var gets = 0
        var status = 403
        val http = object : SyncHttp {
            override suspend fun request(
                method: String, url: okhttp3.HttpUrl, authorization: String?,
                headers: Map<String, String>, body: String?, contentType: String
            ): SyncHttpResponse {
                if (method == "GET") {
                    gets++
                    return SyncHttpResponse(200, records.records.getValue(name), "\"some-tag\"")
                }
                check(method == "PROPFIND")
                fun row(path: String, type: String) = """
                    <d:response><d:href>/sync/$path</d:href>
                    <d:propstat><d:prop><d:getetag/></d:prop>
                    <d:status>HTTP/1.1 $status Unavailable</d:status></d:propstat>
                    <d:propstat><d:prop><d:resourcetype>$type</d:resourcetype></d:prop>
                    <d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>
                """
                return SyncHttpResponse(207, """<d:multistatus xmlns:d="DAV:">
                    ${row("", "<d:collection/>")}${row(name, "")}</d:multistatus>""")
            }
        }
        val adapter = WebDavObjectStore("https://webdav.cloud.mail.ru/sync/", "user", "test", http)
        suspend fun fetch() = ImmutableObjectTransport(adapter, cache).readListed(adapter.listNames(), "space")
        fetch()
        status = 404
        fetch()
        assertEquals(2, gets)
        records.records[name] = records.records.getValue(name).replace("item", "other")
        assertTrue(runCatching { fetch() }.exceptionOrNull() is IllegalArgumentException)
        assertEquals(3, gets)
    }

    @Test fun realDavAdaptersRevalidateOrDownloadAndRejectSameNameReplacements() = runBlocking<Unit> {
        for (host in listOf("webdav.cloud.mail.ru", "dav.example.com")) {
            val records = History()
            val name = records.append(1)
            val cache = root.newFolder()
            var tag: String? = "\"original\""
            var downloads = 0
            val http = object : SyncHttp {
                override suspend fun request(
                    method: String, url: okhttp3.HttpUrl, authorization: String?,
                    headers: Map<String, String>, body: String?, contentType: String
                ): SyncHttpResponse {
                    assertEquals(host, url.host)
                    assertTrue(authorization.orEmpty().startsWith("Basic "))
                    if (method == "GET") {
                        assertEquals("/sync/$name", url.encodedPath)
                        downloads++
                        return SyncHttpResponse(200, records.records.getValue(name), tag)
                    }
                    assertEquals("PROPFIND", method)
                    fun row(path: String, type: String, etag: String = "") =
                        """<d:response><d:href>/sync/$path</d:href><d:propstat><d:prop>
                        <d:resourcetype>$type</d:resourcetype>$etag</d:prop>
                        <d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>"""
                    val etag = tag?.let { "<d:getetag>$it</d:getetag>" }.orEmpty()
                    return SyncHttpResponse(207, """<d:multistatus xmlns:d="DAV:">
                        ${row("", "<d:collection/>")}${row(name, "", etag)}</d:multistatus>""")
                }
            }
            val adapter = WebDavObjectStore("https://$host/sync/", "synthetic", "synthetic", http)
            suspend fun fetch() = ImmutableObjectTransport(adapter, cache).readListed(adapter.listNames(), "space")
            assertEquals(fetch(), fetch())
            assertEquals(1, downloads)
            for (unreliable in listOf("W/\"original\"", null)) {
                tag = unreliable
                fetch()
            }
            assertEquals(3, downloads)
            tag = "\"replacement\""
            records.records[name] = records.records.getValue(name).replace("item", "different")
            assertTrue(runCatching { fetch() }.exceptionOrNull() is IllegalArgumentException)
            assertEquals(4, downloads)
        }
    }

    @Test fun realYandexAdapterRevalidatesSha256AndDoesNotTrustOtherMetadata() = runBlocking<Unit> {
        val records = History()
        val name = records.append(1)
        val cache = root.newFolder()
        var checksum: String? = historyDigest(records.records.getValue(name))
        var downloads = 0
        val http = object : SyncHttp {
            override suspend fun request(
                method: String, url: okhttp3.HttpUrl, authorization: String?,
                headers: Map<String, String>, body: String?, contentType: String
            ): SyncHttpResponse {
                assertEquals("GET", method)
                return when (url.host) {
                    "cloud-api.yandex.net" -> {
                        assertEquals("OAuth synthetic", authorization)
                        if (url.encodedPath.endsWith("/download")) {
                            assertEquals("disk:/sync/$name", url.queryParameter("path"))
                            SyncHttpResponse(200, """{"method":"GET","templated":false,
                                "href":"https://download.yandex.net/test-object"}""")
                        } else {
                            val item = org.json.JSONObject().put("type", "file").put("name", name)
                                .put("md5", "0123456789abcdef0123456789abcdef").put("size", 100)
                                .put("modified", "2026-12-22T00:00:00Z")
                            checksum?.let { item.put("sha256", it) }
                            SyncHttpResponse(200, org.json.JSONObject().put("type", "dir")
                                .put("_embedded", org.json.JSONObject().put("total", 1)
                                    .put("offset", 0).put("items", org.json.JSONArray().put(item))).toString())
                        }
                    }
                    "download.yandex.net" -> {
                        assertEquals(null, authorization)
                        downloads++
                        SyncHttpResponse(200, records.records.getValue(name))
                    }
                    else -> error("Unexpected HTTP request")
                }
            }
        }
        val adapter = YandexDiskObjectStore("disk:/sync", "synthetic", http)
        suspend fun fetch() = ImmutableObjectTransport(adapter, cache).readListed(adapter.listNames(), "space")
        assertEquals(fetch(), fetch())
        assertEquals(1, downloads)
        for (unreliable in listOf("not-a-digest", null)) {
            checksum = unreliable
            fetch()
        }
        assertEquals(3, downloads)
        checksum = "0".repeat(64)
        assertTrue(runCatching { fetch() }.exceptionOrNull() is IllegalArgumentException)
        assertEquals(4, downloads)
        records.records[name] = records.records.getValue(name).replace("item", "different")
        checksum = historyDigest(records.records.getValue(name))
        assertTrue(runCatching { fetch() }.exceptionOrNull() is IllegalArgumentException)
        assertEquals(5, downloads)
    }
}
