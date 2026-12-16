package dev.mishakov.pockethub.sync.push

import org.junit.Assert.*
import org.junit.Test

class ReminderPushSignalTest {
    private val now = 1800000000L
    private val nonce = "00112233445566778899aabbccddeeff"
    private val wire = "ph-sync-v1\n$now\n$nonce\ne9c8a9029eaa1ab3a145d034b96d3e0c1398d45542c9f8edcf1b50ce8c867bcb"
    private val key = requireNotNull(ReminderPushSignal.parsePairKey(
        "000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f"))

    @Test fun sharedSenderVectorAuthenticatesAndExpires() {
        assertEquals(ReminderPushSignal.Valid(nonce, now + 120), verify(wire, now))
        assertNotNull(verify(wire, now - 120))
        assertNotNull(verify(wire, now + 120))
        assertNull(verify(wire, now - 121))
        assertNull(verify(wire, now + 121))
    }

    @Test fun malformedOrTamperedInputIsRejected() {
        for (message in listOf(wire + "\n", wire.replace("\n", "\r\n"),
            wire.replace(nonce, "1" + nonce.drop(1)), wire.replace("$now", "0$now"),
            wire.replace(nonce, nonce.uppercase()), wire.replaceRange(0, 1, "р"),
            wire.replaceRange(wire.lastIndex, wire.length, "0"), "x".repeat(5000))) {
            assertNull(verify(message, now))
        }
        assertNull(ReminderPushSignal.verify(wire.toByteArray(), ByteArray(32), now))
        assertNull(ReminderPushSignal.parsePairKey("0".repeat(63)))
    }

    private fun verify(text: String, clock: Long) =
        ReminderPushSignal.verify(text.toByteArray(), key, clock)
}
