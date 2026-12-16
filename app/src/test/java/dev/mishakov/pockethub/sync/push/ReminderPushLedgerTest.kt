package dev.mishakov.pockethub.sync.push

import org.junit.Assert.*
import org.junit.Test

class ReminderPushLedgerTest {
    @Test fun rejectsReplayAndBurstWhileAllowingAFreshNonceAfterInterval() {
        val a = ReminderPushSignal.Valid("a", 200L)
        val b = ReminderPushSignal.Valid("b", 230L)
        val used = requireNotNull(ReminderPushLedger().admit(a, 80L))
        assertNull(used.admit(b, 109L))
        assertNull(used.admit(a, 110L))
        val restored = ReminderPushLedger(used.notBeforeSecond, used.used.toMap())
        assertNull(restored.admit(a, 120L))
        assertNotNull(restored.admit(b, 110L))
        assertNull(restored.admit(b, 79L))
        assertNull(restored.admit(a, 201L))
    }

    @Test fun doesNotEvictAnUnexpiredNonceToAdmitAnotherSignal() {
        val active = (1..ReminderPushLedger.MAX_NONCES).associate { it.toString() to 200L }
        val full = ReminderPushLedger(0L, active)
        val newer = ReminderPushSignal.Valid("new", 400L)
        assertNull(full.admit(newer, 200L))
        assertEquals(mapOf("new" to 400L), full.admit(newer, 201L)?.used)
    }
}
