package dev.mishakov.pockethub.ui.wallet

import android.view.Window
import android.view.WindowManager.LayoutParams.FLAG_SECURE
import androidx.activity.compose.LocalActivity
import androidx.annotation.MainThread
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import java.util.WeakHashMap

/** Coordinates secure regions sharing an Activity window, without undoing an existing flag. */
internal object WalletWindowProtection {
    private class Requests(val setByUs: Boolean, var count: Int = 0)
    private val active = WeakHashMap<Window, Requests>()

    @MainThread
    fun acquire(window: Window): AutoCloseable {
        val requests = active.getOrPut(window) {
            val setByUs = window.attributes.flags and FLAG_SECURE == 0
            if (setByUs) window.addFlags(FLAG_SECURE)
            Requests(setByUs)
        }
        requests.count++
        var released = false
        return AutoCloseable {
            if (!released) {
                released = true
                requests.count--
                if (requests.count == 0) {
                    active.remove(window)
                    if (requests.setByUs) window.clearFlags(FLAG_SECURE)
                }
            }
        }
    }
}

@Composable
internal fun ProtectWalletWindow(required: Boolean) {
    val window = LocalActivity.current?.window
    if (required && window != null) {
        DisposableEffect(window) {
            val protection = WalletWindowProtection.acquire(window)
            onDispose { protection.close() }
        }
    }
}
