package dev.mishakov.pockethub.workout

import java.time.DayOfWeek
import java.time.LocalDate
import java.time.temporal.TemporalAdjusters
import java.util.Locale
import java.util.UUID

internal enum class WorkoutStatPeriod {
    WEEK, MONTH, YEAR, ALL;
    fun filter(workouts: List<Workout>, today: LocalDate): List<Workout> {
        val start = when (this) {
            WEEK -> today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
            MONTH -> today.withDayOfMonth(1)
            YEAR -> today.withDayOfYear(1)
            ALL -> LocalDate.MIN
        }
        return workouts.filter { it.localDate in start..today }
    }
}

internal data class WorkoutStreaks(val current: Int, val maximum: Int)

internal fun workoutStreaks(workouts: List<Workout>, today: LocalDate): WorkoutStreaks {
    var previous: LocalDate? = null
    var run = 0
    var maximum = 0
    workouts.map { it.localDate }.filter { it <= today }.distinct().sorted().forEach { day ->
        run = if (previous?.toEpochDay()?.plus(1) == day.toEpochDay()) run + 1 else 1
        maximum = maxOf(maximum, run)
        previous = day
    }
    val latest = previous?.toEpochDay()
    return WorkoutStreaks(if (latest != null && today.toEpochDay() - latest <= 1) run else 0, maximum)
}

internal fun exerciseStatsKey(name: String): String = name
    .split(Regex("[\\s\\p{Z}]+")).filter { it.isNotEmpty() }.joinToString(" ").lowercase(Locale.ROOT)

internal data class ExerciseStatPoint(val sessionId: UUID, val date: LocalDate, val sets: List<WorkoutSet>) {
    val reps get() = sets.sumOf { it.reps }
    val maxSet get() = sets.maxOf { it.reps }
    val maxWeight get() = sets.mapNotNull { it.weightGrams }.maxOrNull()
}

internal enum class WorkoutStatMetric {
    SESSION, SET, WEIGHT;
    fun value(point: ExerciseStatPoint): Int? = when (this) {
        SESSION -> point.reps
        SET -> point.maxSet
        WEIGHT -> point.maxWeight
    }
}

internal data class ExerciseRecord(val value: Int, val dates: List<LocalDate>)

internal fun exerciseStatPoints(workouts: List<Workout>, key: String): List<ExerciseStatPoint> =
    workouts.sortedWith(compareBy({ it.localDate }, { it.id.toString() })).mapNotNull { workout ->
        val sets = workout.entries.filter { exerciseStatsKey(it.nameAtTime) == key }.flatMap { it.sets }
        sets.takeIf { it.isNotEmpty() }?.let { ExerciseStatPoint(workout.id, workout.localDate, it) }
    }

internal fun exerciseStatRecord(points: List<ExerciseStatPoint>, metric: WorkoutStatMetric): ExerciseRecord? {
    val maximum = points.mapNotNull(metric::value).maxOrNull() ?: return null
    return ExerciseRecord(maximum, points.filter { metric.value(it) == maximum }.map { it.date }.distinct().sorted())
}
