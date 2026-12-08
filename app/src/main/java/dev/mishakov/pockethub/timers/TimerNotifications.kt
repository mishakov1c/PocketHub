package dev.mishakov.pockethub.timers

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import dev.mishakov.pockethub.MainActivity
import dev.mishakov.pockethub.model.timers.TimerKind
import dev.mishakov.pockethub.model.timers.TimerSession
import dev.mishakov.pockethub.model.timers.TimerStatus
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * Timer notifications live in their own channel and use their own notification id,
 * fully isolated from reminder notifications.
 */
object TimerNotifications {
    const val CHANNEL_ID = "pockethub_timers_v1"
    const val ACTIVE_NOTIFICATION_ID = 4101
    const val DONE_NOTIFICATION_ID = 4102

    private val timeFormat = DateTimeFormatter.ofPattern("HH:mm", java.util.Locale.ROOT)

    fun createChannel(context: Context) {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Таймеры",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Активные таймеры Помодоро и Табата"
            setSound(null, null)
            enableVibration(false)
        }
        context.getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    fun showActive(context: Context, sessions: List<TimerSession>, nowElapsedMs: Long, nowWallMs: Long) {
        val active = sessions.filter { it.isActive }
        if (active.isEmpty()) return
        val nearest = active.filter { it.isRunning }.minByOrNull { it.phaseEndsAtElapsedMs } ?: active.first()
        val endWall = nowWallMs + nearest.remainingMs(nowElapsedMs)
        val others = active.filter { it.id != nearest.id }

        val notification = Notification.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_popup_reminder)
            .setContentTitle(titleOf(nearest))
            .setContentText(buildString {
                if (nearest.isRunning) {
                    append("до ").append(timeFormat.format(Instant.ofEpochMilli(endWall).atZone(ZoneId.systemDefault())))
                } else {
                    append("Пауза")
                }
                others.forEach { append(" · ").append(shortOf(it)) }
            })
            .setWhen(endWall)
            .setShowWhen(nearest.isRunning)
            .setUsesChronometer(nearest.isRunning)
            .setChronometerCountDown(nearest.isRunning)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_STOPWATCH)
            .setContentIntent(openIntent(context, nearest.kind))
            .build()
        context.getSystemService(NotificationManager::class.java)
            .notify(ACTIVE_NOTIFICATION_ID, notification)
    }

    fun showCompleted(context: Context, session: TimerSession, finishedAtWallMs: Long) {
        val notification = Notification.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_popup_reminder)
            .setContentTitle("Таймер завершён")
            .setContentText(titleOf(session) + " · " + timeFormat.format(
                Instant.ofEpochMilli(finishedAtWallMs).atZone(ZoneId.systemDefault())
            ))
            .setAutoCancel(true)
            .setCategory(Notification.CATEGORY_STATUS)
            .setContentIntent(openIntent(context, session.kind))
            .build()
        context.getSystemService(NotificationManager::class.java)
            .notify(DONE_NOTIFICATION_ID, notification)
    }

    fun showInterrupted(context: Context, kinds: List<TimerKind>) {
        if (kinds.isEmpty()) return
        val notification = Notification.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_popup_reminder)
            .setContentTitle("Таймер прерван")
            .setContentText("После перезагрузки устройства отсчёт не восстановлен. Запустите заново.")
            .setAutoCancel(true)
            .setContentIntent(openIntent(context, kinds.first()))
            .build()
        context.getSystemService(NotificationManager::class.java).notify(DONE_NOTIFICATION_ID, notification)
    }

    fun cancelActive(context: Context) {
        context.getSystemService(NotificationManager::class.java).cancel(ACTIVE_NOTIFICATION_ID)
    }

    fun cancelAll(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.cancel(ACTIVE_NOTIFICATION_ID)
        manager.cancel(DONE_NOTIFICATION_ID)
    }

    internal fun openIntent(context: Context, kind: TimerKind): PendingIntent {
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(MainActivity.EXTRA_OPEN_TIMERS, true)
            putExtra(MainActivity.EXTRA_TIMERS_TAB, kind.id)
        }
        return PendingIntent.getActivity(
            context,
            4201,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
    }

    private fun titleOf(session: TimerSession): String {
        val prefix = if (session.kind == TimerKind.POMODORO) "Помодоро" else "Табата"
        val label = session.currentLabel()?.let { " · " + it } ?: ""
        val details = when (session.kind) {
            TimerKind.POMODORO -> " · интервал " + session.round
            TimerKind.TABATA -> " · " + session.round + "/" + totalRounds(session) +
                " · цикл " + session.cycle + "/" + totalCycles(session)
            else -> ""
        }
        return prefix + label + " · " + session.phaseTitle() + details
    }

    private fun shortOf(session: TimerSession): String {
        val prefix = if (session.kind == TimerKind.POMODORO) "Помодоро" else "Табата"
        return prefix + " " + session.phaseTitle()
    }

    private fun totalRounds(session: TimerSession): Int =
        (session.config as? dev.mishakov.pockethub.model.timers.TimerConfig.Tabata)?.values?.rounds ?: 0

    private fun totalCycles(session: TimerSession): Int =
        (session.config as? dev.mishakov.pockethub.model.timers.TimerConfig.Tabata)?.values?.cycles ?: 0
}
