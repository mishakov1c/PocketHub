package dev.mishakov.pockethub.sync.push

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import android.util.Base64
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import org.json.JSONObject

/** No-backup private state; AndroidKeyStore protects the pairing capabilities at rest. */
internal object ReminderPushState {
    private const val ALIAS = "pockethub-reminder-wake-v1"
    private const val MAX_FILE_BYTES = 8192
    private const val IV = 12
    private const val B64 = Base64.NO_WRAP or Base64.URL_SAFE or Base64.NO_PADDING
    private fun file(context: Context) = AtomicFile(File(context.noBackupFilesDir, "reminder-wake-v1.bin"))

    @Synchronized fun update(context: Context, change: (JSONObject?) -> JSONObject?): Boolean {
        val file = file(context)
        return try {
            val old = read(context)
            val next = change(old) ?: return false
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key(create = true))
            val bytes = cipher.iv + cipher.doFinal(next.toString().toByteArray(Charsets.UTF_8))
            if (cipher.iv.size != IV || bytes.size > MAX_FILE_BYTES) return false
            val out = file.startWrite()
            try {
                out.write(bytes)
                file.finishWrite(out)
            } catch (error: Exception) {
                file.failWrite(out)
                throw error
            }
            true
        } catch (_: Exception) { false }
    }

    @Synchronized fun read(context: Context): JSONObject? = try {
        val file = file(context)
        val bytes = file.openRead().use { input ->
            val buffer = ByteArray(MAX_FILE_BYTES + 1)
            var size = 0
            while (size < buffer.size) {
                val count = input.read(buffer, size, buffer.size - size)
                if (count < 0) break
                size += count
            }
            buffer.copyOf(size)
        }
        if (bytes.size !in (IV + 17)..MAX_FILE_BYTES) null else {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key(create = false), GCMParameterSpec(128, bytes.copyOf(IV)))
            JSONObject(cipher.doFinal(bytes, IV, bytes.size - IV).toString(Charsets.UTF_8))
        }
    } catch (_: Exception) { null }

    @Synchronized fun revoke(context: Context) {
        // Invalidate the key before deleting; a restored old ciphertext is unusable.
        runCatching { keyStore().deleteEntry(ALIAS) }
        file(context).delete()
    }

    private fun keyStore() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    private fun key(create: Boolean): SecretKey {
        val existing = keyStore().getKey(ALIAS, null) as? SecretKey
        if (existing != null) return existing
        check(create)
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setKeySize(256)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build())
        }.generateKey()
    }

    fun url64(value: String, expected: Int): Boolean =
        value.length in 1..96 && runCatching {
            val bytes = Base64.decode(value, B64)
            bytes.size == expected && Base64.encodeToString(bytes, B64) == value
        }.getOrDefault(false)
}
