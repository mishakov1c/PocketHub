package dev.mishakov.pockethub.model.timers

import kotlin.math.abs

/**
 * Pure phase machine for both timers. No Android types, so every transition is
 * unit-testable. Deadlines chain from the previous deadline (AppShelf model):
 * a late tick or a Doze wake-up never shifts the schedule.
 */
object TimerEngine {
    data class Advancement(
        val session: TimerSession,
        /** Deadline of the last crossed boundary, or null when nothing changed. */
        val lastTransitionElapsedMs: Long?,
        val transitions: Int
    )

    fun start(
        id: String,
        config: TimerConfig,
        nowElapsedMs: Long,
        nowWallMs: Long
    ): TimerSession {
        val phase: TimerPhase
        val duration: Long
        when (config) {
            is TimerConfig.Pomodoro -> {
                phase = TimerPhase.WORK
                duration = minutes(config.values.workMinutes)
            }
            is TimerConfig.Tabata -> {
                if (config.values.prepareSeconds > 0) {
                    phase = TimerPhase.PREPARE
                    duration = config.values.prepareSeconds * 1000L
                } else {
                    phase = TimerPhase.WORK
                    duration = config.values.workSeconds * 1000L
                }
            }
        }
        return TimerSession(
            id = id,
            kind = config.kind,
            status = TimerStatus.RUNNING,
            phase = phase,
            phaseStartedElapsedMs = nowElapsedMs,
            phaseDurationMs = duration,
            remainingAtPauseMs = 0L,
            round = 1,
            cycle = 1,
            completedWorkPhases = 0,
            config = config,
            startedWallMs = nowWallMs,
            startedElapsedMs = nowElapsedMs
        )
    }

    /** Advances through every crossed boundary; a single call may skip many phases. */
    fun advance(session: TimerSession, nowElapsedMs: Long, nowWallMs: Long): Advancement {
        if (session.status != TimerStatus.RUNNING) {
            return Advancement(session, null, 0)
        }
        var current = session
        var lastTransition: Long? = null
        var transitions = 0
        while (current.status == TimerStatus.RUNNING && nowElapsedMs >= current.phaseEndsAtElapsedMs) {
            lastTransition = current.phaseEndsAtElapsedMs
            current = nextPhase(current)
            transitions++
            if (transitions > 10_000) break
        }
        return Advancement(current, lastTransition, transitions)
    }

    fun pause(session: TimerSession, nowElapsedMs: Long): TimerSession {
        if (session.status != TimerStatus.RUNNING) return session
        val advanced = advance(session, nowElapsedMs, session.startedWallMs).session
        if (advanced.status != TimerStatus.RUNNING) return advanced
        val remaining = advanced.remainingMs(nowElapsedMs).coerceAtLeast(1L)
        return advanced.copy(status = TimerStatus.PAUSED, remainingAtPauseMs = remaining)
    }

    fun resume(session: TimerSession, nowElapsedMs: Long): TimerSession {
        if (session.status != TimerStatus.PAUSED) return session
        val remaining = session.remainingAtPauseMs.coerceAtLeast(1L)
        val elapsedInPhase = (session.phaseDurationMs - remaining).coerceAtLeast(0L)
        return session.copy(
            status = TimerStatus.RUNNING,
            phaseStartedElapsedMs = nowElapsedMs - elapsedInPhase,
            remainingAtPauseMs = 0L
        )
    }

    /**
     * A stored session is only restorable while its monotonic anchor is valid.
     * elapsedRealtime() resets on reboot, so a large wall/monotonic drift means
     * the anchor must not be used and the session must not be resumed silently.
     */
    fun isAnchorValid(
        startedWallMs: Long,
        startedElapsedMs: Long,
        nowWallMs: Long,
        nowElapsedMs: Long,
        toleranceMs: Long = 120_000L
    ): Boolean {
        val wallPassed = nowWallMs - startedWallMs
        val monotonicPassed = nowElapsedMs - startedElapsedMs
        if (monotonicPassed < 0) return false
        return abs(wallPassed - monotonicPassed) <= toleranceMs
    }

    private fun nextPhase(session: TimerSession): TimerSession = when (session.kind) {
        TimerKind.POMODORO -> nextPomodoroPhase(session)
        TimerKind.TABATA -> nextTabataPhase(session)
    }

    private fun nextPomodoroPhase(session: TimerSession): TimerSession {
        val config = (session.config as TimerConfig.Pomodoro).values
        val end = session.phaseEndsAtElapsedMs
        return when (session.phase) {
            TimerPhase.WORK -> {
                val completed = session.completedWorkPhases + 1
                val longBreak = completed % config.intervalsBeforeLongBreak == 0
                session.copy(
                    phase = if (longBreak) TimerPhase.LONG_REST else TimerPhase.REST,
                    phaseStartedElapsedMs = end,
                    phaseDurationMs = minutes(if (longBreak) config.longBreakMinutes else config.shortBreakMinutes),
                    remainingAtPauseMs = 0L,
                    completedWorkPhases = completed,
                    round = completed + 1
                )
            }
            TimerPhase.REST, TimerPhase.LONG_REST -> session.copy(
                phase = TimerPhase.WORK,
                phaseStartedElapsedMs = end,
                phaseDurationMs = minutes(config.workMinutes),
                remainingAtPauseMs = 0L
            )
            else -> session
        }
    }

    private fun nextTabataPhase(session: TimerSession): TimerSession {
        val config = (session.config as TimerConfig.Tabata).values
        val end = session.phaseEndsAtElapsedMs
        fun work(round: Int, cycle: Int) = session.copy(
            phase = TimerPhase.WORK,
            round = round,
            cycle = cycle,
            phaseStartedElapsedMs = end,
            phaseDurationMs = config.workSeconds * 1000L,
            remainingAtPauseMs = 0L
        )
        return when (session.phase) {
            TimerPhase.PREPARE -> work(round = 1, cycle = 1)
            TimerPhase.WORK -> when {
                session.round < config.rounds -> session.copy(
                    phase = TimerPhase.REST,
                    phaseStartedElapsedMs = end,
                    phaseDurationMs = config.restSeconds * 1000L,
                    remainingAtPauseMs = 0L
                )
                // No rest after the last work round of the last cycle.
                session.cycle < config.cycles -> session.copy(
                    phase = TimerPhase.CYCLE_REST,
                    phaseStartedElapsedMs = end,
                    phaseDurationMs = config.cycleRestSeconds * 1000L,
                    remainingAtPauseMs = 0L
                )
                else -> session.copy(
                    phase = TimerPhase.FINISHED,
                    status = TimerStatus.FINISHED,
                    phaseStartedElapsedMs = end,
                    phaseDurationMs = 0L,
                    remainingAtPauseMs = 0L
                )
            }
            TimerPhase.REST -> work(round = session.round + 1, cycle = session.cycle)
            TimerPhase.CYCLE_REST -> work(round = 1, cycle = session.cycle + 1)
            else -> session
        }
    }

    private fun minutes(value: Int): Long = value * 60_000L
}
