package dev.mishakov.pockethub.model.timers

data class TimerWakePlan(val kind: TimerKind, val triggerElapsedMs: Long)

/** AlarmManager wakes the process ahead of a deadline; the service times the cues. */
object TimerAlarmPlanner {
    private const val WAKE_LEAD_MS = 1_000L

    private fun wakeAt(session: TimerSession, warnings: Boolean): Long =
        firstEvent(session, warnings) - WAKE_LEAD_MS

    private fun firstEvent(session: TimerSession, warnings: Boolean): Long =
        (if (warnings) TimerSignals.warningTimes(session).firstOrNull() else null)
            ?: session.phaseEndsAtElapsedMs

    fun next(
        sessions: Collection<TimerSession>,
        nowElapsedMs: Long,
        warningsEnabled: (TimerKind) -> Boolean
    ): TimerWakePlan? = sessions.filter { it.isRunning }.map { session ->
        val wake = wakeAt(session, warningsEnabled(session.kind))
        // Keep a recovery alarm at the boundary once the service is in the cue window.
        TimerWakePlan(session.kind, if (wake > nowElapsedMs) wake else session.phaseEndsAtElapsedMs)
    }.minByOrNull { it.triggerElapsedMs }

    fun awakeUntil(
        sessions: Collection<TimerSession>,
        nowElapsedMs: Long,
        warningsEnabled: (TimerKind) -> Boolean
    ): Long? = sessions.filter { session ->
        session.isRunning && nowElapsedMs >= wakeAt(session, warningsEnabled(session.kind))
    }.maxOfOrNull { it.phaseEndsAtElapsedMs }

    fun nextEventAt(
        session: TimerSession,
        nowElapsedMs: Long,
        warnings: Boolean
    ): Long? {
        if (!session.isRunning) return null
        return (if (warnings) TimerSignals.warningTimes(session).firstOrNull { it > nowElapsedMs } else null)
            ?: session.phaseEndsAtElapsedMs
    }
}
