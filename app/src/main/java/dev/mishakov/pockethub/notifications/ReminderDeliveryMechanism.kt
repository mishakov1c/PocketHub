package dev.mishakov.pockethub.notifications

import android.content.Context

/**
 * Temporary diagnostic A/B switch for the alarm delivery mechanism. It is stored
 * in SharedPreferences so both mechanisms can be compared on one installation
 * without rebuilding the app. This is not a product setting: it will be removed
 * or replaced after the comparative tests.
 */
enum class ReminderDeliveryMechanism(val key: String, val title: String) {
    EXACT_ALLOW_WHILE_IDLE("exact", "setExactAndAllowWhileIdle"),
    ALARM_CLOCK("alarmClock", "setAlarmClock");

    companion object {
        private const val PREFS = "pockethub-diagnostic"
        private const val KEY = "delivery-mechanism"

        fun current(context: Context): ReminderDeliveryMechanism {
            val key = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, null)
            return entries.firstOrNull { it.key == key } ?: EXACT_ALLOW_WHILE_IDLE
        }

        fun select(context: Context, mechanism: ReminderDeliveryMechanism) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY, mechanism.key)
                .apply()
        }
    }
}
