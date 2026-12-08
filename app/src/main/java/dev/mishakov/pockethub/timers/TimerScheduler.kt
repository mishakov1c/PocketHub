package dev.mishakov.pockethub.timers

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import dev.mishakov.pockethub.model.timers.TimerKind
import dev.mishakov.pockethub.model.timers.TimerSession
import dev.mishakov.pockethub.model.timers.TimerStatus

/**
 * One experimental wake-up alarm for the earliest phase boundary. Alarm action,
 * request code and pending intents are separate from reminder alarms.
 */
class TimerScheduler(private val context: Context) {
    companion object {
        const val ACTION_TIMER_ALARM = "dev.mishakov.pockethub.timer.action.TIMER_ALARM"
        private const val REQUEST_ALARM = 4202
        private const val REQUEST_SHOW = 4203
    }

    private val manager: AlarmManager = context.getSystemService(AlarmManager::class.java)

    fun canScheduleExactly(): Boolean =
        android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.S ||
            manager.canScheduleExactAlarms()

    /** Replaces the single boundary alarm with the earliest RUNNING session boundary. */
    fun scheduleNext(sessions: List<TimerSession>, nowElapsedMs: Long, nowWallMs: Long) {
        cancel()
        val next = sessions
            .filter { it.status == TimerStatus.RUNNING }
            .minByOrNull { it.phaseEndsAtElapsedMs } ?: return
        val remainingMs = (next.phaseEndsAtElapsedMs - nowElapsedMs).coerceAtLeast(1_000L)
        val triggerWallMs = nowWallMs + remainingMs
        val pending = alarmIntent()
        if (!canScheduleExactly()) {
            // Without exact-alarm access the boundary may be late; the service still
            // reconciles on resume, but background precision is not promised.
            manager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerWallMs, pending)
            return
        }
        try {
            manager.setAlarmClock(AlarmManager.AlarmClockInfo(triggerWallMs, showIntent(next.kind)), pending)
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
