package dev.mishakov.pockethub.workout

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.json.JSONObject
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

// Exercise the same Android JSONObject parser used by the journal store.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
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

    @Test fun sharedWindowsAndAndroidFixtureMatches() {
        val body = checkNotNull(javaClass.getResourceAsStream("/workout-statistics-v1.json"))
            .bufferedReader(Charsets.UTF_8).use { it.readText() }
        val fixture = JSONObject(body)
        val anchor = LocalDate.parse(fixture.getString("anchor"))
        val journal = fixture.getJSONObject("journal").getJSONArray("workouts")
        val all = List(journal.length()) { journal.getJSONObject(it).workoutRecord() }
        val expected = fixture.getJSONObject("expected")
        val records = expected.getJSONObject("records")
        val key = "движение a"
        val week = exerciseStatPoints(WorkoutStatPeriod.WEEK.filter(all, anchor), key)
        val reference = expected.getJSONArray("weekPoints")
        assertEquals(reference.length(), week.size)
        week.forEachIndexed { index, point ->
            val row = reference.getJSONArray(index)
            assertEquals(row.getInt(0), point.sessionId.toString().takeLast(3).toInt())
            assertEquals(row.getInt(1), point.reps)
            assertEquals(row.getInt(2), point.maxSet)
            assertEquals(if (row.isNull(3)) null else row.getInt(3), point.maxWeight)
        }
        val points = exerciseStatPoints(all, key)
        mapOf("session" to WorkoutStatMetric.SESSION, "set" to WorkoutStatMetric.SET,
            "weight" to WorkoutStatMetric.WEIGHT).forEach { (name, metric) ->
            val record = records.getJSONObject(name)
            val dates = record.getJSONArray("dates")
            assertEquals(ExerciseRecord(record.getInt("value"),
                List(dates.length()) { LocalDate.parse(dates.getString(it)) }), exerciseStatRecord(points, metric))
        }
    }
}
