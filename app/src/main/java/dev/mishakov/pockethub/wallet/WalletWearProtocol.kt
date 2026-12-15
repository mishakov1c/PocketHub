package dev.mishakov.pockethub.wallet

import java.nio.ByteBuffer

internal object WalletWearProtocol {
    const val STATE = "/pockethub-wallet/v1/state"
    const val REPLACE = "/pockethub-wallet/v1/replace"
    const val TIMEOUT_MS = 12_000L

    fun revision(bytes: ByteArray): Long? =
        if (bytes.size == Long.SIZE_BYTES) ByteBuffer.wrap(bytes).long.takeIf { it >= 0 } else null

    fun acknowledged(bytes: ByteArray, sent: Long): Boolean = sent > 0 && revision(bytes) == sent
}
