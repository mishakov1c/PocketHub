package dev.mishakov.pockethub.modules

import android.content.Context

/**
 * Built-in, toggleable modules. There is no external plugin system: modules are
 * compiled into the app and only their availability can be switched. Disabling
 * a module never deletes its data; background work of a disabled module must be
 * gated by [isEnabled].
 */
enum class PocketHubModule(val id: String, val title: String, val core: Boolean) {
    REMINDERS("reminders", "Напоминания", true),
    TIMERS("timers", "Таймеры", false),
    WORKOUT("workout", "Дневник тренировок", false),
    WALLET("wallet", "Кошелёк", false),
    SHOPPING("shopping", "Списки покупок", false);

    companion object {
        private const val PREFS = "pockethub-modules"
        private const val KEY_PREFIX = "enabled-"

        fun isEnabled(context: Context, module: PocketHubModule): Boolean {
            if (module.core) return true
            // Non-core modules are disabled for new profiles; an explicit saved
            // choice of the user always wins.
            return preferences(context).getBoolean(KEY_PREFIX + module.id, false)
        }

        fun setEnabled(context: Context, module: PocketHubModule, enabled: Boolean) {
            if (module.core) return
            preferences(context).edit().putBoolean(KEY_PREFIX + module.id, enabled).apply()
            if (module == WALLET) dev.mishakov.pockethub.wallet.WalletTransferJob.restore(context.applicationContext)
        }

        private fun preferences(context: Context) =
            context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    }
}
