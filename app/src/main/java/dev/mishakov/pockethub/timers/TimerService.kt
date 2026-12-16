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
import dev.mishakov.pockethub.model.timers.TimerAlarmPlanner
import dev.mishakov.pockethub.model.timers.TimerConfig
import dev.mishakov.pockethub.model.timers.TimerConfigCodec
import dev.mishakov.pockethub.model.timers.TimerCue
import dev.mishakov.pockethub.model.timers.TimerEngine
import dev.mishakov.pockethub.model.timers.TimerKind
import dev.mishakov.pockethub.model.timers.TimerSession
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
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** Owns both sessions and serializes commands and deadline events. Room is the recovery snapshot. */
class TimerService : Service() {
    companion object {
        private const val TAG = "PocketHubTimer"
        private const val ACTION_SYNC = "dev.mishakov.pockethub.timer.SYNC"
        private const val ACTION_START = "dev.mishakov.pockethub.timer.START"
        private const val ACTION_PAUSE = "dev.mishakov.pockethub.timer.PAUSE"
        private const val ACTION_RESUME = "dev.mishakov.pockethub.timer.RESUME"
        private const val ACTION_RESET = "dev.mishakov.pockethub.timer.RESET"
        private const val ACTION_STOP_ALL = "dev.mishakov.pockethub.timer.STOP_ALL"
        private const val EXTRA_KIND = "kind"
        private const val EXTRA_CONFIG = "config"

        private val activeSessions = MutableStateFlow<List<TimerSession>?>(null)
        internal val sessions = activeSessions.asStateFlow()
        private val completedSessions = MutableStateFlow<Map<TimerKind, TimerSession>>(emptyMap())
        internal val completions = completedSessions.asStateFlow()

        fun sync(context: Context) = command(context, ACTION_SYNC)
        fun start(context: Context, config: TimerConfig) =
            command(context, ACTION_START, config.kind, TimerConfigCodec.encode(config))
        fun pause(context: Context, kind: TimerKind) = command(context, ACTION_PAUSE, kind)
        fun resume(context: Context, kind: TimerKind) = command(context, ACTION_RESUME, kind)
        fun reset(context: Context, kind: TimerKind) = command(context, ACTION_RESET, kind)
        fun stopAll(context: Context) = command(context, ACTION_STOP_ALL)

        private fun command(context: Context, action: String, kind: TimerKind? = null, config: String? = null) {
            val intent = Intent(context, TimerService::class.java)
                .setAction(action)
                .putExtra(EXTRA_KIND, kind?.id)
                .putExtra(EXTRA_CONFIG, config)
            try {
                ContextCompat.startForegroundService(context.applicationContext, intent)
            } catch (error: Exception) {
                Log.w(TAG, "Cannot start timer service for $action", error)
            }
        }
    }

    private data class Command(
        val action: String = ACTION_SYNC,
        val kind: TimerKind? = null,
        val config: String? = null,
        val startId: Int? = null
    )

