package dev.mishakov.pockethub.timers

import android.app.Notification
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import dev.mishakov.pockethub.data.ReminderDatabase
import dev.mishakov.pockethub.data.timer.TimerRepository
import dev.mishakov.pockethub.model.timers.TimerConfig
import dev.mishakov.pockethub.model.timers.TimerConfigCodec
import dev.mishakov.pockethub.model.timers.TimerEngine
import dev.mishakov.pockethub.model.timers.TimerKind
import dev.mishakov.pockethub.model.timers.TimerSession
import dev.mishakov.pockethub.model.timers.TimerStatus
import dev.mishakov.pockethub.modules.PocketHubModule
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Single foreground service for both timers. It owns all timer state: the UI only
 * renders the stored sessions and sends commands.
 *
 * The service never ticks every second. The phase boundary is armed with one
 * [TimerScheduler] alarm; the notification uses a system chronometer, so there is
 * no periodic background work while the screen is off.
 */
class TimerService : Service() {
    companion object {
        const val ACTION_SYNC = "dev.mishakov.pockethub.timer.SYNC"
        const val ACTION_START = "dev.mishakov.pockethub.timer.START"
        const val ACTION_PAUSE = "dev.mishakov.pockethub.timer.PAUSE"
        const val ACTION_RESUME = "dev.mishakov.pockethub.timer.RESUME"
        const val ACTION_RESET = "dev.mishakov.pockethub.timer.RESET"
        const val ACTION_STOP_ALL = "dev.mishakov.pockethub.timer.STOP_ALL"
        const val EXTRA_KIND = "kind"
        const val EXTRA_CONFIG = "config"

        // UI feedback only. Completed sessions are still removed from Room.
        private val completedSessions = MutableStateFlow<Map<TimerKind, TimerSession>>(emptyMap())
        internal val completions = completedSessions.asStateFlow()

        fun sync(context: Context) = command(context, ACTION_SYNC)

        fun start(context: Context, config: TimerConfig) = command(context, ACTION_START) {
            putExtra(EXTRA_KIND, config.kind.id)
            putExtra(EXTRA_CONFIG, TimerConfigCodec.encode(config))
        }

        fun pause(context: Context, kind: TimerKind) = command(context, ACTION_PAUSE) {
            putExtra(EXTRA_KIND, kind.id)
        }

        fun resume(context: Context, kind: TimerKind) = command(context, ACTION_RESUME) {
            putExtra(EXTRA_KIND, kind.id)
        }

        fun reset(context: Context, kind: TimerKind) = command(context, ACTION_RESET) {
            putExtra(EXTRA_KIND, kind.id)
        }

        fun stopAll(context: Context) = command(context, ACTION_STOP_ALL)

        private fun command(context: Context, action: String, fill: Intent.() -> Unit = {}) {
            val intent = Intent(context, TimerService::class.java).apply {
                setAction(action)
                fill()
            }
            try {
                ContextCompat.startForegroundService(context.applicationContext, intent)
            } catch (error: Exception) {
                Log.w("PocketHubTimer", "Cannot start timer service for $action", error)
            }
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val mutex = Mutex()
    private lateinit var repository: TimerRepository
    private lateinit var scheduler: TimerScheduler

    override fun onCreate() {
        super.onCreate()
        TimerNotifications.createChannel(this)
        repository = TimerRepository(ReminderDatabase.getInstance(applicationContext).timerDao())
        scheduler = TimerScheduler(applicationContext)
        startForeground(TimerNotifications.ACTIVE_NOTIFICATION_ID, placeholder())
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(TimerNotifications.ACTIVE_NOTIFICATION_ID, placeholder())
        val action = intent?.action ?: ACTION_SYNC
        val kindId = intent?.getStringExtra(EXTRA_KIND)
        val configEncoded = intent?.getStringExtra(EXTRA_CONFIG)
        scope.launch {
            mutex.withLock {
                try {
                    handle(action, kindId, configEncoded)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    Log.e("PocketHubTimer", "Timer command failed: $action", error)
                }
            }
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private suspend fun handle(action: String, kindId: String?, configEncoded: String?) {
        when (action) {
            ACTION_START -> {
                if (!PocketHubModule.isEnabled(this, PocketHubModule.TIMERS)) return
                val kind = TimerKind.entries.firstOrNull { it.id == kindId } ?: return
                val config = TimerConfigCodec.decode(configEncoded ?: "") ?: return
                if (config.kind != kind) return
                if (repository.sessionNow(kind) != null) return
                val session = TimerEngine.start(
                    id = UUID.randomUUID().toString(),
                    config = config,
                    nowElapsedMs = SystemClock.elapsedRealtime(),
                    nowWallMs = System.currentTimeMillis()
                )
                repository.saveSession(session)
                completedSessions.update { it - kind }
            }
            ACTION_PAUSE -> withSession(kindId) { session ->
                repository.saveSession(TimerEngine.pause(session, SystemClock.elapsedRealtime()))
            }
            ACTION_RESUME -> withSession(kindId) { session ->
                repository.saveSession(TimerEngine.resume(session, SystemClock.elapsedRealtime()))
            }
            ACTION_RESET -> withSession(kindId) { session ->
                repository.deleteSession(session.id)
            }
            ACTION_STOP_ALL -> {
                repository.clearSessions()
                completedSessions.value = emptyMap()
                scheduler.cancel()
                TimerNotifications.cancelAll(this)
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return
            }
        }
        reconcile()
    }

    private suspend fun withSession(kindId: String?, block: suspend (TimerSession) -> Unit) {
        val kind = TimerKind.entries.firstOrNull { it.id == kindId } ?: return
        val session = repository.sessionNow(kind) ?: return
        block(session)
    }

    /**
     * Brings persisted sessions to the current instant, applies silent catch-up,
     * emits at most one feedback sound and re-arms the boundary alarm.
     */
    private suspend fun reconcile() {
        val nowElapsed = SystemClock.elapsedRealtime()
        val nowWall = System.currentTimeMillis()
        val active = mutableListOf<TimerSession>()
        val finished = mutableListOf<TimerSession>()
        val interrupted = mutableListOf<TimerKind>()
        var recentTransition = false

        for (session in repository.sessionsNow()) {
            if (!TimerEngine.isAnchorValid(session.startedWallMs, session.startedElapsedMs, nowWall, nowElapsed)) {
                // Reboot or a large clock change invalidates the monotonic anchor:
                // never resume such a session silently.
                repository.deleteSession(session.id)
                interrupted += session.kind
                continue
            }
            if (session.status == TimerStatus.RUNNING) {
                val advance = TimerEngine.advance(session, nowElapsed, nowWall)
                if (advance.transitions > 0) {
                    val last = advance.lastTransitionElapsedMs
                    recentTransition = recentTransition || (last != null && nowElapsed - last <= 5_000L)
                    val updated = advance.session
                    if (updated.status == TimerStatus.FINISHED) {
                        repository.deleteSession(updated.id)
                        finished += updated
                        completedSessions.update { it + (updated.kind to updated) }
                    } else {
                        repository.saveSession(updated)
                        active += updated
                    }
                } else {
                    active += session
                }
            } else if (session.status == TimerStatus.PAUSED) {
                active += session
            }
        }

        if (recentTransition) {
            if (finished.isNotEmpty()) TimerFeedback.completed(this) else TimerFeedback.transition(this)
        }
        finished.forEach { TimerNotifications.showCompleted(this, it, nowWall) }
        TimerNotifications.showInterrupted(this, interrupted)

        if (active.isEmpty()) {
            scheduler.cancel()
            TimerNotifications.cancelActive(this)
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        } else {
            TimerNotifications.showActive(this, active, nowElapsed, nowWall)
            scheduler.scheduleNext(active, nowElapsed, nowWall)
        }
    }

    private fun placeholder(): Notification =
        Notification.Builder(this, TimerNotifications.CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_popup_reminder)
            .setContentTitle("Таймеры")
            .setContentText("Обновление…")
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
}
