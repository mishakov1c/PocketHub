package dev.mishakov.pockethub.timers

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.util.Log
import dev.mishakov.pockethub.model.timers.TimerKind
import dev.mishakov.pockethub.model.timers.TimerWakePlan

/**
 * One wake-up alarm for the next timer deadline, separate from reminder alarms.
 */
class TimerScheduler(private val context: Context) {
    companion object {
        const val ACTION_TIMER_ALARM = "dev.mishakov.pockethub.timer.action.TIMER_ALARM"
        private const val REQUEST_ALARM = 4202
        private const val REQUEST_SHOW = 4203
    }

    private val manager: AlarmManager = context.getSystemService(AlarmManager::class.java)
    private var scheduled: TimerWakePlan? = null

    fun canScheduleExactly(): Boolean =
        android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.S ||
            manager.canScheduleExactAlarms()

    fun scheduleNext(plan: TimerWakePlan?) {
        if (plan == scheduled && plan != null) return
        if (plan == null) {
            manager.cancel(alarmIntent())
            scheduled = null
            return
        }
        val delay = (plan.triggerElapsedMs - SystemClock.elapsedRealtime()).coerceAtLeast(0L)
        Log.i(
            "PocketHubTimer",
            "PLAN kind=${plan.kind.id} in=$delay"
        )
        val triggerWallMs = System.currentTimeMillis() + delay
        val pending = alarmIntent()
        if (canScheduleExactly()) {
            try {
                manager.setAlarmClock(AlarmManager.AlarmClockInfo(triggerWallMs, showIntent(plan.kind)), pending)
                scheduled = plan
                return
            } catch (_: SecurityException) {
                // Permission changed between the check and the system call.
            }
        }
        manager.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, plan.triggerElapsedMs, pending)
        scheduled = plan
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
