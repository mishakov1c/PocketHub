package dev.mishakov.pockethub.sync.transport

import dev.mishakov.pockethub.wallet.WalletArea
import android.util.Xml
import java.io.StringReader
import java.util.UUID
import kotlinx.coroutines.CancellationException
import okhttp3.Credentials
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.xmlpull.v1.XmlPullParser

/**
 * A pre-created HTTPS DAV directory, usable for Nextcloud and Mail Cloud once
 * the server's conditional writes have passed conformance checks.
 */
internal class WebDavObjectStore(
    folderUrl: String,
    username: String,
    password: String,
    private val http: SyncHttp = OkHttpSyncHttp(),
    private val journal: Boolean = false,
    private val wallet: WalletArea? = null,
    private val aliases: Boolean = false,
    private val shopping: ShoppingObjectPolicy? = null,
    private val shoppingMail: Boolean = false,
    private val snapshots: Boolean = false
) : WalletConditionalDirectory, ValidatedInventoryStore, ReminderSnapshotDirectory {
    private val history = journal.not() && wallet == null && !aliases && shopping == null
    private val versions = java.util.concurrent.ConcurrentHashMap<String, String>()
    private val login = username
    override val cacheScope: String get() = "$folder\n$login"
    override fun validator(name: String) = versions[name]
    override suspend fun readHistory(name: String): String {
        val response = http.trackedRequest("GET", objectUrl(name), auth).expect(200)
        val tag = validator(name)
        if (tag != null && response.etag != tag) {
            if (response.etag?.startsWith('"') == true) throw java.io.IOException("Cloud object changed during download")
            versions.remove(name)
        }
        return response.body
    }
    private val folder = folderUrl.toHttpUrl().let { url ->
        require(url.isHttps && url.username.isEmpty() && url.password.isEmpty() &&
            url.query == null && url.fragment == null)
        if (url.encodedPath.endsWith("/")) url else url.newBuilder().addPathSegment("").build()
    }
    private val auth = Credentials.basic(username, password, Charsets.UTF_8)
    private val shoppingMailStage =
        if (shoppingMail) folder.newBuilder().addPathSegment("shopping-stage-v2").addPathSegment("").build() else null
    private var mailStageReady = false

    init {
        require(listOf(journal, wallet != null, aliases, shopping != null, snapshots).count { it } <= 1)
        require(username.isNotBlank() && !username.contains(':') && password.isNotBlank())
        require(!shoppingMail || shopping != null && folder.host == "webdav.cloud.mail.ru" && folder.port == 443)
    }

    override suspend fun listNames(): List<String> = requireNotNull(inventory(false))

    override suspend fun listIfPresent(): List<String>? {
        require(journal || wallet != null || aliases || shopping != null || snapshots)
        return inventory(true)
    }

    override suspend fun createFolder() {
        require(journal || wallet != null || aliases || shopping != null || snapshots)
        http.trackedRequest("MKCOL", folder, auth).expect(201, 405)
    }

    private suspend fun inventory(allowMissing: Boolean): List<String>? {
        if (history) versions.clear()
        val response = http.trackedRequest(
            "PROPFIND", folder, auth, if (snapshots) mapOf("Depth" to "1", "Cache-Control" to "no-cache") else mapOf("Depth" to "1"),
            """<?xml version="1.0" encoding="UTF-8"?><d:propfind xmlns:d="DAV:"><d:prop><d:resourcetype/>${if (history) "<d:getetag/>" else ""}</d:prop></d:propfind>""",
            "application/xml"
        )
        if (allowMissing && response.status == 404) return null
        return parseInventory(response.expect(207).body)
    }

    override suspend fun retire(name: String) {
        require(snapshots && SnapshotKey.allows(name))
        http.trackedRequest("DELETE", objectUrl(name), auth).expect(204, 200, 404)
    }

    override suspend fun read(name: String): String =
        http.trackedRequest("GET", objectUrl(name), auth,
            if (shopping != null) mapOf("Cache-Control" to "no-cache") else emptyMap()).expect(200).body

    override suspend fun readForVerification(name: String): String =
        http.trackedRequest("GET", objectUrl(name), auth,
            headers = mapOf("Cache-Control" to "no-cache")).expect(200).body

    override suspend fun createIfAbsent(name: String, content: String) {
        putNew(name, content)
    }

    override suspend fun putNew(name: String, content: String): Boolean {
        val target = objectUrl(name)
        shoppingMailStage?.let { return putShoppingMailObject(it, target, content) }
        // A server that ignores this header is NOT compatible. A live
        // create-only conformance probe is required before enabling a provider.
        return http.trackedRequest("PUT", target, auth, mapOf("If-None-Match" to "*"), content)
            .expect(201, 412).status == 201
    }

    // Mail.ru accepted a second conditional PUT with 201 and replaced the bytes.
    // Only a no-overwrite MOVE may write to a list event path on this provider.
    private suspend fun putShoppingMailObject(stage: HttpUrl, target: HttpUrl, content: String): Boolean {
        if (!mailStageReady) {
            http.trackedRequest("MKCOL", stage, auth).expect(201, 405)
            mailStageReady = true
        }
        val source = stage.newBuilder().addPathSegment("stage-${UUID.randomUUID()}.dat").build()
        http.trackedRequest("PUT", source, auth, mapOf("If-None-Match" to "*"), content).expect(201)
        var moved = false
        try {
            check(http.trackedRequest("GET", source, auth, mapOf("Cache-Control" to "no-cache"))
                .expect(200).body == content) { "Shopping stage readback mismatch" }
            moved = http.trackedRequest("MOVE", source, auth,
                mapOf("Destination" to target.toString(), "Overwrite" to "F")).expect(201, 412).status == 201
            return moved
        } finally {
            if (!moved) {
                // Only the exact object generated by this attempt. Never delete a destination.
                try {
                    http.trackedRequest("DELETE", source, auth).expect(200, 204, 404)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    // An orphan in the reserved staging subfolder cannot enter the event inventory.
                }
            }
        }
    }

    private fun objectUrl(name: String): HttpUrl {
        require(if (snapshots) SnapshotKey.allows(name) else wallet?.allowsFile(name) ?: shopping?.accepts?.invoke(name) ?: acceptsCloudObject(name, journal, aliases))
        return folder.newBuilder().addPathSegment(name).build()
    }

    private fun parseInventory(body: String): List<String> {
        require(!body.contains("<!DOCTYPE", ignoreCase = true))
        val parser = Xml.newPullParser()
        parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true)
        parser.setInput(StringReader(body))
        val names = mutableListOf<String>()
        var rootSeen = false
        var folderSeen = false
        var mailStageSeen = false
        var responseDepth = -1
        var href: String? = null
        var success = false
        var collection = false
        var resourceTypeSeen = false
        var tag: String? = null
        var properties = false
        var propertyType = false
        var propertyTag: String? = null
        var propertyStatus: String? = null
        val basePath = folder.pathSegments.dropLastWhile { it.isEmpty() }
        while (parser.eventType != XmlPullParser.END_DOCUMENT) {
            if (parser.eventType == XmlPullParser.START_TAG && parser.namespace == "DAV:") {
                when (parser.name) {
                    "multistatus" -> {
                        require(parser.depth == 1 && !rootSeen)
                        rootSeen = true
                    }
                    "response" -> {
                        require(rootSeen && responseDepth == -1 && parser.depth == 2)
                        responseDepth = parser.depth
                        href = null
                        success = false
                        collection = false
                        resourceTypeSeen = false
                        tag = null
                    }
                    "propstat" -> if (history && parser.depth == responseDepth + 1) {
                        properties = true
                        propertyType = false
                        propertyTag = null
                        propertyStatus = null
                    }
                    "getetag" -> if (properties && parser.depth == responseDepth + 3) {
                        propertyTag = parser.nextText().trim()
                    }
                    "href" -> if (responseDepth >= 0 && parser.depth == responseDepth + 1) {
                        require(href == null)
                        href = parser.nextText()
                    }
                    "status" -> if (responseDepth >= 0) {
                        val status = parser.nextText().trim().split(Regex("\\s+")).getOrNull(1)
                        if (properties) propertyStatus = status
                        else {
                            require(status == "200") { "Incomplete DAV inventory" }
                            success = true
                        }
                    }
                    "resourcetype" -> if (responseDepth >= 0) {
                        if (properties) propertyType = true else resourceTypeSeen = true
                    }
                    "collection" -> if (responseDepth >= 0) collection = true
                }
            } else if (properties && parser.eventType == XmlPullParser.END_TAG &&
                parser.namespace == "DAV:" && parser.name == "propstat" && parser.depth == responseDepth + 1
            ) {
                properties = false
                if (propertyType) {
                    require(propertyStatus == "200")
                    success = true
                    resourceTypeSeen = true
                    tag = propertyTag?.takeIf { it.length in 3..512 && it.first() == '"' && it.last() == '"' &&
                        it.substring(1, it.lastIndex).all { c -> c.code in 33..126 && c != '"' } }
                } else require(propertyStatus == "404" || propertyStatus == "403" || propertyStatus == "200")
            } else if (parser.eventType == XmlPullParser.END_TAG &&
                parser.namespace == "DAV:" && parser.name == "response" && parser.depth == responseDepth
            ) {
                require(success && resourceTypeSeen)
                val url = requireNotNull(folder.resolve(requireNotNull(href)))
                require(url.scheme == folder.scheme && url.host == folder.host &&
                    url.port == folder.port && url.query == null && url.fragment == null)
                val path = url.pathSegments.dropLastWhile { it.isEmpty() }
                if (path == basePath) {
                    require(collection)
                    folderSeen = true
                } else {
                    require(path.size == basePath.size + 1 && path.dropLast(1) == basePath)
                    val name = path.last()
                    if (shoppingMail && name == "shopping-stage-v2") {
                        require(collection && !mailStageSeen)
                        mailStageSeen = true
                    } else {
                        if (wallet != null) require(wallet.allowsFile(name))
                        if (shopping != null) require(shopping.accepts(name))
                        if (snapshots) require(SnapshotKey.allows(name)) { "Unknown snapshot object" }
                        if (snapshots || wallet != null || shopping != null || inventoryObject(name, journal, aliases)) {
                            require(!collection)
                            if (history) tag?.let { versions[name] = it }
                            names += name
                        }
                    }
                }
                responseDepth = -1
            }
            parser.next()
        }
        require(rootSeen && folderSeen && responseDepth == -1) { "Incomplete DAV inventory" }
        if (wallet != null) require(names.size <= wallet.limit + 1 && names.toSet().size == names.size)
        if (shopping != null) require(names.size <= shopping.limit && names.toSet().size == names.size)
        return names
    }
}
