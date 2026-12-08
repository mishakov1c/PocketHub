package dev.mishakov.pockethub.timers

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.util.Log
import dev.mishakov.pockethub.model.timers.TimerAlarmPlanner
import dev.mishakov.pockethub.model.timers.TimerKind
import dev.mishakov.pockethub.model.timers.TimerSession

/**
 * One experimental wake-up for the next timer event: the earliest phase boundary
 * or the Tabata 3-2-1 lead alarm. Alarm action, request code and pending intents
 * are separate from reminder alarms.
 */
class TimerScheduler(private val context: Context) {
    companion object {
        const val ACTION_TIMER_ALARM = "dev.mishakov.pockethub.timer.action.TIMER_ALARM"
        private const val REQUEST_ALARM = 4202
        private const val REQUEST_SHOW = 4203
        private const val MIN_LEAD_MS = 200L
    }

    private val manager: AlarmManager = context.getSystemService(AlarmManager::class.java)

    fun canScheduleExactly(): Boolean =
        android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.S ||
            manager.canScheduleExactAlarms()

    /**
     * Replaces the single timer alarm with the earliest planned event. A warning
     * is only planned for sessions whose feedback is enabled.
     */
    fun scheduleNext(
        sessions: List<TimerSession>,
        nowElapsedMs: Long,
        nowWallMs: Long,
        warningSessionIds: Set<String>
    ) {
        cancel()
        val plan = TimerAlarmPlanner.next(sessions, nowElapsedMs, warningSessionIds) ?: return
        val delay = (plan.triggerElapsedMs - nowElapsedMs).coerceAtLeast(MIN_LEAD_MS)
        Log.i(
            "PocketHubTimer",
            "PLAN kind=${plan.kind} id=${plan.sessionId} in=$delay warnings=${warningSessionIds.size}"
        )
        val triggerWallMs = nowWallMs + delay
        val session = sessions.firstOrNull { it.id == plan.sessionId }
        val showKind = session?.kind ?: TimerKind.POMODORO
        val pending = alarmIntent()
        if (!canScheduleExactly()) {
            // Without exact-alarm access the event may be late; the service still
            // reconciles on resume, but background precision is not promised.
            manager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerWallMs, pending)
            return
        }
        try {
            manager.setAlarmClock(AlarmManager.AlarmClockInfo(triggerWallMs, showIntent(showKind)), pending)
        } catch (_: SecurityException) {
            manager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerWallMs, pending)
        }
    }

    fun cancel() {
        manager.cancel(alarmIntent())
    }

    private fun alarmIntent(): PendingIntent = PendingIntent.getBroadcast(
        context,
        REQUEST_ALARM,
        Intent(context, TimerAlarmReceiver::class.java).setAction(ACTION_TIMER_ALARM),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    )

    private fun showIntent(kind: TimerKind): PendingIntent = PendingIntent.getActivity(
        context,
        REQUEST_SHOW,
        Intent(context, dev.mishakov.pockethub.MainActivity::class.java).apply {
            putExtra(dev.mishakov.pockethub.MainActivity.EXTRA_OPEN_TIMERS, true)
            putExtra(dev.mishakov.pockethub.MainActivity.EXTRA_TIMERS_TAB, kind.id)
        },
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    )
}
