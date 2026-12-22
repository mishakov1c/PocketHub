package dev.mishakov.pockethub.shopping

import dev.mishakov.pockethub.sync.SyncConfigSource
import dev.mishakov.pockethub.sync.SyncProvider
import dev.mishakov.pockethub.sync.transport.SyncHttp
import dev.mishakov.pockethub.sync.transport.SyncHttpResponse
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import okhttp3.Credentials
import okhttp3.HttpUrl.Companion.toHttpUrl
import java.util.UUID

internal enum class PairProduct(val token: String) { EGG("egg"), MILK("milk"), BREAD("bread") }

internal enum class PairProblem { CONNECT, CHANGED, OVERLAP, ACCESS, MISSING, UNEXPECTED, UNSAFE }
internal class PairFailure(val problem: PairProblem) : Exception()

/**
 * A disposable interoperability check only. No personal journal, arbitrary content, invitation
 * or ACL inference. Successful probes do not authorize the real shared-list transport.
 */
internal class MailPairCheck(
    private val code: String,
    private val source: SyncConfigSource,
    private val http: SyncHttp,
    private val enabled: () -> Boolean
) {
    init { require(code.matches(Regex("[0-9]{12}"))) }

    private val folder = "AS-Test-$code"
    private val root = "https://webdav.cloud.mail.ru/$folder/".toHttpUrl()
    private var revision: String? = null
    private var last: Set<PairProduct>? = null

    private fun fail(problem: PairProblem): Nothing = throw PairFailure(problem)
    private fun content(token: String) = "AS-TEST-1 $code $token"

    // A mark requires a complete read under the same credential revision, not just a valid code.
    suspend fun run(start: Boolean = false, mark: PairProduct? = null): Set<PairProduct> {
        val prior = last
        last = null
        require(!start || mark == null)
        if (mark != null && (prior == null || mark in prior)) fail(PairProblem.UNEXPECTED)
        if (!enabled()) fail(PairProblem.CHANGED)
        val generation = source.credentialRevision(create = revision == null)
            ?: fail(if (revision == null) PairProblem.CONNECT else PairProblem.CHANGED)
        if (revision != null && generation != revision) fail(PairProblem.CHANGED)
        val account = source.load() ?: fail(PairProblem.CONNECT)
        if (account.provider != SyncProvider.MAIL || account.username.isBlank() ||
            ':' in account.username || account.password.isBlank()) fail(PairProblem.CONNECT)
        // Mail config is a relative path. Reject ambiguous encodings and both the test folder
        // and all of its descendants as a personal cloud binding.
        val personal = account.folder.trim('/')
        if (personal.split('/').any { it.isBlank() || it == "." || it == ".." } ||
            personal.any { it == '\\' || it == '%' || it.isISOControl() } ||
            personal.substringBefore('/').trim().equals(folder, ignoreCase = true)) fail(PairProblem.OVERLAP)
        revision = generation
        val auth = Credentials.basic(account.username, account.password, Charsets.UTF_8)

        suspend fun guard() {
            currentCoroutineContext().ensureActive()
            if (!enabled() || source.credentialRevision() != generation) fail(PairProblem.CHANGED)
        }

        suspend fun request(
            method: String, name: String, headers: Map<String, String> = emptyMap(), body: String? = null
        ): SyncHttpResponse {
            guard()
            val result = http.request(method, root.newBuilder().addPathSegment(name).build(), auth,
                headers + ("Cache-Control" to "no-cache"), body, "text/plain; charset=utf-8")
            guard()
            if (result.status == 401 || result.status == 403) fail(PairProblem.ACCESS)
            return result
        }

        suspend fun present(name: String, value: String, invalid: PairProblem = PairProblem.UNEXPECTED): Boolean {
            val result = request("GET", name)
            if (result.status == 404) return false
            if (result.status != 200 || result.body != value) fail(invalid)
            return true
        }

        val marker = "pair-v1.txt"
        val ready = content("ready")
        suspend fun checkMarker() {
            if (!present(marker, ready)) fail(PairProblem.MISSING)
        }

        fun randomName(prefix: String) = prefix + "-" + UUID.randomUUID().toString().replace("-", "") + ".txt"
        suspend fun stage(value: String): String {
            val name = randomName("s")
            if (request("PUT", name, mapOf("If-None-Match" to "*"), value).status != 201 ||
                !present(name, value, PairProblem.UNSAFE)) fail(PairProblem.UNSAFE)
            return name
        }
        suspend fun move(name: String, destination: String): Int =
            request("MOVE", name, mapOf("Overwrite" to "F", "Destination" to
                root.newBuilder().addPathSegment(destination).build().toString())).status

        suspend fun publish(name: String, value: String) {
            // Mail may replace the bytes on conditional PUT. Never PUT to a fixed path.
            val first = stage(value)
            val second = stage(content("probe"))
            val collision = randomName("c")
            if (move(first, collision) != 201 || move(second, collision) != 412 ||
                !present(collision, value, PairProblem.UNSAFE)) fail(PairProblem.UNSAFE)
            if (name != marker) checkMarker()
            val status = move(collision, name)
            if ((status != 201 && status != 412) || !present(name, value)) fail(PairProblem.UNSAFE)
        }

        if (start && !present(marker, ready)) publish(marker, ready)
        checkMarker()
        suspend fun readProducts(): Set<PairProduct> {
            val seen = PairProduct.entries.filterTo(mutableSetOf()) {
                present(it.token + ".txt", content(it.token))
            }
            checkMarker()
            return seen
        }
        var seen = readProducts()
        if (prior != null && !seen.containsAll(prior)) fail(PairProblem.UNEXPECTED)
        if (mark != null && mark !in seen) {
            publish(mark.token + ".txt", content(mark.token))
            val after = readProducts()
            if (!after.containsAll(seen) || mark !in after) fail(PairProblem.UNEXPECTED)
            seen = after
        }
        guard()
        last = seen
        return seen
    }
}
