package dev.mishakov.pockethub.timers

import android.app.Notification
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import dev.mishakov.pockethub.data.ReminderDatabase
import dev.mishakov.pockethub.data.timer.PreferencesPlaybackStore
import dev.mishakov.pockethub.data.timer.TimerRepository
import dev.mishakov.pockethub.data.timer.TimerSignalGate
import dev.mishakov.pockethub.data.timer.TimerSignalStore
import dev.mishakov.pockethub.model.timers.TimerConfig
import dev.mishakov.pockethub.model.timers.TimerConfigCodec
import dev.mishakov.pockethub.model.timers.TimerCue
import dev.mishakov.pockethub.model.timers.TimerEngine
import dev.mishakov.pockethub.model.timers.TimerKind
import dev.mishakov.pockethub.model.timers.TimerSession
import dev.mishakov.pockethub.model.timers.TimerSignalSettings
import dev.mishakov.pockethub.model.timers.TimerSignals
import dev.mishakov.pockethub.model.timers.TimerStatus
import dev.mishakov.pockethub.modules.PocketHubModule
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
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
 * The service never ticks every second. The next phase boundary (or a Tabata
 * 3-2-1 lead alarm) is armed with one [TimerScheduler] alarm; the notification
 * uses a system chronometer, so there is no periodic background work while the
 * screen is off. The three warning beeps hold a partial wakelock for a few
 * seconds only.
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
    private lateinit var signalStore: TimerSignalStore
    private lateinit var gate: TimerSignalGate
    private var warningJob: Job? = null
    private var warningWakeLock: PowerManager.WakeLock? = null

    override fun onCreate() {
        super.onCreate()
        TimerNotifications.createChannel(this)
        repository = TimerRepository(ReminderDatabase.getInstance(applicationContext).timerDao())
        scheduler = TimerScheduler(applicationContext)
        signalStore = TimerSignalStore.get(applicationContext)
        gate = TimerSignalGate(PreferencesPlaybackStore(applicationContext))
        TimerAudio.preload(applicationContext)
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
        cancelWarnings()
        scope.cancel()
        super.onDestroy()
    }

    private suspend fun handle(action: String, kindId: String?, configEncoded: String?) {
        when (action) {
            ACTION_START -> {
                cancelWarnings()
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
                Log.i("PocketHubTimer", "START kind=${kind.id} id=${session.id} phase=${session.phase}")
                Log.i("PocketHubTimer", "START_CONFIG ${configEncoded ?: ""}")
            }
            ACTION_PAUSE -> {
                cancelWarnings()
                withSession(kindId) { session ->
                    repository.saveSession(TimerEngine.pause(session, SystemClock.elapsedRealtime()))
                }
            }
            ACTION_RESUME -> {
                cancelWarnings()
                withSession(kindId) { session ->
                    repository.saveSession(TimerEngine.resume(session, SystemClock.elapsedRealtime()))
                }
            }
            ACTION_RESET -> {
                cancelWarnings()
                withSession(kindId) { session ->
                    repository.deleteSession(session.id)
                }
            }
            ACTION_STOP_ALL -> {
                cancelWarnings()
                repository.clearSessions()
                completedSessions.value = emptyMap()
                scheduler.cancel()
                gate.reset()
                TimerNotifications.cancelAll(this)
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return
            }
        }
        // A settings change can mute feedback while the lead alarm is already
        // playing its beeps; stop that sequence immediately.
        if (action == ACTION_SYNC && warningJob?.isActive == true &&
            warningSession()?.let { !signalStore.settingsFor(it.kind).hasFeedback } == true
        ) {
            cancelWarnings()
        }
        reconcileAndSchedule()
    }

    private suspend fun withSession(kindId: String?, block: suspend (TimerSession) -> Unit) {
        val kind = TimerKind.entries.firstOrNull { it.id == kindId } ?: return
        val session = repository.sessionNow(kind) ?: return
        block(session)
    }

    /**
     * Applies silent catch-up, emits at most one cue per crossed boundary, starts
     * a Tabata 3-2-1 sequence when due and re-arms the single wake-up alarm.
     */
    private suspend fun reconcileAndSchedule() {
        val nowElapsed = SystemClock.elapsedRealtime()
        val nowWall = System.currentTimeMillis()
        val active = mutableListOf<TimerSession>()
        val finished = mutableListOf<TimerSession>()
        val interrupted = mutableListOf<TimerKind>()
        val playback = mutableListOf<Pair<TimerKind, TimerCue>>()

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
                val updated = advance.session
                if (advance.transitions > 0) {
                    val finishedNow = updated.status == TimerStatus.FINISHED
                    if (finishedNow) {
                        repository.deleteSession(updated.id)
                        completedSessions.update { it + (updated.kind to updated) }
                        finished += updated
                        cancelWarningsFor(updated.kind)
                    } else {
                        repository.saveSession(updated)
                        active += updated
                    }
                    val boundary = advance.lastTransitionElapsedMs
                    if (TimerSignals.isFreshBoundary(boundary, nowElapsed) && boundary != null) {
                        val settings = signalStore.settingsFor(updated.kind)
                        val cue = TimerSignals.transitionCue(updated.phase, finishedNow)
                        if (cue != null && settings.hasFeedback) {
                            val key = TimerSignalGate.key(session.id, boundary)
                            if (gate.claim(key)) {
                                playback += updated.kind to cue
                                Log.i(
                                    "PocketHubTimer",
                                    "TRANSITION kind=${updated.kind.id} ${session.phase}->${updated.phase} " +
                                        "boundary=$boundary cue=${cue.name}"
                                )
                            }
                        }
                    } else if (boundary != null) {
                        Log.i("PocketHubTimer", "TRANSITION_STALE boundary=$boundary now=$nowElapsed")
                    }
                } else {
                    active += session
                }
            } else if (session.status == TimerStatus.PAUSED) {
                active += session
            }
        }

        // Completion is the most important cue; play transitions first so the
        // finish signal is not masked by a phase start.
        playback.sortedBy { it.second == TimerCue.COMPLETE }.forEach { (kind, cue) ->
            TimerFeedback.play(this, cue, signalStore.settingsFor(kind))
        }

        finished.forEach { TimerNotifications.showCompleted(this, it, nowWall) }
        TimerNotifications.showInterrupted(this, interrupted)

        startWarningsIfDue(active, nowElapsed)

        if (active.isEmpty()) {
            cancelWarnings()
            scheduler.cancel()
            TimerNotifications.cancelActive(this)
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        } else {
            TimerNotifications.showActive(this, active, nowElapsed, nowWall)
            val warningIds = active
                .filter { it.kind == TimerKind.TABATA && signalStore.settingsFor(it.kind).hasFeedback }
                .map { it.id }
                .toSet()
            scheduler.scheduleNext(active, nowElapsed, nowWall, warningIds)
        }
    }

    private suspend fun startWarningsIfDue(active: List<TimerSession>, nowElapsedMs: Long) {
        if (warningJob?.isActive == true) return
        for (session in active) {
            if (!session.isRunning || !TimerSignals.supportsWarnings(session.kind)) continue
            val settings = signalStore.settingsFor(session.kind)
            if (!settings.hasFeedback) continue
            val remaining = session.phaseEndsAtElapsedMs - nowElapsedMs
            if (!TimerSignals.isWarningWindow(remaining)) {
                Log.i("PocketHubTimer", "WARN_SKIP id=${session.id} remaining=$remaining")
                continue
            }
            val startKey = TimerSignalGate.key(session.id, session.phaseEndsAtElapsedMs, "warn-start")
            if (!gate.claim(startKey)) continue
            launchWarnings(session, remaining, settings)
            return
        }
    }

    private fun launchWarnings(session: TimerSession, remainingMs: Long, settings: TimerSignalSettings) {
        val delays = TimerSignals.warningDelaysMs(remainingMs)
        if (delays.isEmpty()) return
        warningKind = session.kind
        Log.i(
            "PocketHubTimer",
            "WARN_START kind=${session.kind.id} remaining=$remainingMs sound=${settings.soundEnabled} " +
                "vibration=${settings.vibrationEnabled}"
        )
        warningJob = scope.launch {
            val wakeLock = try {
                getSystemService(PowerManager::class.java)
                    ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "PocketHubTimer:warn")
                    ?.apply { acquire(5_000L) }
            } catch (error: Exception) {
                Log.w("PocketHubTimer", "Cannot acquire warning wakelock", error)
                null
            }
            warningWakeLock = wakeLock
            try {
                delays.forEachIndexed { index, delayMs ->
                    if (delayMs > 0) delay(delayMs)
                    val current = repository.sessionNow(session.kind) ?: return@launch
                    if (current.id != session.id ||
                        current.status != TimerStatus.RUNNING ||
                        current.phaseEndsAtElapsedMs != session.phaseEndsAtElapsedMs
                    ) {
                        return@launch
                    }
                    if (SystemClock.elapsedRealtime() >= current.phaseEndsAtElapsedMs) return@launch
                    val live = signalStore.settingsFor(session.kind)
                    if (!live.hasFeedback) return@launch
                    val key = TimerSignalGate.key(
                        session.id,
                        session.phaseEndsAtElapsedMs,
                        "warn-$index"
                    )
                    if (gate.claim(key)) {
                        TimerFeedback.play(this@TimerService, TimerCue.WARN, live)
                    }
                }
            } finally {
                try {
                    if (wakeLock?.isHeld == true) wakeLock.release()
                } catch (_: Exception) {
                }
                if (warningWakeLock === wakeLock) warningWakeLock = null
                warningKind = null
            }
        }
    }

    private suspend fun warningSession(): TimerSession? {
        val kind = warningKind ?: return null
        return repository.sessionNow(kind)
    }

    private var warningKind: TimerKind? = null

    private fun cancelWarningsFor(kind: TimerKind) {
        if (warningKind == kind) cancelWarnings()
    }

    private fun cancelWarnings() {
        warningJob?.cancel()
        warningJob = null
        warningKind = null
        try {
            if (warningWakeLock?.isHeld == true) warningWakeLock?.release()
        } catch (_: Exception) {
        }
        warningWakeLock = null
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
