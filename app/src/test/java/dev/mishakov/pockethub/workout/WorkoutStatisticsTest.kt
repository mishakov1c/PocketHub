package dev.mishakov.pockethub.workout

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

class WorkoutStatisticsTest {
    private val today = LocalDate.parse("2026-12-15")
    private fun row(day: Int, id: Long, vararg sets: WorkoutSet) =
        Workout(UUID(0, id), today.withDayOfMonth(day), Instant.EPOCH,
            listOf(WorkoutEntry(UUID(0, id), if (id % 2L == 0L) "Приседания  с гирей" else "приседания с гирей",
                sets.toList().ifEmpty { listOf(WorkoutSet(1, null)) })))

    @Test fun duplicateSessionsCountSeparatelyButStreakUsesDistinctDates() {
        val all = listOf(4, 7, 8, 9, 14, 15, 15).mapIndexed { i, d -> row(d, i.toLong()) }
        assertEquals(7, WorkoutStatPeriod.MONTH.filter(all, today).size)
        assertEquals(3, WorkoutStatPeriod.WEEK.filter(all, today).size)
        assertEquals(WorkoutStreaks(2, 3), workoutStreaks(all, today))
        assertEquals(WorkoutStreaks(2, 3), workoutStreaks(all, today.plusDays(1)))
        assertEquals(WorkoutStreaks(0, 3), workoutStreaks(all, today.plusDays(2)))
    }

    @Test fun allTimeRecordsKeepTiedDaysAndRecalculateAfterRemoval() {
        val a = row(4, 1, WorkoutSet(13, 8000), WorkoutSet(9, null))
        val b = row(14, 2, WorkoutSet(12, null), WorkoutSet(12, null), WorkoutSet(12, null))
        val c = row(15, 3, WorkoutSet(12, 6000), WorkoutSet(12, null), WorkoutSet(12, null))
        val key = "приседания с гирей"
        val points = exerciseStatPoints(listOf(c, a, b), key)
        assertEquals(listOf(22, 36, 36), points.map { it.reps })
        assertEquals(listOf(today.minusDays(1), today), exerciseStatRecord(points, WorkoutStatMetric.SESSION)?.dates)
        assertEquals(13, exerciseStatRecord(points, WorkoutStatMetric.SET)?.value)
        assertEquals(8000, exerciseStatRecord(points, WorkoutStatMetric.WEIGHT)?.value)
        assertEquals(6000, exerciseStatRecord(exerciseStatPoints(listOf(b, c), key), WorkoutStatMetric.WEIGHT)?.value)
        assertNull(exerciseStatRecord(exerciseStatPoints(listOf(b), key), WorkoutStatMetric.WEIGHT))
    }
}
