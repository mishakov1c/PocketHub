package dev.mishakov.pockethub.sync.transport

import dev.mishakov.pockethub.wallet.WalletArea
import java.io.IOException
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONObject

/**
 * A dedicated folder in a Yandex Disk account. Reminder snapshot retirement
 * is available only on a v2 child directory, after verified publication.
 */
internal class YandexDiskObjectStore(
    private val folder: String,
    token: String,
    private val http: SyncHttp = OkHttpSyncHttp(),
    private val journal: Boolean = false,
    private val wallet: WalletArea? = null,
    private val aliases: Boolean = false,
    private val shopping: ShoppingObjectPolicy? = null,
    private val snapshots: Boolean = false
) : WalletConditionalDirectory, ValidatedInventoryStore, ReminderSnapshotDirectory {
    private val history = !journal && wallet == null && !aliases && shopping == null
    private val versions = hashMapOf<String, String>()
    override val cacheScope: String get() = folder
    override fun validator(name: String) = versions[name]
    override suspend fun readHistory(name: String): String {
        val data = read(name)
        validator(name)?.let { require(it == historyDigest(data)) { "Cloud object checksum mismatch" } }
        return data
    }
    private val auth = "OAuth $token"
    private val base = "https://cloud-api.yandex.net/v1/disk/resources".toHttpUrl()

    init {
        require(listOf(journal, wallet != null, aliases, shopping != null, snapshots).count { it } <= 1)
        require(folder.startsWith("disk:/") && !folder.endsWith("/") && folder.length > 6)
        require(token.isNotBlank() && token.none { it.isWhitespace() })
    }

    override suspend fun listNames(): List<String> = requireNotNull(inventory(false))

    override suspend fun listIfPresent(): List<String>? {
        require(journal || wallet != null || aliases || shopping != null || snapshots)
        return inventory(true)
    }

    override suspend fun createFolder() {
        require(journal || wallet != null || aliases || shopping != null || snapshots)
        val url = base.newBuilder().addQueryParameter("path", folder).build()
        http.trackedRequest("PUT", url, auth, body = "").expect(201, 409)
    }

    private suspend fun inventory(allowMissing: Boolean): List<String>? {
        if (history) versions.clear()
        var offset = 0
        val names = linkedSetOf<String>()
        val seen = hashSetOf<String>()
        var firstTotal: Int? = null
        while (true) {
            val url = base.newBuilder().addQueryParameter("path", folder)
                .addQueryParameter("limit", "100")
                .addQueryParameter("offset", offset.toString())
                .addQueryParameter("sort", "name").build()
            val response = http.trackedRequest("GET", url, auth,
                if (snapshots) mapOf("Cache-Control" to "no-cache") else emptyMap())
            if (allowMissing && offset == 0 && response.status == 404) return null
            val root = JSONObject(response.expect(200).body)
            require(root.getString("type") == "dir")
            val embedded = root.getJSONObject("_embedded")
            require(embedded.getInt("offset") == offset)
            val items = embedded.getJSONArray("items")
            val total = embedded.getInt("total")
            require(total >= 0 && items.length() <= 100)
            require(items.length() <= total - offset && (firstTotal == null || firstTotal == total))
            firstTotal = total
            if (!history) {
                val limit = wallet?.let { it.limit + 1 } ?: shopping?.limit ?: if (aliases) dev.mishakov.pockethub.workout.MAX_ALIAS_FILES else dev.mishakov.pockethub.workout.EVENT_LIMIT
                require(total <= limit)
            }
            for (i in 0 until items.length()) {
                val item = items.getJSONObject(i)
                val name = item.getString("name")
                require(seen.add(name))
                if (history) {
                    val hash = item.optString("sha256").lowercase()
                    if (hash.length == 64 && hash.all { it in '0'..'9' || it in 'a'..'f' }) versions[name] = hash
                }
                if (wallet != null) require(wallet.allowsFile(name))
                if (shopping != null) require(shopping.accepts(name))
                if (snapshots) require(SnapshotKey.allows(name)) { "Unknown snapshot object" }
                if (snapshots || wallet != null || shopping != null || inventoryObject(name, journal, aliases)) {
                    require(item.getString("type") == "file")
                    names.add(name)
                }
            }
            offset += items.length()
            if (offset >= total) break
            if (items.length() == 0) throw IOException("Incomplete cloud inventory")
        }
        return names.toList()
    }

    override suspend fun retire(name: String) {
        require(snapshots && SnapshotKey.allows(name))
        val url = base.newBuilder().addQueryParameter("path", "$folder/$name").build()
        http.trackedRequest("DELETE", url, auth).expect(204, 404)
    }

    override suspend fun read(name: String): String = download(name)

    override suspend fun readForVerification(name: String): String =
        download(name, mapOf("Cache-Control" to "no-cache"))

    private suspend fun download(name: String, headers: Map<String, String> = emptyMap()): String {
        val response = http.trackedRequest("GET", linkRequest("download", name), auth, headers).expect(200)
        val url = parseLink(response.body, "GET")
        // The signed download URL is already authorized; do not send the
        // OAuth token to a second host.
        return http.trackedRequest("GET", url, headers = headers).expect(200).body
    }

    override suspend fun createIfAbsent(name: String, content: String) {
        putNew(name, content)
    }

    override suspend fun putNew(name: String, content: String): Boolean {
        val url = linkRequest("upload", name).newBuilder()
            .addQueryParameter("overwrite", "false").build()
        val response = http.trackedRequest("GET", url, auth).expect(200, 409)
        if (response.status == 409) return false // Common transport verifies exact content.
        val upload = parseLink(response.body, "PUT")
        // 202 is not durable yet. Read-back in ImmutableObjectTransport must
        // confirm the file; if not visible yet, the outbox remains pending.
        return http.trackedRequest("PUT", upload, body = content).expect(201, 202, 409).status != 409
    }

    private fun linkRequest(operation: String, name: String): HttpUrl {
        require(if (snapshots) SnapshotKey.allows(name) else wallet?.allowsFile(name) ?: shopping?.accepts?.invoke(name) ?: acceptsCloudObject(name, journal, aliases))
        return base.newBuilder().addPathSegment(operation)
            .addQueryParameter("path", "$folder/$name").build()
    }

    private fun parseLink(body: String, method: String): HttpUrl {
        val link = JSONObject(body)
        require(link.getString("method") == method && !link.getBoolean("templated"))
        val url = link.getString("href").toHttpUrl()
        // Prevent an untrusted link from exfiltrating the OAuth token or data.
        require(url.isHttps && url.port == 443 &&
            url.username.isEmpty() && url.password.isEmpty() &&
            (url.host.endsWith(".yandex.ru") || url.host.endsWith(".yandex.net") ||
                url.host.endsWith(".yandex.com"))) { "Unexpected cloud link" }
        return url
    }
}
