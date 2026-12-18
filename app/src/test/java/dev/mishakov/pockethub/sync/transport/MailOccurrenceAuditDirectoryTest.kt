package dev.mishakov.pockethub.sync.transport

import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class MailOccurrenceAuditDirectoryTest {
    private val root = "https://webdav.cloud.mail.ru/isolated-test/"
    private val name = "audit-" + "a".repeat(64) + ".json"
    private val space = "12345678-1234-4123-8123-123456789abc"

    @Test fun onlyNoOverwriteMoveCanTouchAnAuditObject() = runBlocking {
        val http = SyntheticDav(root, space)
        val directory = MailOccurrenceAuditDirectory(root, "test", "synthetic", {}, http)
        directory.requireProvenCreateOnly(space)
        directory.createOnly(name, "original")
        directory.createOnly(name, "conflicting")
        assertEquals("original", directory.readExact(name, 128))
        assertFalse(http.methods.any { (method, path) -> method == "PUT" && path.endsWith(name) })
        assertTrue(http.moves.all { it.second == "F" })
        assertEquals(1, http.files.keys.count { it.contains("occurrence-audit-v1") })
    }

    @Test fun unsafeMoveFailsProbeAndNeverTouchesAnEvent() = runBlocking {
        val http = SyntheticDav(root, space, honorsOverwrite = false)
        val directory = MailOccurrenceAuditDirectory(root, "test", "synthetic", {}, http)
        assertTrue(runCatching { directory.requireProvenCreateOnly(space) }.isFailure)
        assertTrue(runCatching { directory.createOnly(name, "blocked") }.isFailure)
        assertFalse(http.moves.any { it.first.endsWith(name) })
    }

    private class SyntheticDav(root: String, space: String, private val honorsOverwrite: Boolean = true) : SyncHttp {
        val files = mutableMapOf(root + SyncSpaceIdentity.OBJECT_NAME to SyncSpaceIdentity(space).encode())
        val methods = mutableListOf<Pair<String, String>>()
        val moves = mutableListOf<Pair<String, String>>()

        override suspend fun request(
            method: String, url: HttpUrl, authorization: String?, headers: Map<String, String>,
            body: String?, contentType: String
        ): SyncHttpResponse {
            val path = url.toString()
            methods += method to path
            fun response(status: Int, bytes: String = "") = SyncHttpResponse(status, bytes)
            return when (method) {
                "GET" -> files[path]?.let { response(200, it) } ?: response(404)
                "MKCOL" -> response(201)
                // Intentionally ignores the conditional PUT header like observed Mail.ru.
                "PUT" -> { files[path] = requireNotNull(body); response(201) }
                "MOVE" -> {
                    val dest = headers.getValue("Destination")
                    val overwrite = headers.getValue("Overwrite")
                    moves += dest to overwrite
                    if (honorsOverwrite && overwrite == "F" && dest in files) response(412)
                    else { files[dest] = requireNotNull(files.remove(path)); response(201) }
                }
                "DELETE" -> if (files.remove(path) != null) response(204) else response(404)
                else -> error("Unexpected provider call")
            }
        }
    }
}
