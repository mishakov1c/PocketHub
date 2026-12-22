package dev.mishakov.pockethub.wallet

import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject

/** Full replacement, never a delta. No Data Layer, paired device or network access here. */
internal class WalletFavoriteSnapshot private constructor(val revision: Long, private val body: ByteArray) {
    fun bytes() = body.copyOf()
    override fun toString() = "WalletFavoriteSnapshot([redacted])"

    companion object {
        const val VERSION = 1
        const val MAX_CARDS = 24
        const val MAX_BYTES = 64 * 1024

        fun create(cards: List<WalletCard>, locale: Locale, revision: Long): WalletFavoriteSnapshot {
            require(revision > 0)
            val chosen = cards.filter { it.favorite }
            require(chosen.size <= MAX_CARDS && chosen.map { it.id }.distinct().size == chosen.size)
            val array = JSONArray()
            chosen.walletOrder(locale).forEach { card ->
                require(validCardName(card.name))
                array.put(JSONObject().put("id", card.id.toString()).put("name", card.name)
                    .put("format", card.code.format.name).put("payload", card.code.payload))
            }
            val message = JSONObject().put("schemaVersion", VERSION).put("revision", revision).put("cards", array)
            val bytes = message.toString().encodeToByteArray(throwOnInvalidSequence = true)
            require(bytes.size <= MAX_BYTES) // Never silently truncate a replacement.
            return WalletFavoriteSnapshot(revision, bytes)
        }
    }
}