    private data class Feedback(
        val session: TimerSession,
        val cue: TimerCue,
        val atElapsedMs: Long,
        val intervalBoundary: Boolean = false
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val commands = Channel<Command>(Channel.UNLIMITED)
    private val writes = Channel<suspend () -> Unit>(Channel.UNLIMITED)
    private val feedback = Channel<(TimerSignalGate) -> Unit>(Channel.UNLIMITED)
    private val live = mutableMapOf<TimerKind, TimerSession>()
    private lateinit var repository: TimerRepository
    private lateinit var scheduler: TimerScheduler
    private lateinit var signalStore: TimerSignalStore
    private var deadlineJob: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var awakeUntil: Long? = null
    private var lastStartId = 0

    override fun onCreate() {
        super.onCreate()
        TimerNotifications.createChannel(this)
        startForeground(TimerNotifications.ACTIVE_NOTIFICATION_ID, placeholder())
        repository = TimerRepository(ReminderDatabase.getInstance(applicationContext).timerDao())
        scheduler = TimerScheduler(applicationContext)
        signalStore = TimerSignalStore.get(applicationContext)
        wakeLock = getSystemService(PowerManager::class.java)
            ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "PocketHubTimer:deadline")
            ?.apply { setReferenceCounted(false) }

        scope.launch(Dispatchers.IO) {
            for (write in writes) reportFailure("Room write") { write() }
        }
        scope.launch(Dispatchers.IO) {
            reportFailure("audio preload") { TimerAudio.preload(applicationContext) }
            val gate = TimerSignalGate(PreferencesPlaybackStore(applicationContext))
            for (deliver in feedback) reportFailure("feedback") { deliver(gate) }
        }
        scope.launch {
            var restored = false
            for (command in commands) reportFailure(command.action) {
                if (command.startId != null) lastStartId = command.startId
                if (!restored) {
                    repository.sessionsNow().associateByTo(live) { it.kind }
                    restored = true
                }
                handle(command)
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val kind = TimerKind.entries.firstOrNull { it.id == intent?.getStringExtra(EXTRA_KIND) }
        commands.trySend(Command(intent?.action ?: ACTION_SYNC, kind, intent?.getStringExtra(EXTRA_CONFIG), startId))
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        scope.cancel()
        wakeLock?.let { if (it.isHeld) it.release() }
        super.onDestroy()
    }

    private fun handle(command: Command) {
        val now = SystemClock.elapsedRealtime()
        val wall = System.currentTimeMillis()
        val previous = live.values.toList()
        val cues = mutableListOf<Feedback>()
        val finished = mutableListOf<TimerSession>()
        val interrupted = mutableListOf<TimerKind>()
        if (command.action == ACTION_STOP_ALL || !PocketHubModule.isEnabled(this, PocketHubModule.TIMERS)) {
            live.clear()
            completedSessions.value = emptyMap()
            writes.trySend { repository.clearSessions() }
            TimerNotifications.cancelAll(this)
        } else {
            for (session in previous) {
                if (!TimerEngine.isAnchorValid(session.startedWallMs, session.startedElapsedMs, wall, now)) {
                    remove(session)
                    interrupted += session.kind
                    continue
                }
                val advance = TimerEngine.advance(session, now, wall)
                val boundary = advance.lastTransitionElapsedMs ?: continue
                val next = advance.session
                val complete = next.status == TimerStatus.FINISHED
                if (complete) {
                    remove(session)
                    finished += next
                    completedSessions.value += next.kind to next
                } else {
                    save(next)
                }
                if (TimerSignals.isDue(boundary, now)) {
                    TimerSignals.transitionCue(next.phase, complete)?.let { cues += Feedback(next, it, boundary, intervalBoundary = true) }
                }
            }

            val kind = command.kind
            val session = live[kind]
            when (command.action) {
                ACTION_START -> if (session == null && kind != null) {
                    val config = command.config?.let(TimerConfigCodec::decode)
                    if (config?.kind == kind) {
                        val started = TimerEngine.start(UUID.randomUUID().toString(), config, now, wall)
                        completedSessions.value -= kind
                        save(started)
                        TimerSignals.transitionCue(started.phase, false)?.let { cues += Feedback(started, it, now) }
                    }
                }
                ACTION_PAUSE -> if (session?.isRunning == true) save(TimerEngine.pause(session, now))
                ACTION_RESUME -> if (session?.status == TimerStatus.PAUSED) save(TimerEngine.resume(session, now))
                ACTION_RESET -> if (kind != null) {
                    session?.let(::remove)
                    completedSessions.value -= kind
                }
            }
        }

        // Publish before submitting cues or calling Android notification/alarm services.
        val active = live.values.toList()
        activeSessions.value = active
        for (session in active) {
            if (!warningsEnabled(session.kind)) continue
            val due = TimerSignals.warningTimes(session).firstOrNull { TimerSignals.isDue(it, now) }
            if (due != null) enqueueCue(Feedback(session, TimerCue.WARN, due))
        }
        cues.forEach(::enqueueCue)

        deadlineJob?.cancel()
        val nextEvent = active.mapNotNull {
            TimerAlarmPlanner.nextEventAt(it, now, warningsEnabled(it.kind))
        }.minOrNull()
        if (nextEvent != null) {
            deadlineJob = scope.launch {
                // Waking the process may have taken some of the delay already.
                while (true) {
                    val remaining = nextEvent - SystemClock.elapsedRealtime()
                    if (remaining <= 0L) break
                    delay(remaining)
                }
                commands.trySend(Command())
            }
        }

        updateWakeLock(TimerAlarmPlanner.awakeUntil(active, now, ::warningsEnabled))
        scheduler.scheduleNext(TimerAlarmPlanner.next(active, now, ::warningsEnabled))
        finished.forEach { TimerNotifications.showCompleted(this, it, wall) }
        if (interrupted.isNotEmpty()) TimerNotifications.showInterrupted(this, interrupted)
        if (active.isEmpty()) {
            // Give the final cue and Room write a chance to finish before teardown.
            val startId = lastStartId
            writes.trySend { feedback.trySend { stopSelfResult(startId) } }
        } else if (previous != active || command.startId != null) {
            TimerNotifications.showActive(this, active, now, wall)
        }
    }

    private fun warningsEnabled(kind: TimerKind): Boolean =
        TimerSignals.supportsWarnings(kind) && signalStore.settingsFor(kind).hasFeedback

    private fun save(session: TimerSession) {
        live[session.kind] = session
        writes.trySend { repository.saveSession(session) }
    }

    private fun remove(session: TimerSession) {
        live.remove(session.kind)
        writes.trySend { repository.deleteSession(session.id) }
    }

    private fun enqueueCue(event: Feedback) {
        feedback.trySend { gate -> play(event, gate) }
    }

    private fun play(event: Feedback, gate: TimerSignalGate) {
        fun stillCurrent(): Boolean {
            if (!TimerSignals.isDue(event.atElapsedMs, SystemClock.elapsedRealtime())) return false
            val session = event.session
            if (event.cue == TimerCue.COMPLETE) return completedSessions.value[session.kind] == session
            return activeSessions.value?.any { it == session && it.isRunning } == true
        }
        val kind = event.session.kind
        if (!stillCurrent() || !signalStore.settingsFor(kind).hasFeedback) return
        val slot = if (event.cue == TimerCue.WARN) "warn" else event.cue.name
        if (!gate.claim(TimerSignalGate.key(event.session.id, event.atElapsedMs, slot)) || !stillCurrent()) return
        Log.i(TAG, "CUE kind=${kind.id} id=${event.session.id} cue=${event.cue} at=${event.atElapsedMs} now=${SystemClock.elapsedRealtime()}")
        val settings = signalStore.settingsFor(kind)
        val optedIn = signalStore.tabataVoiceEnabled()
        val voice = if (event.cue == TimerCue.WARN) {
            TimerSignals.tabataVoice(event.session, event.atElapsedMs, optedIn, settings.soundEnabled)
        } else null
        val suppress = event.intervalBoundary && TimerSignals.tabataBoundarySoundSuppressed(kind, event.cue, optedIn)
        TimerFeedback.play(this, event.cue, settings.copy(soundEnabled = settings.soundEnabled && !suppress), voice)
    }

    private fun updateWakeLock(until: Long?) {
        val lock = wakeLock ?: return
        if (until == awakeUntil) return
        awakeUntil = until
        if (until != null) {
            val remaining = until - SystemClock.elapsedRealtime() + TimerSignals.MAX_CUE_LATENESS_MS
            if (remaining > 0L) lock.acquire(remaining)
        } else if (lock.isHeld) {
            lock.release()
        }
    }

    private inline fun reportFailure(operation: String, block: () -> Unit) {
        try {
            block()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Log.e(TAG, "Timer operation failed: $operation", error)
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
