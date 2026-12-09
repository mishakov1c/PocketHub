package dev.mishakov.pockethub.model.timers

/**
 * Immutable timer state. The session is the single source of truth for the
 * service, the notification and the UI; configuration is frozen at start.
 *
 * Time model: a RUNNING phase has an absolute monotonic deadline computed from
 * [phaseStartedElapsedMs] + [phaseDurationMs]. Phases chain their deadlines from
 * the previous deadline, so late ticks never accumulate drift (AppShelf model).
 */
data class TimerSession(
    val id: String,
    val kind: TimerKind,
    val status: TimerStatus,
    val phase: TimerPhase,
    val phaseStartedElapsedMs: Long,
    val phaseDurationMs: Long,
    val remainingAtPauseMs: Long,
    val round: Int,
    val cycle: Int,
    val completedWorkPhases: Int,
    val config: TimerConfig,
    val startedWallMs: Long,
    val startedElapsedMs: Long
) {
    val phaseEndsAtElapsedMs: Long get() = phaseStartedElapsedMs + phaseDurationMs
    val isActive: Boolean get() = status == TimerStatus.RUNNING || status == TimerStatus.PAUSED
    val isRunning: Boolean get() = status == TimerStatus.RUNNING

    fun remainingMs(nowElapsedMs: Long): Long = when (status) {
        TimerStatus.RUNNING -> (phaseEndsAtElapsedMs - nowElapsedMs).coerceAtLeast(0L)
        TimerStatus.PAUSED -> remainingAtPauseMs.coerceAtLeast(0L)
        TimerStatus.FINISHED -> 0L
    }

    fun progress(nowElapsedMs: Long): Float {
        if (phaseDurationMs <= 0L) return 0f
        return (1f - remainingMs(nowElapsedMs).toFloat() / phaseDurationMs.toFloat()).coerceIn(0f, 1f)
    }

    fun atTime(nowElapsedMs: Long): TimerSession =
        if (isRunning && nowElapsedMs >= phaseEndsAtElapsedMs) {
            TimerEngine.advance(this, nowElapsedMs, startedWallMs).session
        } else {
            this
        }

    /** Named exercise for the current work round, if the preset defines names. */
    fun currentLabel(): String? {
        val config = (config as? TimerConfig.Tabata)?.values ?: return null
        return if (phase == TimerPhase.WORK) config.nameForWorkRound(round) else null
    }

    /** Next named exercise: shown during prepare and rest phases. */
    fun nextLabel(): String? {
        val config = (config as? TimerConfig.Tabata)?.values ?: return null
        return when (phase) {
            TimerPhase.PREPARE -> config.nameForWorkRound(1)
            TimerPhase.REST -> config.nameForWorkRound(round + 1)
            TimerPhase.CYCLE_REST -> config.nameForWorkRound(1)
            else -> null
        }
    }

    /** The next position while working, without skipping unnamed rounds. */
    fun followingWorkLabel(): String? {
        val config = (config as? TimerConfig.Tabata)?.values ?: return null
        if (phase != TimerPhase.WORK) return null
        return when {
            round < config.rounds -> config.nameForWorkRound(round + 1)
            cycle < config.cycles -> config.nameForWorkRound(1)
            else -> null
        }
    }

    fun phaseTitle(): String = when (phase) {
        TimerPhase.PREPARE -> "Подготовка"
        TimerPhase.WORK -> "Работа"
        TimerPhase.REST -> if (kind == TimerKind.POMODORO) "Короткий перерыв" else "Отдых"
        TimerPhase.LONG_REST -> "Длинный перерыв"
        TimerPhase.CYCLE_REST -> "Отдых между циклами"
        TimerPhase.FINISHED -> "Готово"
    }
}
