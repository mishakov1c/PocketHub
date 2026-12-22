package dev.mishakov.pockethub.workout

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import javax.crypto.KeyGenerator
import javax.crypto.Mac
import javax.crypto.SecretKey

/**
 * A restored Room clock alone must never re-enable a diary after a different account was entered.
 * Independent Android Keystore key; no saved token, plaintext digest, provider write or network ID.
 * Missing key -> a different local epoch. Unavailable key -> fail closed, never use a weaker fallback.
 */
internal object WorkoutConsent {
    private const val ALIAS = "pockethub-workout-consent-v1"
    private const val PROVIDER = "AndroidKeyStore"

    @Synchronized
    private fun key(): SecretKey {
        val store = KeyStore.getInstance(PROVIDER).apply { load(null) }
        val current = store.getKey(ALIAS, null)
        if (current != null) return current as SecretKey
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_HMAC_SHA256, PROVIDER)
        generator.init(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_SIGN).build())
        return generator.generateKey()
    }

    fun epoch(device: String, credential: String): String = localConsentTag(key(), device, credential)
}

internal fun localConsentTag(key: SecretKey, device: String, credential: String): String {
    require(device.isNotEmpty() && credential.isNotEmpty())
    val mac = Mac.getInstance("HmacSHA256")
    mac.init(key)
    mac.update(("workout-v1:" + device.length + ":" + device + ":").encodeToByteArray())
    val input = credential.encodeToByteArray(throwOnInvalidSequence = true)
    return try {
        mac.doFinal(input).joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
    } finally {
        input.fill(0)
    }
}
