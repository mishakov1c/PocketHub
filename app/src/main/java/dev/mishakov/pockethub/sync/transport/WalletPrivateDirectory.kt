package dev.mishakov.pockethub.sync.transport

import dev.mishakov.pockethub.sync.SyncConfig
import dev.mishakov.pockethub.sync.SyncProvider
import dev.mishakov.pockethub.wallet.WalletAccountChanged
import dev.mishakov.pockethub.wallet.WalletArea
import dev.mishakov.pockethub.wallet.WalletConditionalWriteUnverified
import dev.mishakov.pockethub.wallet.WalletPin
import dev.mishakov.pockethub.wallet.WalletPrivateSpace
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.SecretKey
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl

internal const val CONDITION_PROBE = "wallet-create-check-v1.dat"
internal const val PROBE_CONTENT = "wallet-conditional-create-v1"
internal fun WalletArea.allowsFile(name: String) = accepts(name) || name == CONDITION_PROBE

/** A harmless fixed marker proves refusal to overwrite; never probe on a key or a real card. */
internal interface WalletConditionalDirectory : WorkoutDirectory {
    suspend fun putNew(name: String, content: String): Boolean
    suspend fun verifyCreateOnly() {
        if (CONDITION_PROBE !in listNames()) putNew(CONDITION_PROBE, PROBE_CONTENT)
        if (read(CONDITION_PROBE) != PROBE_CONTENT ||
            putNew(CONDITION_PROBE, PROBE_CONTENT) ||
            read(CONDITION_PROBE) != PROBE_CONTENT
        ) throw WalletConditionalWriteUnverified()
    }
}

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
 * The caller supplies a guarded connection; synthetic tests substitute HTTP responses.
 * No implicit request, account login, parent creation, DELETE, rename or overwrite.
 */
internal class WalletPrivateDirectory(
    config: SyncConfig, override val pin: WalletPin, http: SyncHttp,
    private val selected: suspend () -> WalletPin?
) : WalletPrivateSpace {
    private suspend fun requireCurrent() {
        currentCoroutineContext().ensureActive()
        if (selected() != pin) throw WalletAccountChanged()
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
    private fun directory(config: SyncConfig, area: WalletArea?): WalletConditionalDirectory {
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
        if (marker.id != pin.space.toString()) throw WalletAccountChanged()
    }
    private val verified = mutableSetOf<WalletArea>()
    override suspend fun names(area: WalletArea): List<String>? {
        val directory = children.getValue(area)
        val names = directory.listIfPresent() ?: return null
        val files = names.filterNot { it == CONDITION_PROBE }
        if (files.isNotEmpty()) require(CONDITION_PROBE in names)
        if (CONDITION_PROBE in names) require(directory.read(CONDITION_PROBE) == PROBE_CONTENT)
        return files
    }
    override suspend fun read(area: WalletArea, name: String): String {
        require(area.accepts(name))
        return children.getValue(area).read(name)
    }
    override suspend fun createFolder(area: WalletArea) {
        checkIdentity()
        children.getValue(area).createFolder()
    }
    override suspend fun verifyCreateOnly(area: WalletArea) {
        if (area in verified) return
        checkIdentity()
        children.getValue(area).verifyCreateOnly()
        checkIdentity()
        verified += area
    }
    override suspend fun createOnly(area: WalletArea, name: String, body: String) {
        require(area.accepts(name))
        verifyCreateOnly(area)
        checkIdentity()
        children.getValue(area).createIfAbsent(name, body)
    }
}
