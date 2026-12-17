package dev.mishakov.pockethub.sync.transport

import dev.mishakov.pockethub.wallet.WalletArea
import android.util.Xml
import java.io.StringReader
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
    private val shopping: ShoppingObjectPolicy? = null
) : WalletConditionalDirectory {
    private val folder = folderUrl.toHttpUrl().let { url ->
        require(url.isHttps && url.username.isEmpty() && url.password.isEmpty() &&
            url.query == null && url.fragment == null)
        if (url.encodedPath.endsWith("/")) url else url.newBuilder().addPathSegment("").build()
    }
    private val auth = Credentials.basic(username, password, Charsets.UTF_8)

    init {
        require(listOf(journal, wallet != null, aliases, shopping != null).count { it } <= 1)
        require(username.isNotBlank() && !username.contains(':') && password.isNotBlank())
    }

    override suspend fun listNames(): List<String> = requireNotNull(inventory(false))

    override suspend fun listIfPresent(): List<String>? {
        require(journal || wallet != null || aliases || shopping != null)
        return inventory(true)
    }

    override suspend fun createFolder() {
        require(journal || wallet != null || aliases || shopping != null)
        http.request("MKCOL", folder, auth).expect(201, 405)
    }

    private suspend fun inventory(allowMissing: Boolean): List<String>? {
        val response = http.request(
            "PROPFIND", folder, auth, mapOf("Depth" to "1"),
            """<?xml version="1.0" encoding="UTF-8"?><d:propfind xmlns:d="DAV:"><d:prop><d:resourcetype/></d:prop></d:propfind>""",
            "application/xml"
        )
        if (allowMissing && response.status == 404) return null
        return parseInventory(response.expect(207).body)
    }

    override suspend fun read(name: String): String =
        http.request("GET", objectUrl(name), auth).expect(200).body

    override suspend fun createIfAbsent(name: String, content: String) {
        putNew(name, content)
    }

    override suspend fun putNew(name: String, content: String): Boolean {
        // A server that ignores this header is NOT compatible. A live
        // create-only conformance probe is required before enabling a provider.
        return http.request("PUT", objectUrl(name), auth, mapOf("If-None-Match" to "*"), content)
            .expect(201, 412).status == 201
    }

    private fun objectUrl(name: String): HttpUrl {
        require(wallet?.allowsFile(name) ?: shopping?.accepts?.invoke(name) ?: acceptsCloudObject(name, journal, aliases))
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
        var responseDepth = -1
        var href: String? = null
        var success = false
        var collection = false
        var resourceTypeSeen = false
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
                    }
                    "href" -> if (responseDepth >= 0 && parser.depth == responseDepth + 1) {
                        require(href == null)
                        href = parser.nextText()
                    }
                    "status" -> if (responseDepth >= 0) {
                        val status = parser.nextText().trim().split(Regex("\\s+")).getOrNull(1)
                        require(status == "200") { "Incomplete DAV inventory" }
                        success = true
                    }
                    "resourcetype" -> if (responseDepth >= 0) resourceTypeSeen = true
                    "collection" -> if (responseDepth >= 0) collection = true
                }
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
                    if (wallet != null) require(wallet.allowsFile(name))
                    if (shopping != null) require(shopping.accepts(name))
                    if (wallet != null || shopping != null || inventoryObject(name, journal, aliases)) {
                        require(!collection)
                        names += name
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
