package dev.mishakov.pockethub.data.timer

import android.content.Context
import android.content.SharedPreferences

/** SharedPreferences-backed storage for [TimerSignalGate]. */
class PreferencesPlaybackStore(context: Context) : SignalPlaybackStore {
    private val preferences: SharedPreferences =
        context.applicationContext.getSharedPreferences("pockethub-timer-played", Context.MODE_PRIVATE)

    override fun read(key: String): Long? =
        if (preferences.contains(key)) preferences.getLong(key, 0L) else null

    override fun write(key: String, value: Long) {
        preferences.edit().putLong(key, value).apply()
    }

    override fun remove(key: String) {
        preferences.edit().remove(key).apply()
    }

    override fun keys(): Set<String> = preferences.all.keys.toSet()
}
