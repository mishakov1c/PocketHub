package dev.mishakov.pockethub.data.timer

import android.content.Context
import android.content.SharedPreferences
import dev.mishakov.pockethub.model.timers.TimerKind
import dev.mishakov.pockethub.model.timers.TimerSignalSettings
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * Per-timer sound and vibration preferences. They are read at playback time, so a
 * change applies to a running session immediately. Kept in SharedPreferences
 * because this is UI preference, not timer history.
 */
class TimerSignalStore internal constructor(context: Context) {
    private val preferences: SharedPreferences =
        context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)
    private val state = MutableStateFlow(readAll())

    val settings: StateFlow<Map<TimerKind, TimerSignalSettings>> = state.asStateFlow()

    fun settingsFor(kind: TimerKind): TimerSignalSettings =
        state.value[kind] ?: TimerSignalSettings()

    fun tabataVoiceEnabled(): Boolean = preferences.getBoolean("tabata-voice-ru", false)

    fun setTabataVoiceEnabled(enabled: Boolean) {
        preferences.edit().putBoolean("tabata-voice-ru", enabled).apply()
    }

    fun all(): Map<TimerKind, TimerSignalSettings> = state.value

    internal fun reload() { state.value = readAll() }

    internal fun volumeChannel(): TimerVolumeChannel =
        TimerVolumeChannel.entries.firstOrNull { it.key == preferences.getString(VOLUME_CHANNEL, null) }
            ?: TimerVolumeChannel.ALARM

    internal fun setVolumeChannel(channel: TimerVolumeChannel) {
        preferences.edit().putString(VOLUME_CHANNEL, channel.key).apply()
    }

    fun setSoundEnabled(kind: TimerKind, enabled: Boolean) =
        update(kind) { copy(soundEnabled = enabled) }

    fun setVibrationEnabled(kind: TimerKind, enabled: Boolean) =
        update(kind) { copy(vibrationEnabled = enabled) }

    private fun update(kind: TimerKind, change: TimerSignalSettings.() -> TimerSignalSettings) {
        val next = settingsFor(kind).change()
        preferences.edit()
            .putBoolean(key(kind, SOUND), next.soundEnabled)
            .putBoolean(key(kind, VIBRATION), next.vibrationEnabled)
            .apply()
        state.update { it + (kind to next) }
    }

    private fun readAll(): Map<TimerKind, TimerSignalSettings> =
        TimerKind.entries.associateWith { kind ->
            TimerSignalSettings(
                // Absent preference means default-on, including for existing users.
                soundEnabled = preferences.getBoolean(key(kind, SOUND), true),
                vibrationEnabled = preferences.getBoolean(key(kind, VIBRATION), true)
            )
        }

    private fun key(kind: TimerKind, field: String) = "${kind.id}-$field"

    companion object {
        private const val FILE = "pockethub-timer-signals"
        private const val SOUND = "sound"
        private const val VIBRATION = "vibration"
        private const val VOLUME_CHANNEL = "volume-channel"

        @Volatile private var instance: TimerSignalStore? = null

        fun get(context: Context): TimerSignalStore =
            instance ?: synchronized(this) {
                instance ?: TimerSignalStore(context).also { instance = it }
            }
    }
}

internal enum class TimerVolumeChannel(val key: String, val title: String) {
    ALARM("alarm", "Будильник"),
    MEDIA("media", "Мультимедиа")
}

/** Tiny abstraction so duplicate suppression is unit-testable without Android. */
interface SignalPlaybackStore {
    fun read(key: String): Long?
    fun write(key: String, value: Long)
    fun remove(key: String)
    fun keys(): Set<String>
}

/**
 * Cross-delivery guard: the same boundary or warning slot is never played twice,
 * even if an alarm is broadcast twice. Records are pruned by age.
 */
class TimerSignalGate(
    private val store: SignalPlaybackStore,
    private val wallClock: () -> Long = System::currentTimeMillis,
    private val windowMs: Long = 60_000L
) {
    fun claim(key: String): Boolean {
        val now = wallClock()
        val previous = store.read(key)
        if (previous != null && now - previous in 0..windowMs) return false
        store.write(key, now)
        prune(now)
        return true
    }

    fun reset() {
        store.keys().filter { it.startsWith(KEY_PREFIX) }.forEach(store::remove)
    }

    private fun prune(now: Long) {
        store.keys()
            .filter { it.startsWith(KEY_PREFIX) }
            .forEach { key -> store.read(key)?.let { if (now - it > windowMs) store.remove(key) } }
    }

    companion object {
        const val KEY_PREFIX = "played:"
        fun key(sessionId: String, boundaryElapsedMs: Long, slot: String = "transition"): String =
            "$KEY_PREFIX$sessionId:$boundaryElapsedMs:$slot"
    }
}
