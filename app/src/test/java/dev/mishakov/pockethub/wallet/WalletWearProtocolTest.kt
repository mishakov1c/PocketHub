package dev.mishakov.pockethub.wallet

import java.nio.ByteBuffer
import org.junit.Assert.*
import org.junit.Test

class WalletWearProtocolTest {
    private fun wire(value: Long): ByteArray = ByteBuffer.allocate(8).putLong(value).array()

    @Test fun receiptIsStrictBigEndian() {
        assertEquals(0L, WalletWearProtocol.revision(wire(0)))
        assertEquals(256L, WalletWearProtocol.revision(byteArrayOf(0, 0, 0, 0, 0, 0, 1, 0)))
        assertNull(WalletWearProtocol.revision(wire(-1)))
        assertNull(WalletWearProtocol.revision(byteArrayOf()))
        assertNull(WalletWearProtocol.revision(wire(1) + byteArrayOf(0)))
    }

    @Test fun successRequiresAcknowledgmentOfExactNonzeroRevision() {
        assertTrue(WalletWearProtocol.acknowledged(wire(17), 17))
        assertFalse(WalletWearProtocol.acknowledged(wire(0), 0))
        assertFalse(WalletWearProtocol.acknowledged(wire(18), 17))
        assertFalse(WalletWearProtocol.acknowledged(byteArrayOf(), 17))
    }
}
