package dev.mishakov.pockethub.notifications

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.R.drawable.ic_dialog_info

/** Separate PendingIntent, notification tag and action. No Room item and no cloud write. */
internal object DiagnosticAlarm {
    const val ACTION = "dev.mishakov.pockethub.action.DIAGNOSTIC_ALARM"
    private const val DUE = "diagnostic_due"

    fun schedule(context: Context): Long {
        ReminderNotifications.createChannel(context)
        check(ReminderNotifications.isAllowed(context))
        val due = System.currentTimeMillis() + 60_000L
        val trace = DeliveryTrace.fresh()
        val intent = Intent(context, ReminderAlarmReceiver::class.java).setAction(ACTION)
            .putExtra(DUE, due).putExtra(DeliveryTrace.EXTRA, trace)
        val operation = PendingIntent.getBroadcast(context, 0, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val alarms = context.getSystemService(AlarmManager::class.java)
        val exact = Build.VERSION.SDK_INT < 31 || alarms.canScheduleExactAlarms()
        if (exact) alarms.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, due, operation)
        else alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, due, operation)
        DeliveryJournal.record(context, DeliverySource.TEST, if (exact) DeliveryStep.SET else DeliveryStep.INEXACT, due, trace = trace)
        return due
    }

    fun receive(context: Context, intent: Intent) {
        val due = intent.getLongExtra(DUE, 0L)
        if (due <= 0) return
        val trace = intent.getLongExtra(DeliveryTrace.EXTRA, 0L).takeIf { it > 0 } ?: DeliveryTrace.fresh()
        DeliveryJournal.record(context, DeliverySource.TEST, DeliveryStep.RECEIVE, due, trace = trace)
        try {
            if (!ReminderNotifications.isAllowed(context)) {
                DeliveryJournal.record(context, DeliverySource.TEST, DeliveryStep.BLOCKED, due, trace = trace)
                return
            }
            val notification = Notification.Builder(context, ReminderNotifications.CHANNEL_ID)
                .setSmallIcon(ic_dialog_info)
                .setContentTitle("Проверка напоминаний PocketHub")
                .setContentText("Локальный сигнал получен. Обмен с облаком проверяется отдельно.")
                .setAutoCancel(true).build()
            context.getSystemService(NotificationManager::class.java).notify("delivery-test", 0, notification)
            DeliveryJournal.record(context, DeliverySource.TEST, DeliveryStep.POST, due, trace = trace)
        } catch (_: RuntimeException) {
            DeliveryJournal.record(context, DeliverySource.TEST, DeliveryStep.ERROR, due, stage = DeliveryStage.NOTIFICATION, trace = trace)
        }
    }
}
