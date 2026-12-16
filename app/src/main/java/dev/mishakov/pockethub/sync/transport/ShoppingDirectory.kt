package dev.mishakov.pockethub.sync.transport

import dev.mishakov.pockethub.sync.SyncConfig
import dev.mishakov.pockethub.sync.SyncProvider
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl

internal class ShoppingObjectPolicy(val limit: Int, val accepts: (String) -> Boolean)

internal class ShoppingCreateOnlyUnverified : IllegalStateException()

/** This endpoint is only constructed after the Shopping module is enabled and a user opens its cloud settings. */
internal class ShoppingDirectory(
    config: SyncConfig, http: SyncHttp, private val spaceId: String,
    namespace: String, private val probeName: String, private val probeContent: String,
    private val probeAttempt: String, private val isObject: (String) -> Boolean,
    limit: Int, private val isCurrent: suspend () -> Boolean
) {
    init {
        require(namespace.matches(Regex("shopping-v[1-9][0-9]*")))
        require(probeName.matches(Regex("[a-z0-9-]+[.]dat")) && !isObject(probeName))
        require(probeContent != probeAttempt && limit in 1..10000)
    }

    private suspend fun guard() {
        currentCoroutineContext().ensureActive()
        check(isCurrent())
    }

    private val guarded = object : SyncHttp {
        override suspend fun request(
            method: String, url: HttpUrl, authorization: String?, headers: Map<String, String>,
            body: String?, contentType: String
        ): SyncHttpResponse {
            guard()
            val result = http.request(method, url, authorization, headers, body, contentType)
            guard()
            return result
        }
    }

    private val policy = ShoppingObjectPolicy(limit + 1) { it == probeName || isObject(it) }
    private val root: WalletConditionalDirectory
    private val directory: WalletConditionalDirectory
    init {
        if (config.provider == SyncProvider.YANDEX) {
            root = YandexDiskObjectStore(config.folder, config.password, guarded)
            directory = YandexDiskObjectStore(config.folder + "/" + namespace, config.password, guarded, shopping = policy)
        } else {
            val rootUrl = config.provider.folderUrl(config.folder).toHttpUrl()
            root = WebDavObjectStore(rootUrl.toString(), config.username, config.password, guarded)
            directory = WebDavObjectStore(rootUrl.newBuilder().addPathSegment(namespace).addPathSegment("").build().toString(),
                config.username, config.password, guarded, shopping = policy)
        }
    }

    suspend fun identity() {
        guard()
        val marker = SyncSpaceIdentity.decode(root.read(SyncSpaceIdentity.OBJECT_NAME))
        check(marker.id == spaceId)
    }

    suspend fun list(): List<String>? {
        identity()
        val names = directory.listIfPresent() ?: return null
        if (probeName in names && directory.read(probeName) != probeContent) throw ShoppingCreateOnlyUnverified()
        val eventNames = names.filterNot { it == probeName }
        if (eventNames.isNotEmpty() && probeName !in names) throw ShoppingCreateOnlyUnverified()
        identity()
        return eventNames
    }

    suspend fun read(name: String): String {
        require(isObject(name))
        return directory.read(name)
    }

    suspend fun proveCreateOnly(createIfMissing: Boolean) {
        identity()
        if (directory.listIfPresent() == null) {
            check(createIfMissing)
            directory.createFolder()
        }
        val names = directory.listNames()
        if (probeName !in names) {
            if (!createIfMissing || names.isNotEmpty()) throw ShoppingCreateOnlyUnverified()
            directory.putNew(probeName, probeContent)
        }
        if (directory.read(probeName) != probeContent ||
            directory.putNew(probeName, probeAttempt) ||
            directory.read(probeName) != probeContent) throw ShoppingCreateOnlyUnverified()
        identity()
        proved = true
    }

    private var proved = false
    suspend fun upload(name: String, body: String) {
        require(isObject(name))
        check(proved)
        identity()
        directory.putNew(name, body)
        check(directory.read(name) == body)
        identity()
    }
}
