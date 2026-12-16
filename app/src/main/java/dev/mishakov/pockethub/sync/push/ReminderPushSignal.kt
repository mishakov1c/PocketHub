package dev.mishakov.pockethub.sync.push

import java.security.MessageDigest
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** Wire authentication, independent of transport and registration. */
internal object ReminderPushSignal {
    const val MAX_SKEW_SECONDS = 120L
    private val syntax = Regex("ph-sync-v1\\n([1-9][0-9]{0,11})\\n([0-9a-f]{32})\\n([0-9a-f]{64})")
    private val keySyntax = Regex("[0-9a-f]{64}")

    data class Valid(val nonce: String, val expiresAtSecond: Long)

    fun parsePairKey(value: String): ByteArray? =
        if (value.length == 64 && keySyntax.matches(value)) hex(value) else null

    fun verify(bytes: ByteArray, key: ByteArray, now: Long): Valid? {
        if (key.size != 32 || bytes.size !in 110..121 ||
            bytes.any { it.toInt() !in 0..127 } || now !in 1..999_999_999_999L) return null
        val message = bytes.toString(Charsets.US_ASCII)
        val match = syntax.matchEntire(message) ?: return null
        val (time, nonce, tag) = match.destructured
        val timestamp = time.toLong()
        if (timestamp < now - MAX_SKEW_SECONDS || timestamp > now + MAX_SKEW_SECONDS) return null
        val body = message.substringBeforeLast('\n').toByteArray(Charsets.US_ASCII)
        val mac = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(key, "HmacSHA256")) }
        if (!MessageDigest.isEqual(mac.doFinal(body), hex(tag))) return null
        return Valid(nonce, timestamp + MAX_SKEW_SECONDS)
    }

    private fun hex(text: String): ByteArray =
        ByteArray(text.length / 2) { i -> text.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
}
