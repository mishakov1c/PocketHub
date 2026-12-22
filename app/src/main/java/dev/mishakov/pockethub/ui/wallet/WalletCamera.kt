package dev.mishakov.pockethub.ui.wallet

import android.os.SystemClock
import android.util.Size
import androidx.camera.core.CameraSelector
import androidx.camera.core.CameraState
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.Observer
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.mishakov.pockethub.wallet.UnsupportedCode
import dev.mishakov.pockethub.wallet.WalletCode
import dev.mishakov.pockethub.wallet.decodeCode
import dev.mishakov.pockethub.wallet.lumaPlane
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/** Bound only while this screen is visible. No ImageCapture, gallery write, or camera service. */
@Composable
internal fun WalletCamera(
    modifier: Modifier,
    onCode: (WalletCode) -> Unit,
    onError: (String) -> Unit
) {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val deliver by rememberUpdatedState(onCode)
    val fail by rememberUpdatedState(onError)
    val view = remember(context) {
        PreviewView(context).also {
            it.implementationMode = PreviewView.ImplementationMode.COMPATIBLE
            it.scaleType = PreviewView.ScaleType.FIT_CENTER
        }
    }
    AndroidView(factory = { view }, modifier = modifier)
    DisposableEffect(owner, view) {
        val ui = ContextCompat.getMainExecutor(context)
        val worker = Executors.newSingleThreadExecutor()
        val active = AtomicBoolean(true)
        val preview = Preview.Builder().build()
        @Suppress("DEPRECATION")
        val analysis = ImageAnalysis.Builder().setTargetResolution(Size(1280, 720))
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST).build()
        var cleanup: (() -> Unit)? = null
        val unavailable = "Камера недоступна. Выберите изображение или попробуйте ещё раз."
        fun finish(action: () -> Unit) {
            if (owner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) &&
                active.compareAndSet(true, false)) action()
        }
        try {
            val provider = ProcessCameraProvider.getInstance(context)
            provider.addListener({
                if (!active.get()) return@addListener
                try {
                    val cameras = provider.get()
                    val selector = if (cameras.hasCamera(CameraSelector.DEFAULT_BACK_CAMERA))
                        CameraSelector.DEFAULT_BACK_CAMERA else CameraSelector.DEFAULT_FRONT_CAMERA
                    preview.setSurfaceProvider(view.surfaceProvider)
                    var last = -1000L
                    analysis.setAnalyzer(worker) { frame ->
                        try {
                            val now = SystemClock.elapsedRealtime()
                            if (active.get() && now - last >= 200) {
                                last = now
                                val plane = frame.planes[0]
                                val y = lumaPlane(plane.buffer, frame.width, frame.height,
                                    plane.rowStride, plane.pixelStride)
                                val code = decodeCode(y, frame.width, frame.height, thorough = false)
                                if (code != null) ui.execute { finish { deliver(code) } }
                            }
                        } catch (_: UnsupportedCode) {
                            ui.execute { finish { fail(UNSUPPORTED_CODE) } }
                        } catch (_: Exception) {
                            // A blurry or truncated frame is not a camera failure. Try the next one.
                        } finally {
                            frame.close()
                        }
                    }
                    val state = cameras.bindToLifecycle(owner, selector, preview, analysis).cameraInfo.cameraState
                    val observer = Observer<CameraState> { status ->
                        if (status.error != null) finish { fail(unavailable) }
                    }
                    cleanup = {
                        state.removeObserver(observer)
                        cameras.unbind(preview, analysis)
                    }
                    state.observe(owner, observer)
                } catch (_: Exception) {
                    if (active.compareAndSet(true, false)) fail(unavailable)
                }
            }, ui)
        } catch (_: Exception) {
            if (active.compareAndSet(true, false)) fail(unavailable)
        }
        onDispose {
            active.set(false)
            analysis.clearAnalyzer()
            cleanup?.invoke()
            worker.shutdown()
        }
    }
}
