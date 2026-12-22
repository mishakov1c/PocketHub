package dev.mishakov.pockethub.sync

import org.junit.Assert.*
import org.junit.Test

class SyncRevisionTest {
    @Test fun nextExceedsLocalAndRemote() {
        assertEquals(SyncRevision(10, "a"), SyncRevision.next(3, 9, "a"))
        assertEquals(SyncRevision(10, "a"), SyncRevision.next(9, 3, "a"))
    }

    @Test fun orderingIsDeterministic() {
        assertTrue(SyncRevision(2, "a") > SyncRevision(1, "z"))
        assertTrue(SyncRevision(2, "b") > SyncRevision(2, "a"))
        assertEquals(0, SyncRevision(2, "a").compareTo(SyncRevision(2, "a")))
    }

    @Test(expected = IllegalArgumentException::class)
    fun overflowRejected() {
        SyncRevision.next(Long.MAX_VALUE, 0, "a")
    }

    @Test(expected = IllegalArgumentException::class)
    fun invalidDeviceRejected() {
        SyncRevision(1, "")
    }
}
