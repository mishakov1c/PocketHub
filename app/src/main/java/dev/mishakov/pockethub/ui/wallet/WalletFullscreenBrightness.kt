package dev.mishakov.pockethub.ui.wallet

import android.view.ViewTreeObserver
import android.view.Window
import androidx.activity.compose.LocalActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner

/** Temporary, window-only lease. A pause or focus loss always restores the previous value. */
internal class WalletBrightnessLease(private val window: Window) {
    private var previous: Float? = null

    fun update(active: Boolean) {
        if (!active) return release()
        if (previous == null) {
            val params = window.attributes
            previous = params.screenBrightness
            params.screenBrightness = 1f
            window.attributes = params
        }
    }

    fun release() {
        val value = previous ?: return
        previous = null
        val params = window.attributes
        params.screenBrightness = value
        window.attributes = params
    }
}

@Composable
internal fun WalletFullscreenBrightness(enabled: Boolean) {
    val window = LocalActivity.current?.window
    val owner = LocalLifecycleOwner.current
    if (enabled && window != null) {
        DisposableEffect(window, owner) {
            val lease = WalletBrightnessLease(window)
            val lifecycle = owner.lifecycle
            val decor = window.decorView
            val tree = decor.viewTreeObserver
            fun update(focused: Boolean = decor.hasWindowFocus()) {
                lease.update(focused && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
            }
            val focus = ViewTreeObserver.OnWindowFocusChangeListener { focused -> update(focused) }
            val observer = LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_PAUSE || event == Lifecycle.Event.ON_STOP ||
                    event == Lifecycle.Event.ON_DESTROY) lease.release()
                else update()
            }
            tree.addOnWindowFocusChangeListener(focus)
            lifecycle.addObserver(observer)
            update()
            onDispose {
                lifecycle.removeObserver(observer)
                val registered = if (tree.isAlive) tree else decor.viewTreeObserver
                if (registered.isAlive) registered.removeOnWindowFocusChangeListener(focus)
                lease.release()
            }
        }
    }
}
