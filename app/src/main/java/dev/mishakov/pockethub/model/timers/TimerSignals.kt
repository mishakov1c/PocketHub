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
 * A warning is armed once, three seconds before a Tabata boundary. When it is
 * delivered on time, the remaining two beeps are timed from the measured
 * remainder, so a slightly late alarm never shifts the 3-2-1 pattern.
 */
object TimerSignals {
    /** How early a Tabata phase boundary is announced. */
    const val WARNING_LEAD_MS = 3_000L

    /** Do not arm a warning for phases that are too short to contain 3-2-1. */
    const val WARNING_MIN_REMAINING_MS = 4_000L

    /** A delivered warning must still be close to the 3 s mark. */
    val WARNING_WINDOW_MS = 2_400L..3_400L

    /** A boundary is announced only if it was crossed within this window. */
    const val FRESH_TRANSITION_MS = 5_000L

    fun supportsWarnings(kind: TimerKind): Boolean = kind == TimerKind.TABATA

    /**
     * Cue for the phase that became current. A skipped series of phases still
     * produces one cue for the visible result, and completion wins.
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

    fun isFreshBoundary(boundaryElapsedMs: Long?, nowElapsedMs: Long, windowMs: Long = FRESH_TRANSITION_MS): Boolean =
        boundaryElapsedMs != null &&
            nowElapsedMs >= boundaryElapsedMs &&
            nowElapsedMs - boundaryElapsedMs <= windowMs

    /**
     * Time of the 3-2-1 lead alarm, or null when this phase gets no warning.
     * After the lead alarm has fired the trigger is no longer in the future, so
     * the boundary alarm becomes the only remaining plan.
     */
    fun warningTriggerAt(session: TimerSession, nowElapsedMs: Long): Long? {
        if (!session.isRunning || !supportsWarnings(session.kind) || session.phase == TimerPhase.FINISHED) {
            return null
        }
        val remaining = session.phaseEndsAtElapsedMs - nowElapsedMs
        if (remaining < WARNING_MIN_REMAINING_MS) return null
        return session.phaseEndsAtElapsedMs - WARNING_LEAD_MS
    }

    /** True when a delivered warning still belongs to the 3-2-1 sequence. */
    fun isWarningWindow(remainingMs: Long): Boolean = remainingMs in WARNING_WINDOW_MS

    /**
     * Delays, relative to delivery, for the three beeps. The first is immediate;
     * the others are aligned with the real boundary, not with the alarm clock.
     */
    fun warningDelaysMs(remainingMs: Long): List<Long> {
        if (!isWarningWindow(remainingMs)) return emptyList()
        return listOf(0L, (remainingMs - 2_000L).coerceAtLeast(0L), (remainingMs - 1_000L).coerceAtLeast(0L))
    }
}
