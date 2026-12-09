package dev.mishakov.pockethub.model.timers

import java.util.Base64

enum class TimerKind(val id: String) { POMODORO("pomodoro"), TABATA("tabata") }

enum class TimerPhase { PREPARE, WORK, REST, LONG_REST, CYCLE_REST, FINISHED }

enum class TimerStatus { RUNNING, PAUSED, FINISHED }

/** Pomodoro settings. Mirrors AppShelf (25/5/15) and adds a configurable long-break cadence. */
data class PomodoroConfig(
    val workMinutes: Int = 25,
    val shortBreakMinutes: Int = 5,
    val longBreakMinutes: Int = 15,
    val intervalsBeforeLongBreak: Int = 4
) {
    val isValid: Boolean
        get() = workMinutes in 1..240 && shortBreakMinutes in 1..120 &&
            longBreakMinutes in 1..120 && intervalsBeforeLongBreak in 1..12
}

/**
 * Tabata settings. Defaults and ranges follow AppShelf 2.34.0:
 * work/rest/cycleRest 1..3599 s, prepare 0..3599 s, rounds 1..64, cycles 1..32.
 * [roundNames] is optional: names repeat every cycle, no per-round durations.
 */
data class TabataConfig(
    val prepareSeconds: Int = 10,
    val workSeconds: Int = 20,
    val restSeconds: Int = 10,
    val rounds: Int = 8,
    val cycles: Int = 1,
    val cycleRestSeconds: Int = 60,
    val roundNames: List<String>? = null
) {
    val isValid: Boolean
        get() = prepareSeconds in 0..3599 && workSeconds in 1..3599 &&
            restSeconds in 1..3599 && rounds in 1..64 && cycles in 1..32 &&
            cycleRestSeconds in 1..3599 &&
            (roundNames == null || (roundNames.isNotEmpty() && roundNames.size <= MAX_ROUND_NAMES &&
                 roundNames.all { it.isEmpty() || isValidRoundName(it) }))

    companion object {
        const val MAX_ROUND_NAMES = 64
        const val MAX_ROUND_NAME_LENGTH = 60

        fun isValidRoundName(name: String): Boolean =
            name.isNotBlank() && name.length <= MAX_ROUND_NAME_LENGTH && name.none(Char::isISOControl)
    }

    fun nameForWorkRound(round: Int): String? =
        if (round in 1..rounds) roundNames?.getOrNull(round - 1)?.takeIf(String::isNotBlank) else null

    fun namesLostByReducingRounds(newCount: Int): Int =
        if (newCount < rounds) roundNames.orEmpty().drop(newCount).count(String::isNotBlank) else 0

    fun withRoundCount(newCount: Int): TabataConfig = copy(
        rounds = newCount,
        roundNames = if (newCount < rounds) roundNames?.take(newCount).withoutTrailingEmptyRounds() else roundNames
    )
}

internal fun List<String>?.withoutTrailingEmptyRounds(): List<String>? =
    this?.dropLastWhile(String::isEmpty)?.ifEmpty { null }

internal fun List<String>.repeatExerciseSequence(): List<String> {
    val sequence = filter(String::isNotBlank)
    if (sequence.isEmpty() || sequence.size == size) return this
    var next = 0
    return map { name -> if (name.isBlank()) sequence[next++ % sequence.size] else name }
}

sealed interface TimerConfig {
    val kind: TimerKind

    data class Pomodoro(val values: PomodoroConfig) : TimerConfig {
        override val kind: TimerKind get() = TimerKind.POMODORO
    }

    data class Tabata(val values: TabataConfig) : TimerConfig {
        override val kind: TimerKind get() = TimerKind.TABATA
    }

    companion object {
        fun standardTabata() = Tabata(TabataConfig())
        fun standardPomodoro() = Pomodoro(PomodoroConfig())
    }
}

/**
 * Compact, dependency-free codec used for the session snapshot and for passing a
 * frozen configuration to the service. Pure JVM so it is unit-testable.
 */
object TimerConfigCodec {
    fun encode(config: TimerConfig): String = when (config) {
        is TimerConfig.Pomodoro -> {
            val c = config.values
            "P;${c.workMinutes};${c.shortBreakMinutes};${c.longBreakMinutes};${c.intervalsBeforeLongBreak}"
        }
        is TimerConfig.Tabata -> {
            val c = config.values
            val names = c.roundNames?.joinToString("\n").let {
                if (it == null) "" else Base64.getEncoder().encodeToString(it.toByteArray(Charsets.UTF_8))
            }
            val type = if (c.roundNames == null) "T" else "TS"
            "$type;${c.prepareSeconds};${c.workSeconds};${c.restSeconds};${c.rounds};${c.cycles};${c.cycleRestSeconds};$names"
        }
    }

    fun decode(encoded: String): TimerConfig? {
        val parts = encoded.split(';')
        return try {
            when (parts.firstOrNull()) {
                "P" -> {
                    if (parts.size != 5) return null
                    val config = PomodoroConfig(
                        workMinutes = parts[1].toInt(),
                        shortBreakMinutes = parts[2].toInt(),
                        longBreakMinutes = parts[3].toInt(),
                        intervalsBeforeLongBreak = parts[4].toInt()
                    )
                    if (!config.isValid) null else TimerConfig.Pomodoro(config)
                }
                "T", "TS" -> {
                    if (parts.size != 8) return null
                    val rounds = parts[4].toInt()
                    if (rounds !in 1..TabataConfig.MAX_ROUND_NAMES) return null
                    val names = parts[7].takeIf { it.isNotEmpty() || parts[0] == "TS" }?.let {
                        val entries = String(Base64.getDecoder().decode(it), Charsets.UTF_8).split('\n')
                        if (parts[0] == "T") {
                            // The old decoder skipped empty lines and the old timer cycled short lists.
                            // Keep longer lists intact, including entries beyond the configured rounds.
                            val legacy = entries.filter(String::isNotEmpty)
                            if (legacy.isEmpty()) return null
                            List(maxOf(rounds, legacy.size)) { index -> legacy[index % legacy.size] }
                        } else {
                            entries
                        }
                    }
                    val config = TabataConfig(
                        prepareSeconds = parts[1].toInt(),
                        workSeconds = parts[2].toInt(),
                        restSeconds = parts[3].toInt(),
                        rounds = rounds,
                        cycles = parts[5].toInt(),
                        cycleRestSeconds = parts[6].toInt(),
                        roundNames = names
                    )
                    if (!config.isValid) null else TimerConfig.Tabata(config)
                }
                else -> null
            }
        } catch (_: Exception) {
            null
        }
    }
}
