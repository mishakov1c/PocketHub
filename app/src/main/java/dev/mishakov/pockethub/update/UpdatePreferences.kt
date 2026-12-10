package dev.mishakov.pockethub.update

import android.content.Context

internal class UpdatePreferences(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(
        "update_preferences", Context.MODE_PRIVATE)

    var automaticCheck: Boolean
        get() = prefs.getBoolean("automatic_check", true)
        set(value) { prefs.edit().putBoolean("automatic_check", value).apply() }

    var includeBeta: Boolean
        get() = prefs.getBoolean("include_beta", false)
        set(value) { prefs.edit().putBoolean("include_beta", value).apply() }
}
