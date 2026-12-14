package dev.mishakov.pockethub.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.appwidget.AppWidgetProviderInfo
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.widget.RemoteViews
import androidx.room.withTransaction
import dev.mishakov.pockethub.MainActivity
import dev.mishakov.pockethub.R
import dev.mishakov.pockethub.data.ReminderDatabase
import dev.mishakov.pockethub.notifications.ReminderOccurrenceController
import java.time.ZonedDateTime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

private const val COMPLETE = "dev.mishakov.pockethub.widget.COMPLETE"
private const val SLOT = "originalSlot"
private const val EFFECTIVE = "effective"
private const val SNAPSHOT = "fingerprint"
private const val FLAGS = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT

/** No pin requests. All widget lifecycle/time broadcasts redraw from the current host inventory. */
class ReminderWidgetProvider : AppWidgetProvider() {
    override fun onReceive(context: Context, intent: Intent) {
        val pending = goAsync()
        ReminderWidgetRuntime.receive(context.applicationContext, intent) { pending.finish() }
    }
}

internal object ReminderWidgetRuntime {
    private val worker = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val redrawLock = Mutex()
    private var observer: Job? = null

    private fun ids(app: Context): IntArray = AppWidgetManager.getInstance(app)
        .getAppWidgetIds(ComponentName(app, ReminderWidgetProvider::class.java))

    fun start(app: Context) {
        // A cloud/alarm callback may cold-start the process without any activity.
        // Never open the reminders DB just to find out if there is a widget.
        worker.launch { safely { if (ids(app).isNotEmpty()) redraw(app) } }
    }

    fun receive(app: Context, intent: Intent, finished: () -> Unit) {
        worker.launch {
            try {
                if (intent.action == COMPLETE) safely { complete(app, intent) }
                safely { redraw(app) }
            } finally {
                finished()
            }
        }
    }

    private suspend fun safely(block: suspend () -> Unit) {
        try {
            block()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // The launcher, profile or database may be unavailable. No payload in logs.
            // Next Room invalidation, host update or system event redraws from scratch.
        }
    }

    private suspend fun complete(app: Context, intent: Intent) {
        val widgetId = intent.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID)
        if (widgetId !in ids(app)) return
        val id = intent.getStringExtra(MainActivity.EXTRA_REMINDER_ID) ?: return
        val slot = intent.getStringExtra(SLOT) ?: return
        val effective = intent.getStringExtra(EFFECTIVE) ?: return
        val fingerprint = intent.getStringExtra(SNAPSHOT) ?: return
        val controller = ReminderOccurrenceController(app, ReminderDatabase.getInstance(app))
        controller.complete(id, listOf(slot), effective) { series, actions, now ->
            val current = widgetRows(listOf(series), actions, now).singleOrNull()
            current != null && current.canComplete && current.slot == slot &&
                current.effective == effective && current.fingerprint == fingerprint
        }
    }

    private suspend fun redraw(app: Context): Unit = redrawLock.withLock {
        val widgetIds = ids(app)
        if (widgetIds.isEmpty()) {
            observer?.cancel()
            observer = null
            return@withLock
        }
        val db = ReminderDatabase.getInstance(app)
        if (observer?.isActive != true) {
            // Initial emission also covers a commit racing observer registration.
            observer = worker.launch {
                db.invalidationTracker.createFlow("reminders", "reminder_occurrences")
                    .conflate().collect { safely { redraw(app) } }
            }
        }
        val (reminders, actions) = db.withTransaction {
            db.reminderDao().getAllForBackup() to db.occurrenceDao().getAll()
        }
        val rows = widgetRows(reminders, actions, ZonedDateTime.now())
        val manager = AppWidgetManager.getInstance(app)
        for (id in widgetIds) safely {
            val options = manager.getAppWidgetOptions(id)
            val host = options.getInt(AppWidgetManager.OPTION_APPWIDGET_HOST_CATEGORY, AppWidgetProviderInfo.WIDGET_CATEGORY_HOME_SCREEN)
            val visible = if (host and AppWidgetProviderInfo.WIDGET_CATEGORY_KEYGUARD != 0) emptyList() else rows
            manager.updateAppWidget(id, ReminderWidgetViews.render(app, id, visible, options))
        }
    }
}

internal object ReminderWidgetViews {
    private fun identity(app: Context, widgetId: Int, kind: String, fingerprint: String?): Uri =
        Uri.Builder().scheme("pockethub-widget").authority(app.packageName)
            .appendPath(kind).appendPath(widgetId.toString()).appendPath(fingerprint ?: "list").build()

    fun open(app: Context, widgetId: Int, row: WidgetRow?): Intent =
        Intent(app, MainActivity::class.java)
            .setData(identity(app, widgetId, "open", row?.fingerprint))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .putExtra(MainActivity.EXTRA_OPEN_REMINDERS, true)
            .apply { if (row != null) putExtra(MainActivity.EXTRA_REMINDER_ID, row.id) }

    fun done(app: Context, widgetId: Int, row: WidgetRow): PendingIntent {
        require(row.canComplete)
        val intent = Intent(app, ReminderWidgetProvider::class.java)
            .setAction(COMPLETE)
            .setData(identity(app, widgetId, "done", row.fingerprint))
            .putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, widgetId)
            .putExtra(MainActivity.EXTRA_REMINDER_ID, row.id)
            .putExtra(SLOT, row.slot)
            .putExtra(EFFECTIVE, row.effective)
            .putExtra(SNAPSHOT, row.fingerprint)
        return PendingIntent.getBroadcast(app, widgetId, intent, FLAGS)
    }

    fun render(app: Context, widgetId: Int, rows: List<WidgetRow>, options: Bundle): RemoteViews {
        val scale = app.resources.configuration.fontScale
        val min = options.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, 188)
        val max = options.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT, min)
        val landscape = widgetCapacity(min, scale)
        val portrait = widgetCapacity(max, scale)
        val normal = panel(app, widgetId, rows.take(portrait))
        return if (landscape == portrait) normal else RemoteViews(panel(app, widgetId, rows.take(landscape)), normal)
    }

    private fun panel(app: Context, id: Int, rows: List<WidgetRow>): RemoteViews {
        val panel = RemoteViews(app.packageName, R.layout.reminder_widget)
        val list = PendingIntent.getActivity(app, id, open(app, id, null), FLAGS)
        panel.setOnClickPendingIntent(R.id.widget_header, list)
        panel.setOnClickPendingIntent(R.id.widget_empty, list)
        panel.setViewVisibility(R.id.widget_empty, if (rows.isEmpty()) View.VISIBLE else View.GONE)
        panel.removeAllViews(R.id.widget_rows)
        for (row in rows) {
            val line = RemoteViews(app.packageName, R.layout.reminder_widget_row)
            line.setTextViewText(R.id.widget_title, row.title)
            line.setTextViewText(R.id.widget_time, row.timeLabel)
            line.setContentDescription(R.id.widget_open, app.getString(R.string.reminder_widget_show, row.title, row.timeLabel))
            line.setOnClickPendingIntent(R.id.widget_open, PendingIntent.getActivity(app, id, open(app, id, row), FLAGS))
            line.setViewVisibility(R.id.widget_done, if (row.canComplete) View.VISIBLE else View.GONE)
            if (row.canComplete) {
                line.setContentDescription(R.id.widget_done, app.getString(R.string.reminder_widget_done, row.title, row.timeLabel))
                line.setOnClickPendingIntent(R.id.widget_done, done(app, id, row))
            }
            panel.addView(R.id.widget_rows, line)
        }
        return panel
    }
}
