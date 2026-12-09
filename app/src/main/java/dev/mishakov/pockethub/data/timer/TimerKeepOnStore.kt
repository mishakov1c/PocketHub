package dev.mishakov.pockethub.data.timer

import android.content.Context
import android.content.SharedPreferences
import dev.mishakov.pockethub.model.timers.TimerKind
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * Per-timer "keep the screen on" preference. Tabata workouts are meant to be
 * followed from a distance, so it defaults to on; Pomodoro defaults to off.
 * The flag itself is applied only while the timer runs on a visible screen.
 */
class TimerKeepOnStore internal constructor(context: Context) {
    private val preferences: SharedPreferences =
        context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)
    private val state = MutableStateFlow(readAll())

    val settings: StateFlow<Map<TimerKind, Boolean>> = state.asStateFlow()

    fun enabledFor(kind: TimerKind): Boolean = state.value[kind] ?: defaultFor(kind)

    internal fun reload() { state.value = readAll() }

    fun setEnabled(kind: TimerKind, enabled: Boolean) {
        preferences.edit().putBoolean(kind.id, enabled).apply()
        state.update { it + (kind to enabled) }
    }

    private fun readAll(): Map<TimerKind, Boolean> =
        TimerKind.entries.associateWith { kind ->
            preferences.getBoolean(kind.id, defaultFor(kind))
        }

    companion object {
        private const val FILE = "pockethub-timer-keep-on"

        /** A missing preference keeps each timer's agreed default, including for existing users. */
        fun defaultFor(kind: TimerKind): Boolean = kind == TimerKind.TABATA

        @Volatile private var instance: TimerKeepOnStore? = null

        fun get(context: Context): TimerKeepOnStore =
            instance ?: synchronized(this) {
                instance ?: TimerKeepOnStore(context).also { instance = it }
            }
    }
}
