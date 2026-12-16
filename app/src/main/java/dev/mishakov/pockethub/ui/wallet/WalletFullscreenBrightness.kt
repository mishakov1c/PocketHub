package dev.mishakov.pockethub.ui.wallet

import android.view.ViewTreeObserver
import android.view.Window
import androidx.activity.compose.LocalActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner

/** Temporary, window-only lease. A pause or focus loss always restores the previous value. */
internal class WalletBrightnessLease(private val window: Window) {
    private var previous: Float? = null
    private var enabled = false
    private var visible = false

    fun setEnabled(value: Boolean) {
        enabled = value
        update()
    }

    fun setVisible(value: Boolean) {
        visible = value
        update()
    }

    private fun update() {
        if (!enabled || !visible) return release()
        if (previous == null) {
            val params = window.attributes
            previous = params.screenBrightness
            params.screenBrightness = 1f
            window.attributes = params
        }
    }

    private fun release() {
        val value = previous ?: return
        previous = null
        val params = window.attributes
        params.screenBrightness = value
        window.attributes = params
    }
}

@Composable
internal fun WalletFullscreenBrightness(enabled: Boolean): (Boolean) -> Unit {
    val window = LocalActivity.current?.window
    val owner = LocalLifecycleOwner.current
    val lease = remember(window) { window?.let(::WalletBrightnessLease) }
    SideEffect { lease?.setEnabled(enabled) }
    if (window != null && lease != null) {
        DisposableEffect(window, owner, lease) {
            val lifecycle = owner.lifecycle
            val decor = window.decorView
            val tree = decor.viewTreeObserver
            fun update(focused: Boolean = decor.hasWindowFocus()) {
                lease.setVisible(focused && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
            }
            val focus = ViewTreeObserver.OnWindowFocusChangeListener { focused -> update(focused) }
            val observer = LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_PAUSE || event == Lifecycle.Event.ON_STOP ||
                    event == Lifecycle.Event.ON_DESTROY) lease.setVisible(false)
                else update()
            }
            tree.addOnWindowFocusChangeListener(focus)
            lifecycle.addObserver(observer)
            update()
            onDispose {
                lifecycle.removeObserver(observer)
                val registered = if (tree.isAlive) tree else decor.viewTreeObserver
                if (registered.isAlive) registered.removeOnWindowFocusChangeListener(focus)
                lease.setVisible(false)
            }
        }
    }
    // Change the window in the click callback, not one composition later.
    return { lease?.setEnabled(it) }
}
