package dev.mishakov.pockethub.model.timers

/** Short audible cues. They are intentionally few and last well under a second. */
enum class TimerCue { WARN, WORK_START, REST_START, CYCLE_REST_START, COMPLETE }

/** Independent user preferences for one timer. Sound is on by default. */
data class TimerSignalSettings(
    val soundEnabled: Boolean = true,
    val vibrationEnabled: Boolean = true
) {
    val hasFeedback: Boolean get() = soundEnabled || vibrationEnabled
}

/**
 * Pure signal policy shared by the service and the tests.
 *
 * Each cue has its own monotonic deadline. The tolerance absorbs normal thread
 * scheduling jitter; cues that miss it are discarded instead of being replayed.
 */
object TimerSignals {
    enum class Voice { WORK, REST }

    fun tabataVoice(session: TimerSession, warningAt: Long, optedIn: Boolean, soundEnabled: Boolean): Voice? {
        if (session.kind != TimerKind.TABATA || !optedIn || !soundEnabled ||
            !session.isRunning || warningAt < session.phaseStartedElapsedMs ||
            warningAt != session.phaseEndsAtElapsedMs - 1_000L) return null
        val next = TimerEngine.advance(session, session.phaseEndsAtElapsedMs, session.startedWallMs).session
        return when (next.phase) {
            TimerPhase.WORK -> Voice.WORK
            TimerPhase.REST, TimerPhase.CYCLE_REST -> Voice.REST
            else -> null
        }
    }

    fun tabataBoundarySoundSuppressed(kind: TimerKind, cue: TimerCue, optedIn: Boolean): Boolean =
        kind == TimerKind.TABATA && optedIn &&
            cue in setOf(TimerCue.WORK_START, TimerCue.REST_START, TimerCue.CYCLE_REST_START)

    const val MAX_CUE_LATENESS_MS = 200L

    fun supportsWarnings(kind: TimerKind): Boolean = kind == TimerKind.TABATA

    /**
     * Cue for the phase that became current.
     */
    fun transitionCue(phase: TimerPhase, finished: Boolean): TimerCue? {
        if (finished) return TimerCue.COMPLETE
        return when (phase) {
            TimerPhase.WORK -> TimerCue.WORK_START
            TimerPhase.REST, TimerPhase.LONG_REST -> TimerCue.REST_START
            TimerPhase.CYCLE_REST -> TimerCue.CYCLE_REST_START
            TimerPhase.PREPARE, TimerPhase.FINISHED -> null
        }
    }

    fun isDue(atElapsedMs: Long, nowElapsedMs: Long): Boolean =
        nowElapsedMs - atElapsedMs in 0L..MAX_CUE_LATENESS_MS

    fun warningTimes(session: TimerSession): List<Long> =
        if (session.isRunning && supportsWarnings(session.kind) && session.phaseDurationMs > 0L) {
            (3 downTo 1).map { seconds -> session.phaseEndsAtElapsedMs - seconds * 1_000L }
                .filter { it >= session.phaseStartedElapsedMs }
        } else {
            emptyList()
        }
}
