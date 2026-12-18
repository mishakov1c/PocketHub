package dev.mishakov.pockethub.sync.transport

import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.Credentials
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl

/** Mail still speaks v1, but a PUT must never target a committed object. */
internal class MailReminderObjectStore(
    folderUrl: String,
    username: String,
    password: String,
    private val requireCurrent: () -> Unit,
    private val http: SyncHttp = OkHttpSyncHttp(strictUtf8 = true)
) : ImmutableObjectStore {
    private val root = folderUrl.toHttpUrl().let {
        require(it.isHttps && it.host == "webdav.cloud.mail.ru" && it.port == 443)
        require(it.username.isEmpty() && it.password.isEmpty() && it.query == null && it.fragment == null)
        val segments = it.pathSegments.dropLast(1)
        require(it.encodedPath.endsWith("/") && segments.isNotEmpty() && segments.all { part ->
            part.isNotBlank() && part !in listOf(".", "..") && part.none { c -> c in "/\\%\r\n\u0000" }
        })
        it
    }
    private val auth = Credentials.basic(username, password, Charsets.UTF_8)
    private val delegate = WebDavObjectStore(folderUrl, username, password, http)
    private val stage = root.newBuilder().addPathSegment("reminder-stage-v1").addPathSegment("").build()
    private val lock = Mutex()
    private var qualified = false
    private var activeSpace: SyncSpaceIdentity? = null

    internal fun bindForWrite(identity: SyncSpaceIdentity) { activeSpace = identity }

    override suspend fun listNames(): List<String> {
        requireCurrent()
        return delegate.listNames().also { requireCurrent() }
    }

    override suspend fun read(name: String): String = request("GET", committed(name)).expect(200).body

    override suspend fun createIfAbsent(name: String, content: String) = lock.withLock {
        val target = committed(name)
        require(content.toByteArray(Charsets.UTF_8).size <= 8 * 1024 * 1024)
        val bound = activeSpace
        if (name != SyncSpaceIdentity.OBJECT_NAME) checkNotNull(bound)
        qualify()
        // Only exact current bytes can recover a lost MOVE response.
        // An ordinary 412 still goes through existing v1 caller readback.
        try {
            move(content, target) {
                if (bound != null) requireBound(bound)
            }
            if (bound != null) requireBound(bound)
        } catch (failure: IOException) {
            requireCurrent()
            if (bound != null) requireBound(bound)
            if (readPresent(target) != content) throw failure
        }
        requireCurrent()
    }

    private suspend fun qualify() {
        requireCurrent()
        if (qualified) return
        request("MKCOL", stage).expect(201, 405)
        val probe = at(root, "reminder-probe-" + UUID.randomUUID() + ".dat")
        val a = "probe-" + UUID.randomUUID()
        val b = "probe-" + UUID.randomUUID()
        var ownsProbe = false
        try {
            check(move(a, probe)) { "Mail reminder create-only proof failed" }
            ownsProbe = true
            check(readPresent(probe) == a) { "Mail reminder proof readback failed" }
            check(!move(b, probe)) { "Mail permits overwriting reminder objects" }
            check(readPresent(probe) == a) { "Mail changed a protected reminder object" }
            requireCurrent()
            qualified = true
        } finally {
            if (ownsProbe) cleanup(probe)
        }
    }

    private suspend fun requireBound(expected: SyncSpaceIdentity) {
        val marker = read(SyncSpaceIdentity.OBJECT_NAME)
        check(SyncSpaceIdentity.decode(marker) == expected) { "Reminder cloud space changed" }
    }

    private suspend fun move(content: String, target: HttpUrl, beforeCommit: suspend () -> Unit = {}): Boolean {
        val source = at(stage, "stage-" + UUID.randomUUID() + ".dat")
        request("PUT", source, mapOf("If-None-Match" to "*"), content).expect(201)
        var moved = false
        try {
            check(readPresent(source) == content) { "Mail reminder staging readback failed" }
            beforeCommit()
            moved = request("MOVE", source, mapOf("Destination" to target.toString(), "Overwrite" to "F"))
                .expect(201, 412).status == 201
            return moved
        } finally {
            if (!moved) cleanup(source)
        }
    }

    private suspend fun cleanup(owned: HttpUrl) {
        try {
            request("DELETE", owned).expect(200, 204, 404)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Never clean up when the binding changed, or remove committed targets.
        }
    }

    private suspend fun readPresent(url: HttpUrl): String? {
        val result = request("GET", url)
        return if (result.status == 404) null else result.expect(200).body
    }

    private fun committed(name: String): HttpUrl {
        require(SyncWire.isChangeName(name) || name == SyncSpaceIdentity.OBJECT_NAME)
        return at(root, name)
    }

    private suspend fun request(
        method: String, url: HttpUrl, headers: Map<String, String> = emptyMap(), body: String? = null
    ): SyncHttpResponse {
        requireCurrent()
        return http.request(method, url, auth, headers + ("Cache-Control" to "no-cache"), body)
            .also { requireCurrent() }
    }

    private fun at(folder: HttpUrl, name: String) = folder.newBuilder().addPathSegment(name).build()
}