package dev.mishakov.pockethub.notifications

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import dev.mishakov.pockethub.MainActivity
import dev.mishakov.pockethub.data.ReminderEntity
import dev.mishakov.pockethub.model.ReminderDates
import java.time.LocalDateTime

object ReminderNotifications {
    private const val CHANNEL_ID = "pockethub_reminders_v1"
    private const val EXTRA_OCCURRENCE = "dev.mishakov.pockethub.OCCURRENCE"

    fun isAllowed(context: Context): Boolean {
        val manager = context.getSystemService(NotificationManager::class.java)
        if (!manager.areNotificationsEnabled()) return false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return false
        return manager.getNotificationChannel(CHANNEL_ID)?.importance != NotificationManager.IMPORTANCE_NONE
    }

    fun createChannel(context: Context) {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Напоминания",
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = "Уведомления по расписанию напоминаний"
            enableVibration(true)
        }
        context.getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    fun show(context: Context, item: ReminderEntity, occurrence: LocalDateTime) {
        if (!isAllowed(context)) throw SecurityException("Reminder notifications are disabled")
        val manager = context.getSystemService(NotificationManager::class.java)
        val tag = "reminder:" + item.id
        val slot = ReminderDates.formatStorage(occurrence)
        // A successful post followed by a failed SQLite write must not alert
        // again while this very occurrence is still in the notification tray.
        if (manager.activeNotifications.any {
                it.tag == tag && it.notification.extras.getString(EXTRA_OCCURRENCE) == slot
            }
        ) return
        // The same item tag replaces any existing visible notification from that reminder.
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val pending = PendingIntent.getActivity(
            context, 0, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val notification = Notification.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_popup_reminder)
            .setContentTitle(item.title)
            .setContentText("По расписанию: " + ReminderDates.formatDisplay(ReminderDates.formatStorage(occurrence)))
            .setContentIntent(pending)
            .setAutoCancel(true)
            .setCategory(Notification.CATEGORY_REMINDER)
            .addExtras(Bundle().apply { putString(EXTRA_OCCURRENCE, slot) })
            .setWhen(System.currentTimeMillis())
            .setShowWhen(true)
            .build()
        manager.notify(tag, 0, notification)
    }
}
