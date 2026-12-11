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

    /** Label for the current work round; the sport screen also labels unnamed rounds. */
    fun currentLabel(showUnnamed: Boolean = false): String? {
        val config = (config as? TimerConfig.Tabata)?.values ?: return null
        return if (phase == TimerPhase.WORK) config.labelFor(round, showUnnamed) else null
    }

    /** Next exercise: shown during prepare and rest phases. */
    fun nextLabel(showUnnamed: Boolean = false): String? {
        val config = (config as? TimerConfig.Tabata)?.values ?: return null
        return when (phase) {
            TimerPhase.PREPARE, TimerPhase.CYCLE_REST -> config.labelFor(1, showUnnamed)
            TimerPhase.REST -> config.labelFor(round + 1, showUnnamed)
            else -> null
        }
    }

    /** The next position while working, without skipping unnamed rounds. */
    fun followingWorkLabel(showUnnamed: Boolean = false): String? {
        val config = (config as? TimerConfig.Tabata)?.values ?: return null
        if (phase != TimerPhase.WORK) return null
        return when {
            round < config.rounds -> config.labelFor(round + 1, showUnnamed)
            cycle < config.cycles -> config.labelFor(1, showUnnamed)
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

private fun TabataConfig.labelFor(round: Int, showUnnamed: Boolean): String? =
    nameForWorkRound(round) ?: if (showUnnamed) "Упражнение $round" else null
