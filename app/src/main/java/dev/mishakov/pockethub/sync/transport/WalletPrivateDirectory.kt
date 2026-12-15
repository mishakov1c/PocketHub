package dev.mishakov.pockethub.sync.transport

import dev.mishakov.pockethub.sync.SyncConfig
import dev.mishakov.pockethub.sync.SyncProvider
import dev.mishakov.pockethub.wallet.WalletArea
import dev.mishakov.pockethub.wallet.WalletPin
import dev.mishakov.pockethub.wallet.WalletPrivateSpace
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.SecretKey
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl

/** Local Keystore HMAC, not a portable hash of a password. Never goes on the wire. */
internal fun walletPin(space: UUID, device: String, config: SyncConfig, localKey: SecretKey): WalletPin {
    require(device.isNotBlank() && config.password.isNotEmpty())
    val mac = Mac.getInstance("HmacSHA256").apply { init(localKey) }
    for (part in listOf("wallet-consent/1", space.toString(), device, config.provider.id,
        config.folder, config.username, config.password)) {
        val bytes = part.encodeToByteArray(throwOnInvalidSequence = true)
        try {
            mac.update(bytes.size.toString().encodeToByteArray())
            mac.update(':'.code.toByte())
            mac.update(bytes)
        } finally { bytes.fill(0) }
    }
    return WalletPin(space, mac.doFinal().joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') })
}

/**
 * Experimental adapter. Transport is mandatory and injected by synthetic tests only.
 * No implicit request, account login, parent creation, DELETE, rename or overwrite.
 */
internal class WalletPrivateDirectory(
    config: SyncConfig, override val pin: WalletPin, http: SyncHttp,
    private val selected: suspend () -> WalletPin?
) : WalletPrivateSpace {
    private suspend fun requireCurrent() {
        currentCoroutineContext().ensureActive()
        require(selected() == pin)
    }

    // Check again between a Yandex API response and a signed upload, and on every page.
    private val guarded = object : SyncHttp {
        override suspend fun request(
            method: String, url: HttpUrl, authorization: String?, headers: Map<String, String>,
            body: String?, contentType: String
        ): SyncHttpResponse {
            requireCurrent()
            val response = http.request(method, url, authorization, headers, body, contentType)
            requireCurrent()
            return response
        }
    }
    private fun directory(config: SyncConfig, area: WalletArea?): WorkoutDirectory {
        if (config.provider == SyncProvider.YANDEX) {
            val folder = if (area == null) config.folder else config.folder + "/" + area.folder
            return YandexDiskObjectStore(folder, config.password, guarded, wallet = area)
        }
        val base = config.provider.folderUrl(config.folder).toHttpUrl()
        val path = if (area == null) base else base.newBuilder().addPathSegment(area.folder)
            .addPathSegment("").build()
        return WebDavObjectStore(path.toString(), config.username, config.password, guarded, wallet = area)
    }
    private val root = directory(config, null)
    private val children = WalletArea.entries.associateWith { directory(config, it) }

    override suspend fun checkIdentity() {
        val marker = SyncSpaceIdentity.decode(root.read(SyncSpaceIdentity.OBJECT_NAME))
        require(marker.id == pin.space.toString())
    }
    override suspend fun names(area: WalletArea) = children.getValue(area).listIfPresent()
    override suspend fun read(area: WalletArea, name: String) = children.getValue(area).read(name)
    override suspend fun createFolder(area: WalletArea) {
        checkIdentity()
        children.getValue(area).createFolder()
    }
    override suspend fun createOnly(area: WalletArea, name: String, body: String) {
        require(area.accepts(name))
        checkIdentity()
        children.getValue(area).createIfAbsent(name, body)
    }
}
