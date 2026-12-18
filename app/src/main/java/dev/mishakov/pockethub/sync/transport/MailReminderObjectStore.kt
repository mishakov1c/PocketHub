package dev.mishakov.pockethub.sync.transport

import java.io.IOException
import java.net.URI
import java.util.UUID
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.Credentials
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** Mail still speaks v1, but a PUT must never target a committed object. */
internal class MailReminderObjectStore(
    folderUrl: String,
    username: String,
    password: String,
    private val requireCurrent: () -> Unit,
    private val http: SyncHttp = OkHttpSyncHttp(strictUtf8 = true),
    private val credentialRevision: String? = null
) : ImmutableObjectStore {
    private val root = canonicalRoot(folderUrl)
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
        if (bound != null) requireBound(bound)
        // An existing target is never touched. The v1 caller verifies its contents.
        if (readPresent(target) != null) return@withLock
        val proofKey = if (bound != null && credentialRevision != null)
            ProofKey(root.toString(), credentialRevision, bound.id) else null
        if (proofKey == null) qualify() else proofCache.requireQualified(proofKey) { qualify() }
        // Only exact current bytes can recover a lost MOVE response.
        // An ordinary 412 still goes through existing v1 caller readback.
        try {
            move(content, target) {
                if (bound != null) requireBound(bound)
            }
            if (bound != null) requireBound(bound)
        } catch (failure: IOException) {
            qualified = false
            if (proofKey != null) proofCache.invalidate(proofKey)
            requireCurrent()
            if (bound != null) requireBound(bound)
            if (readPresent(target) != content) throw failure
        } catch (failure: Exception) {
            qualified = false
            if (proofKey != null) proofCache.invalidate(proofKey)
            throw failure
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
        check(move(a, probe)) { "Mail reminder create-only proof failed" }
        check(readPresent(probe) == a) { "Mail reminder proof readback failed" }
        check(!move(b, probe)) { "Mail permits overwriting reminder objects" }
        check(readPresent(probe) == a) { "Mail changed a protected reminder object" }
        requireCurrent()
        qualified = true
    }

    private suspend fun requireBound(expected: SyncSpaceIdentity) {
        val marker = read(SyncSpaceIdentity.OBJECT_NAME)
        check(SyncSpaceIdentity.decode(marker) == expected) { "Reminder cloud space changed" }
    }

    private suspend fun move(content: String, target: HttpUrl, beforeCommit: suspend () -> Unit = {}): Boolean {
        val source = at(stage, "stage-" + UUID.randomUUID() + ".dat")
        request("PUT", source, mapOf("If-None-Match" to "*"), content).expect(201)
        check(readPresent(source) == content) { "Mail reminder staging readback failed" }
        beforeCommit()
        // No DELETE: even a matching GET cannot prove ownership at delete time.
        // A failed/ambiguous request can leave an isolated random staging object.
        return request("MOVE", source, mapOf("Destination" to target.toString(), "Overwrite" to "F"))
            .expect(201, 412).status == 201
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

    private data class ProofKey(val root: String, val credentialRevision: String, val space: String)

    companion object {
        private const val MAIL_HOST = "webdav.cloud.mail.ru"
        private val proofCache = MailReminderProofCache<ProofKey>()

        /** Recognize Mail even if saved under the old generic WebDAV option. */
        internal fun isMailEndpoint(value: String): Boolean =
            value.toHttpUrlOrNull()?.host?.trimEnd('.') == MAIL_HOST

        private fun canonicalRoot(value: String): HttpUrl {
            // Validate the original path too: OkHttp otherwise normalizes dot paths and backslashes.
            require(value == value.trim() && value.none { it in "\\\r\n\u0000" })
            val raw = URI(value)
            val parsed = value.toHttpUrl()
            require(parsed.isHttps && parsed.host == MAIL_HOST && parsed.port == 443 &&
                raw.host?.equals(MAIL_HOST, ignoreCase = true) == true && raw.userInfo == null &&
                parsed.username.isEmpty() && parsed.password.isEmpty() &&
                parsed.query == null && parsed.fragment == null)
            val original = requireNotNull(raw.rawPath)
            require(original.startsWith("/") && !original.endsWith("//"))
            val rawSegments = original.removePrefix("/").removeSuffix("/").split("/")
            val segments = parsed.pathSegments.let { if (it.last().isEmpty()) it.dropLast(1) else it }
            require(segments.size == rawSegments.size && segments.all { part ->
                part.isNotBlank() && part !in listOf(".", "..") && part.none { c -> c in "/\\%\r\n\u0000" }
            })
            return if (parsed.encodedPath.endsWith("/")) parsed
            else parsed.newBuilder().addPathSegment("").build()
        }
    }
}

/** Process-local, bounded, monotonic proof cache. A cached failure never enables writes. */
internal class MailReminderProofCache<K>(private val nowMs: () -> Long = { System.nanoTime() / 1_000_000 }) {
    private val lock = Mutex()
    private data class Entry(val expires: Long, val qualified: Boolean)
    private val entries = LinkedHashMap<K, Entry>()

    suspend fun requireQualified(key: K, prove: suspend () -> Unit) = lock.withLock {
        val before = nowMs()
        entries.entries.removeAll { it.value.expires <= before }
        val existing = entries[key]
        if (existing != null) {
            check(existing.qualified) { "Mail reminder protection proof must be renewed later" }
            return@withLock
        }
        // Do not evict a live entry and let repeated switches generate unbounded probes.
        check(entries.size < 16) { "Too many recent Mail reminder bindings" }
        entries[key] = Entry(before + RETRY_MS, false)
        prove()
        entries[key] = Entry(nowMs() + SUCCESS_MS, true)
    }

    suspend fun invalidate(key: K) = lock.withLock {
        if (key in entries) entries[key] = Entry(nowMs() + RETRY_MS, false)
    }

    companion object {
        internal const val SUCCESS_MS = 6L * 60 * 60 * 1000
        internal const val RETRY_MS = 15L * 60 * 1000
    }
}
