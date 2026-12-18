package dev.mishakov.pockethub.sync.transport

import dev.mishakov.pockethub.sync.OccurrenceAuditDirectoryV1
import dev.mishakov.pockethub.sync.OccurrenceAuditWireV1
import java.util.UUID
import kotlinx.coroutines.CancellationException
import okhttp3.Credentials
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl

/**
 * One optional provider adapter; not constructed by normal sync. It needs an
 * explicit account-generation guard and isolated provider qualification first.
 */
internal class MailOccurrenceAuditDirectory(
    syncRoot: String,
    username: String,
    password: String,
    private val requireCurrentProfile: () -> Unit,
    private val http: SyncHttp = OkHttpSyncHttp(strictUtf8 = true, maxResponseBytes = OccurrenceAuditWireV1.MAX_BYTES.toLong())
) : OccurrenceAuditDirectoryV1 {
    private val root = syncRoot.toHttpUrl().let {
        require(it.isHttps && it.host == "webdav.cloud.mail.ru" && it.port == 443 &&
            it.username.isEmpty() && it.password.isEmpty() && it.query == null && it.fragment == null)
        require(it.encodedPath != "/")
        if (it.encodedPath.endsWith("/")) it else it.newBuilder().addPathSegment("").build()
    }
    private val auth = Credentials.basic(username, password, Charsets.UTF_8)
    private val audit = child(root, OccurrenceAuditWireV1.DIRECTORY)
    private val staging = child(audit, "audit-stage-v1")
    private var writableFor: String? = null

    override suspend fun requireLiveBinding(spaceId: String) {
        requireCurrentProfile()
        val marker = request("GET", objectAt(root, SyncSpaceIdentity.OBJECT_NAME)).expect(200).body
        require(SyncSpaceIdentity.decode(marker).id == spaceId)
        requireCurrentProfile()
    }

    override suspend fun requireProvenCreateOnly(spaceId: String) {
        requireLiveBinding(spaceId)
        if (writableFor == spaceId) return
        request("MKCOL", audit).expect(201, 405)
        request("MKCOL", staging).expect(201, 405)
        val target = objectAt(audit, "probe-${UUID.randomUUID()}.dat")
        val first = "audit-first-${UUID.randomUUID()}"
        val other = "audit-second-${UUID.randomUUID()}"
        // Same parent/primitive as the real object. Only this sacrificial target
        // can be touched by the deliberate duplicate attempt.
        var ownTarget = false
        try {
            require(move(first, target))
            require(readAt(target, OccurrenceAuditWireV1.MAX_BYTES) == first)
            ownTarget = true
            require(!move(other, target))
            require(readAt(target, OccurrenceAuditWireV1.MAX_BYTES) == first)
            requireLiveBinding(spaceId)
            writableFor = spaceId
        } finally {
            // Reserved random synthetic file only, never an audit event.
            if (ownTarget) cleanup(target)
        }
    }

    override suspend fun readExact(name: String, maxBytes: Int): String? {
        require(maxBytes in 1..OccurrenceAuditWireV1.MAX_BYTES)
        return readAt(auditObject(name), maxBytes)
    }

    override suspend fun createOnly(name: String, document: String) {
        val spaceId = requireNotNull(writableFor)
        requireLiveBinding(spaceId)
        require(document.toByteArray(Charsets.UTF_8).size <= OccurrenceAuditWireV1.MAX_BYTES)
        move(document, auditObject(name))
        requireLiveBinding(spaceId)
    }

    private fun auditObject(name: String): HttpUrl {
        require(Regex("audit-[0-9a-f]{64}[.]json").matches(name))
        return objectAt(audit, name)
    }

    private suspend fun move(contents: String, target: HttpUrl): Boolean {
        val source = objectAt(staging, "stage-${UUID.randomUUID()}.dat")
        request("PUT", source, mapOf("If-None-Match" to "*"), contents).expect(201)
        var moved = false
        try {
            require(readAt(source, OccurrenceAuditWireV1.MAX_BYTES) == contents)
            moved = request("MOVE", source, mapOf("Destination" to target.toString(), "Overwrite" to "F"))
                .expect(201, 412).status == 201
            return moved
        } finally {
            if (!moved) cleanup(source)
        }
    }

    private suspend fun cleanup(url: HttpUrl) {
        try {
            request("DELETE", url).expect(200, 204, 404)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // A synthetic orphan is outside the exact audit-event lookup grammar.
        }
    }

    private suspend fun readAt(url: HttpUrl, maxBytes: Int): String? {
        val result = request("GET", url)
        if (result.status == 404) return null
        return result.expect(200).body.also { require(it.toByteArray(Charsets.UTF_8).size <= maxBytes) }
    }

    private suspend fun request(
        method: String, url: HttpUrl, headers: Map<String, String> = emptyMap(), body: String? = null
    ): SyncHttpResponse {
        requireCurrentProfile()
        return http.request(method, url, auth, headers + ("Cache-Control" to "no-cache"), body)
    }

    private fun child(base: HttpUrl, name: String): HttpUrl =
        base.newBuilder().addPathSegment(name).addPathSegment("").build()

    private fun objectAt(base: HttpUrl, name: String): HttpUrl =
        base.newBuilder().addPathSegment(name).build()
}
