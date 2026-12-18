package dev.mishakov.pockethub.sync.transport

import dev.mishakov.pockethub.BuildConfig
import dev.mishakov.pockethub.sync.SyncConfig
import dev.mishakov.pockethub.sync.SyncProvider
import okhttp3.Credentials
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** Synthetic fixture only. Android TLS validation still applies to this exact emulator origin. */
internal class SyncLabEndpoint(windowsLoopback: Boolean) {
    val rootAddress = if (windowsLoopback) "https://127.0.0.1:8443/sync-lab/" else "https://10.0.2.2:8443/sync-lab/"
    private val USER = "sync-lab"
    private val PASSWORD = "synthetic-fixture-only"
    private val root = rootAddress.toHttpUrl()

    fun requireConfig(config: SyncConfig) {
        require(config.provider == SyncProvider.WEBDAV && config.folder == rootAddress &&
            config.username == USER && config.password == PASSWORD) { "Use the isolated Sync Lab fixture" }
    }

    private fun requireUrl(url: HttpUrl) {
        require(url.isHttps && url.host == root.host && url.port == root.port &&
            url.username.isEmpty() && url.password.isEmpty() && url.query == null && url.fragment == null &&
            url.pathSegments.firstOrNull() == "sync-lab" &&
            url.encodedPath.startsWith("/sync-lab/")) { "Sync Lab endpoint is not allowed" }
        require(url.pathSegments.none { it == "." || it == ".." || '/' in it || '\\' in it || '%' in it })
    }

    fun requireRequest(url: HttpUrl, authorization: String?, headers: Map<String, String>) {
        requireUrl(url)
        require(authorization == null || authorization == Credentials.basic(USER, PASSWORD))
        headers.forEach { (name, value) ->
            when {
                name.equals("Destination", ignoreCase = true) -> requireUrl(requireNotNull(value.toHttpUrlOrNull()))
                name.equals("Authorization", ignoreCase = true) ||
                    name.equals("Proxy-Authorization", ignoreCase = true) ||
                    name.equals("Cookie", ignoreCase = true) ||
                    name.equals("Host", ignoreCase = true) -> error("Sync Lab credentials are not allowed")
            }
        }
    }
}

internal object SyncLabPolicy {
    private val endpoint = SyncLabEndpoint(BuildConfig.SYNC_LAB && BuildConfig.SYNC_LAB_WINDOWS_LOOPBACK)
    val ROOT: String get() = endpoint.rootAddress

    fun requireConfig(config: SyncConfig) = endpoint.requireConfig(config)

    fun requireRequest(url: HttpUrl, authorization: String?, headers: Map<String, String>) =
        endpoint.requireRequest(url, authorization, headers)
}
