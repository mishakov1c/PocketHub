package dev.mishakov.pockethub.workout

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkoutInputTest {
    @Test fun noPlanOrCompletedSetsAreSeeded() {
        val blank = WorkoutDraft()
        assertEquals(listOf(WorkoutRow()), blank.rows)
        assertFalse(blank.valid)
        assertFalse(blank.copy(rows = emptyList()).valid)
        assertFalse(WorkoutRow(" ", listOf("1")).valid)
        assertFalse(WorkoutRow("A", emptyList()).valid)
        assertFalse(WorkoutRow("A", listOf("1", "")).valid)
        assertTrue(WorkoutRow("A", listOf("1", "9999")).valid)
        assertFalse(WorkoutRow("A", List(MAX_WORKOUT_SETS + 1) { "1" }).valid)
        assertFalse(WorkoutRow("x".repeat(MAX_EXERCISE_NAME + 1), listOf("1")).valid)
        assertFalse(WorkoutRow("Name\nLine", listOf("1")).valid)
    }

    @Test fun repetitionsAreStrictlyPositiveIntegers() {
        for (invalid in listOf("", " ", "-3", "0", "00", "2,5", "1.0", "1e2", "7/4", "10000", "99999999999")) {
            assertNull(invalid, repCount(invalid))
        }
        assertEquals(19, repCount("19"))
    }

    @Test fun optionalLoadAcceptsEitherDecimalSeparatorAndNeverRounds() {
        assertTrue(WorkoutRow("A", listOf("4"), "").valid)
        assertEquals(1, loadGrams("0,001"))
        assertEquals(4250, loadGrams("4.25"))
        assertEquals(4250, loadGrams("4,250"))
        assertEquals(9_999_999, loadGrams("9999,999"))
        assertEquals("4,25", kgText(4250))
        assertEquals("", kgText(null))
        for (invalid in listOf("0", "-2", "1e3", "2,", "1,23.5", "1.0001", "10000", "NaN")) {
            assertFalse(invalid, WorkoutRow("A", listOf("3"), invalid).valid)
        }
    }
}
