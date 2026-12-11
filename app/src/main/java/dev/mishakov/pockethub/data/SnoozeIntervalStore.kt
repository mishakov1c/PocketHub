package dev.mishakov.pockethub.data

import android.content.Context
import android.content.SharedPreferences
import dev.mishakov.pockethub.model.SnoozeIntervals

/**
 * Device-local snooze intervals. The list is deliberately not part of the
 * backup or the sync journal: it describes the controls of this device only.
 */
class SnoozeIntervalStore private constructor(private val preferences: SharedPreferences) {
    companion object {
        private const val FILE = "pockethub-reminders"
        private const val KEY = "snooze-intervals"

        @Volatile private var instance: SnoozeIntervalStore? = null

        fun get(context: Context): SnoozeIntervalStore =
            instance ?: synchronized(this) {
                instance ?: SnoozeIntervalStore(
                    context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)
                ).also { instance = it }
            }
    }

    fun intervals(): List<Int> {
        val raw = preferences.getString(KEY, null)
            ?: return SnoozeIntervals.DEFAULTS
        return SnoozeIntervals.normalize(
            raw.split(',').mapNotNull { it.trim().toIntOrNull() }
        ).ifEmpty { SnoozeIntervals.DEFAULTS }
    }

    fun add(minutes: Int): Boolean {
        if (!SnoozeIntervals.isAcceptable(minutes)) return false
        val current = intervals()
        if (minutes in current) return false
        return save(current + minutes)
    }

    fun remove(minutes: Int): Boolean {
        val current = intervals()
        if (minutes !in current || current.size <= 1) return false
        return save(current - minutes)
    }

    fun restoreDefaults(): Boolean = save(SnoozeIntervals.DEFAULTS)

    internal fun save(values: Iterable<Int>): Boolean {
        val normalized = SnoozeIntervals.normalize(values)
        if (normalized.isEmpty()) return false
        return preferences.edit().putString(KEY, normalized.joinToString(",")).commit()
    }

    fun label(): String = intervals().joinToString(", ") + " мин"
}
