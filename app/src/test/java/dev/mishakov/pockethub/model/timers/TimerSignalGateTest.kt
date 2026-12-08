package dev.mishakov.pockethub.model.timers

import dev.mishakov.pockethub.data.timer.SignalPlaybackStore
import dev.mishakov.pockethub.data.timer.TimerSignalGate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TimerSignalGateTest {
    private class FakeStore : SignalPlaybackStore {
        val values = mutableMapOf<String, Long>()
        override fun read(key: String): Long? = values[key]
        override fun write(key: String, value: Long) {
            values[key] = value
        }
        override fun remove(key: String) {
            values.remove(key)
        }
        override fun keys(): Set<String> = values.keys.toSet()
    }

    @Test
    fun theSameBoundaryPlaysOnlyOnce() {
        var now = 100_000L
        val gate = TimerSignalGate(FakeStore(), wallClock = { now })
        val key = TimerSignalGate.key("session", 50_000L)
        assertTrue(gate.claim(key))
        assertFalse(gate.claim(key))
        now += 59_000L
        assertFalse(gate.claim(key))
        now += 2_000L
        assertTrue(gate.claim(key))
    }

    @Test
    fun differentBoundariesAndWarningsAreIndependent() {
        val gate = TimerSignalGate(FakeStore(), wallClock = { 100_000L })
        assertTrue(gate.claim(TimerSignalGate.key("a", 10L)))
        assertTrue(gate.claim(TimerSignalGate.key("a", 20L)))
        assertTrue(gate.claim(TimerSignalGate.key("a", 20L, "warn-0")))
        assertFalse(gate.claim(TimerSignalGate.key("a", 20L)))
    }

    @Test
    fun oldRecordsArePruned() {
        val store = FakeStore()
        store.values["played:old:1:transition"] = 1L
        val gate = TimerSignalGate(store, wallClock = { 10_000_000L })
        assertTrue(gate.claim(TimerSignalGate.key("new", 5L)))
        assertEquals(setOf(TimerSignalGate.key("new", 5L)), store.keys())
    }

    @Test
    fun resetClearsOnlyPlaybackRecords() {
        val store = FakeStore()
        store.values["played:a:1:transition"] = 1L
        store.values["unrelated"] = 2L
        TimerSignalGate(store).reset()
        assertEquals(setOf("unrelated"), store.keys())
    }
}
