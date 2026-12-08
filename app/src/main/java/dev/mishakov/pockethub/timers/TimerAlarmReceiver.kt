package dev.mishakov.pockethub.timers

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * Boundary wake-up and boot handling for timers. It only asks the service to
 * reconcile; the service owns all transitions and ignores stale events.
 */
class TimerAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (action != TimerScheduler.ACTION_TIMER_ALARM &&
            action != Intent.ACTION_BOOT_COMPLETED &&
            action != Intent.ACTION_MY_PACKAGE_REPLACED
        ) {
            return
        }
        try {
            Log.i("PocketHubTimer", "ALARM action=$action")
            TimerService.sync(context)
        } catch (error: Exception) {
            // On Android 12+ a background start may be refused when there is no
            // allowlist; the next app resume reconciles the session.
            Log.w("PocketHubTimer", "Cannot start timer service from $action", error)
        }
    }
}
