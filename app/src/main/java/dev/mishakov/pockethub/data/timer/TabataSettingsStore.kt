package dev.mishakov.pockethub.data.timer

import android.content.Context
import dev.mishakov.pockethub.model.timers.TabataConfig
import dev.mishakov.pockethub.model.timers.TimerConfig
import dev.mishakov.pockethub.model.timers.TimerConfigCodec

internal const val STANDARD_TABATA_ID = "@standard"

internal data class TabataSettings(
    val presetId: String = STANDARD_TABATA_ID,
    val config: TabataConfig = TabataConfig()
)

/** The next workout's settings are separate from both Room presets and running sessions. */
internal class TabataSettingsStore(context: Context) {
    private val preferences = context.getSharedPreferences("tabata_settings", Context.MODE_PRIVATE)

    fun load(): TabataSettings {
        val config = preferences.getString("config", null)?.let(TimerConfigCodec::decode) as? TimerConfig.Tabata
        val presetId = preferences.getString("preset", null) ?: STANDARD_TABATA_ID
        return TabataSettings(presetId, config?.values ?: TabataConfig())
    }

    fun save(settings: TabataSettings) {
        preferences.edit()
            .putString("preset", settings.presetId)
            .putString("config", TimerConfigCodec.encode(TimerConfig.Tabata(settings.config)))
            .apply()
    }
}
