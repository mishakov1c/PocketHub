package dev.mishakov.pockethub.sync

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal enum class SyncProvider(val id: String, val title: String) {
    WEBDAV("webdav", "WebDAV"),
    MAIL("mail", "Облако Mail.ru"),
    NEXTCLOUD("nextcloud", "Nextcloud"),
    YANDEX("yandex", "Яндекс Диск");

    fun folderUrl(input: String): String {
        if (this != MAIL) return input
        require(input.isNotBlank() && !input.startsWith("https://", ignoreCase = true)) { "Укажите имя папки Mail.ru" }
        val segments = input.trim('/').split('/')
        require(segments.all { it.isNotBlank() && it != "." && it != ".." })
        return "https://webdav.cloud.mail.ru/" + segments.joinToString("/") {
            android.net.Uri.encode(it)
        } + "/"
    }

    companion object {
        fun fromId(id: String?): SyncProvider? = entries.firstOrNull { it.id == id }
    }
}

internal data class SyncConfig(
    val provider: SyncProvider,
    val folder: String,
    val username: String,
    val password: String
)

internal interface SyncConfigSource {
    fun load(): SyncConfig?
    fun save(config: SyncConfig)
    fun clear()

    // Opaque local binding generation, not a hash or copy of credentials.
    // Sources not used for durable delivery can omit this capability.
    fun credentialRevision(create: Boolean = false): String? = null
}

internal class AndroidSyncConfigSource(context: Context) : SyncConfigSource {
    private val prefs = context.applicationContext.getSharedPreferences(
        "reminder_sync", Context.MODE_PRIVATE
    )
    private val secret = SyncSecretStore()

    private companion object {
        val lock = Any()
        const val REVISION = "credential_revision"
    }

    override fun credentialRevision(create: Boolean): String? = synchronized(lock) {
        if (savedProvider() == null) return@synchronized null
        prefs.getString(REVISION, null) ?: if (!create) null else {
            java.util.UUID.randomUUID().toString().also {
                check(prefs.edit().putString(REVISION, it).commit()) { "Could not save sync binding" }
            }
        }
    }

    /** Display-only lookup; the settings index must not load or decrypt credentials. */
    fun savedProvider(): SyncProvider? = SyncProvider.fromId(prefs.getString("provider", null))

    override fun load(): SyncConfig? = synchronized(lock) {
        val provider = savedProvider() ?: return@synchronized null
        val folder = prefs.getString("folder", null)?.takeIf { it.isNotBlank() } ?: return@synchronized null
        val username = prefs.getString("username", null).orEmpty()
        val sealed = prefs.getString("password", null)?.takeIf { it.isNotBlank() } ?: return@synchronized null
        runCatching {
            SyncConfig(provider, folder, username, secret.open(sealed)).also(::checkLabConfig)
        }.getOrNull()
    }

    private fun checkLabConfig(config: SyncConfig) {
        if (dev.mishakov.pockethub.BuildConfig.SYNC_LAB)
            dev.mishakov.pockethub.sync.transport.SyncLabPolicy.requireConfig(config)
    }

    override fun clear() = synchronized(lock) {
        check(prefs.edit().clear().commit()) { "Credential cleanup failed" }
    }

    override fun save(config: SyncConfig) = synchronized(lock) {
        checkLabConfig(config)
        if (load() == config) return@synchronized
        check(prefs.edit()
            .putString("provider", config.provider.id)
            .putString("folder", config.folder)
            .putString("username", config.username)
            .putString("password", secret.seal(config.password))
            .putString(REVISION, java.util.UUID.randomUUID().toString())
            .commit()) { "Could not save sync binding" }
    }
}

/**
 * Credentials are encrypted with an AES/GCM key held by Android Keystore.
 * No password is written to preferences, backups, logs or crash reports.
 */
internal class SyncSecretStore {
    private companion object {
        const val Alias = "pockethub-reminder-sync-v1"
        const val Transformation = "AES/GCM/NoPadding"
        const val TagBits = 128
    }

    private fun key(): SecretKey {
        val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val existing = keyStore.getKey(Alias, null) as? SecretKey
        if (existing != null) return existing
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(
            KeyGenParameterSpec.Builder(
                Alias,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setRandomizedEncryptionRequired(true)
                .build()
        )
        return generator.generateKey()
    }

    fun seal(value: String): String {
        val cipher = Cipher.getInstance(Transformation)
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val encrypted = cipher.doFinal(value.toByteArray(Charsets.UTF_8))
        val combined = cipher.iv + encrypted
        return Base64.encodeToString(combined, Base64.NO_WRAP)
    }

    fun open(value: String): String {
        val combined = Base64.decode(value, Base64.NO_WRAP)
        require(combined.size > 12)
        val cipher = Cipher.getInstance(Transformation)
        cipher.init(
            Cipher.DECRYPT_MODE,
            key(),
            GCMParameterSpec(TagBits, combined, 0, 12)
        )
        return cipher.doFinal(combined, 12, combined.size - 12).toString(Charsets.UTF_8)
    }
}
