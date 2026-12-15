package dev.mishakov.pockethub.sync

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.PowerManager
import androidx.core.content.ContextCompat

/**
 * A registered-only hint, not a wakeup source. Never start a network request inside
 * the receiver or keep the process alive. Persisted jobs also work without this hint.
 */
internal class SyncWindow : BroadcastReceiver() {
    enum class Signal { SCREEN_ON, IDLE_EXIT, LIGHT_IDLE_EXIT, NETWORK }

    fun register(context: Context) {
        val filter = IntentFilter(Intent.ACTION_SCREEN_ON).apply {
            addAction(PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED)
            if (Build.VERSION.SDK_INT >= 33) addAction(PowerManager.ACTION_DEVICE_LIGHT_IDLE_MODE_CHANGED)
        }
        ContextCompat.registerReceiver(context, this, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    override fun onReceive(context: Context, intent: Intent) {
        val power = context.getSystemService(PowerManager::class.java)
        val signal = opportunity(
            intent.action, power.isInteractive, power.isDeviceIdleMode,
            Build.VERSION.SDK_INT >= 33 && power.isDeviceLightIdleMode
        ) ?: return
        ReminderSyncJob.requestCatchUp(context.applicationContext, signal)
    }

    // Ignore entering idle, overlapping idle modes, and stale queued screen broadcasts.
    internal fun opportunity(action: String?, interactive: Boolean, idle: Boolean, lightIdle: Boolean): Signal? {
        if (idle || lightIdle) return null
        return when (action) {
            Intent.ACTION_SCREEN_ON -> Signal.SCREEN_ON.takeIf { interactive }
            PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED -> Signal.IDLE_EXIT
            PowerManager.ACTION_DEVICE_LIGHT_IDLE_MODE_CHANGED ->
                Signal.LIGHT_IDLE_EXIT.takeIf { Build.VERSION.SDK_INT >= 33 }
            else -> null
        }
    }
}
