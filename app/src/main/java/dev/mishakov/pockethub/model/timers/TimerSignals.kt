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

    fun tabataVoice(kind: TimerKind, cue: TimerCue, optedIn: Boolean, soundEnabled: Boolean): Voice? =
        if (kind != TimerKind.TABATA || !optedIn || !soundEnabled) null else when (cue) {
            TimerCue.WORK_START -> Voice.WORK
            TimerCue.REST_START, TimerCue.CYCLE_REST_START -> Voice.REST
            TimerCue.WARN, TimerCue.COMPLETE -> null
        }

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
