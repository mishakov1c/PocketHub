package dev.mishakov.pockethub.model.timers

enum class TimerWakeKind { BOUNDARY, WARNING }

data class TimerWakePlan(
    val kind: TimerWakeKind,
    val sessionId: String,
    val triggerElapsedMs: Long
)

/**
 * Single next wake-up for both timers. The earliest phase boundary competes with
 * the Tabata 3-2-1 lead alarm; warnings are skipped when all feedback is muted.
 */
object TimerAlarmPlanner {
    fun next(
        sessions: List<TimerSession>,
        nowElapsedMs: Long,
        warningSessionIds: Set<String>
    ): TimerWakePlan? {
        val running = sessions.filter { it.isRunning }
        val boundaries = running.map {
            TimerWakePlan(TimerWakeKind.BOUNDARY, it.id, it.phaseEndsAtElapsedMs)
        }
        val warnings = running.filter { it.id in warningSessionIds }.mapNotNull { session ->
            TimerSignals.warningTriggerAt(session, nowElapsedMs)
                ?.let { TimerWakePlan(TimerWakeKind.WARNING, session.id, it) }
        }
        return (boundaries + warnings).minByOrNull { it.triggerElapsedMs }
    }
}
