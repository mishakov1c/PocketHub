package dev.mishakov.pockethub.data

import dev.mishakov.pockethub.model.SnoozeIntervals
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class SnoozeIntervalStoreTest {
    private lateinit var store: SnoozeIntervalStore

    @Before fun setUp() {
        store = SnoozeIntervalStore.get(RuntimeEnvironment.getApplication())
        store.restoreDefaults()
    }

    @After fun tearDown() {
        store.restoreDefaults()
    }

    @Test fun defaultsLoadWhenNoValueWasSaved() {
        assertEquals(SnoozeIntervals.DEFAULTS, store.intervals())
    }

    @Test fun addRemoveAndRestoreChangeOnlyTheLocalList() {
        assertTrue(store.add(25))
        assertEquals(listOf(5, 10, 15, 25, 30, 60), store.intervals())
        assertFalse(store.add(25))
        assertFalse(store.add(0))
        assertFalse(store.add(1441))
        assertTrue(store.remove(10))
        assertEquals(listOf(5, 15, 25, 30, 60), store.intervals())
        assertTrue(store.restoreDefaults())
        assertEquals(SnoozeIntervals.DEFAULTS, store.intervals())
    }

    @Test fun theLastIntervalCannotBeRemoved() {
        assertTrue(store.save(listOf(15)))
        assertEquals(listOf(15), store.intervals())
        assertFalse(store.remove(15))
        assertEquals(listOf(15), store.intervals())
    }
}
