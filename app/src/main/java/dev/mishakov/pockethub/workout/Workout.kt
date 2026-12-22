package dev.mishakov.pockethub.workout

import java.io.Serializable
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

internal const val MAX_WORKOUT_ROWS = 40
internal const val MAX_WORKOUT_SETS = 30
internal const val MAX_EXERCISE_NAME = 100
private val repeats = Regex("[0-9]{1,4}")
private val kilograms = Regex("[0-9]{1,4}([.,][0-9]{1,3})?")

internal data class WorkoutSet(val reps: Int, val weightGrams: Int?) {
    init {
        require(reps in 1..9999)
        require(weightGrams == null || weightGrams in 1..9_999_999)
    }
}

internal data class WorkoutEntry(val exerciseId: UUID, val nameAtTime: String, val sets: List<WorkoutSet>) {
    init {
        require(validExerciseName(nameAtTime) && sets.isNotEmpty())
    }
}

internal data class Workout(
    val id: UUID,
    val localDate: LocalDate,
    val updatedAtUtc: Instant,
    val entries: List<WorkoutEntry>,
    val sourceHash: String? = null,
    val restSeconds: Int? = null
) {
    init { require(entries.isNotEmpty()) }

    /** Explicit copy only: never carry across the date, workout ID, repetitions or load. */
    fun emptyRows() = entries.map { entry ->
        WorkoutRow(name = entry.nameAtTime, copiedExerciseId = entry.exerciseId,
            standard = StandardExercise.entries.firstOrNull { it.id == entry.exerciseId.toString() })
    }

    fun repeatRows() = emptyRows().mapIndexed { index, row ->
        val sets = entries[index].sets
        row.copy(repetitions = sets.map { it.reps.toString() }, weightsBySet = sets.map { kgText(it.weightGrams) },
            setOrigins = List(sets.size) { null })
    }

    fun edit(): WorkoutDraft {
        val rows = entries.mapIndexed { index, entry ->
            WorkoutRow(name = entry.nameAtTime, repetitions = entry.sets.map { it.reps.toString() },
                weightsBySet = entry.sets.map { kgText(it.weightGrams) }, originalIndex = index)
        }
        return WorkoutDraft(id, localDate, updatedAtUtc, rows, sourceHash)
    }
}

internal fun kgText(grams: Int?): String = grams?.let {
    BigDecimal.valueOf(it.toLong(), 3).stripTrailingZeros().toPlainString().replace('.', ',')
}.orEmpty()

internal fun validExerciseName(name: String): Boolean =
    name.isNotBlank() && name.length <= MAX_EXERCISE_NAME && name.none { it.isISOControl() }

internal fun repCount(raw: String): Int? =
    raw.takeIf(repeats::matches)?.toIntOrNull()?.takeIf { it > 0 }

internal fun loadGrams(raw: String): Int? =
    raw.takeIf(kilograms::matches)?.replace(',', '.')?.toBigDecimal()?.movePointRight(3)?.intValueExact()
        ?.takeIf { it > 0 }

// Only these small, bounded draft fields enter Android's saved UI state.
internal data class WorkoutRow(
    val name: String = "",
    val repetitions: List<String> = listOf(""),
    val weight: String = "",
    val originalIndex: Int? = null,
    val weightsBySet: List<String> = List(repetitions.size) { weight },
    val setOrigins: List<Int?> = repetitions.indices.map { if (originalIndex == null) null else it },
    val standard: StandardExercise? = null,
    val copiedExerciseId: UUID? = null
) : Serializable {
    fun weightAt(index: Int) = weightsBySet.getOrNull(index) ?: weight

    fun appendSet(): WorkoutRow = copy(
        repetitions = repetitions + "",
        weightsBySet = repetitions.indices.map(::weightAt) + weightAt(repetitions.lastIndex),
        setOrigins = repetitions.indices.map { setOrigins.getOrNull(it) } + listOf(null)
    )

    fun removeSet(position: Int): WorkoutRow {
        require(position in repetitions.indices)
        val retained = repetitions.indices.filter { it != position }
        return copy(
            repetitions = retained.map(repetitions::get).ifEmpty { listOf("") },
            weightsBySet = retained.map(::weightAt).ifEmpty { listOf("") },
            setOrigins = retained.map { setOrigins.getOrNull(it) }.ifEmpty { listOf(null) }
        )
    }

    val valid: Boolean get() = validExerciseName(name) &&
        repetitions.size in 1..MAX_WORKOUT_SETS && repetitions.all { repCount(it) != null } &&
        repetitions.indices.all { weightAt(it).let { raw -> raw.isBlank() || loadGrams(raw) != null } }
}

internal data class WorkoutDraft(
    val id: UUID = UUID.randomUUID(),
    val localDate: LocalDate = LocalDate.now(),
    val originalStamp: Instant? = null,
    val rows: List<WorkoutRow> = listOf(WorkoutRow()),
    val sourceHash: String? = null
) : Serializable {
    val valid: Boolean get() = rows.size in 1..MAX_WORKOUT_ROWS && rows.all { it.valid }
}

/** Exact-ID, per-session points for the diary statistics; null means no extra load. */
internal data class ExerciseLoadPoint(
    val sessionId: UUID, val date: LocalDate, val maxWeightGrams: Int?, val volumeGrams: Long
)

internal data class ExerciseLoadHistory(val points: List<ExerciseLoadPoint>) {
    val recordGrams = points.mapNotNull { it.maxWeightGrams }.maxOrNull()
    val recordDates = points.filter { recordGrams != null && it.maxWeightGrams == recordGrams }
        .map { it.date }.distinct()
    val volumeGrams = points.sumOf { it.volumeGrams }
}

// One point per workout, even when an older editor split an exercise into several rows.
internal fun exerciseLoadHistory(workouts: List<Workout>, exerciseId: UUID): ExerciseLoadHistory =
    ExerciseLoadHistory(workouts.sortedWith(compareBy({ it.localDate }, { it.id.toString() })).mapNotNull { workout ->
        val sets = workout.entries.filter { it.exerciseId == exerciseId }.flatMap { it.sets }
        if (sets.isEmpty()) null else ExerciseLoadPoint(
            workout.id, workout.localDate, sets.mapNotNull { it.weightGrams }.maxOrNull(),
            sets.sumOf { (it.weightGrams ?: 0).toLong() * it.reps }
        )
    })
