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
                roundNames.all { it.isNotBlank() && it.length <= MAX_ROUND_NAME_LENGTH && it.none(Char::isISOControl) }))

    companion object {
        const val MAX_ROUND_NAMES = 64
        const val MAX_ROUND_NAME_LENGTH = 60
    }

    fun nameForWorkRound(round: Int): String? {
        val names = roundNames ?: return null
        if (names.isEmpty()) return null
        return names[((round - 1).coerceAtLeast(0)) % names.size]
    }

    fun nameForNextRound(round: Int): String? = nameForWorkRound(round + 1)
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
            "T;${c.prepareSeconds};${c.workSeconds};${c.restSeconds};${c.rounds};${c.cycles};${c.cycleRestSeconds};$names"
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
                "T" -> {
                    if (parts.size != 8) return null
                    val names = parts[7].takeIf { it.isNotEmpty() }?.let {
                        String(Base64.getDecoder().decode(it), Charsets.UTF_8)
                            .split('\n')
                            .filter(String::isNotEmpty)
                    }
                    val config = TabataConfig(
                        prepareSeconds = parts[1].toInt(),
                        workSeconds = parts[2].toInt(),
                        restSeconds = parts[3].toInt(),
                        rounds = parts[4].toInt(),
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
