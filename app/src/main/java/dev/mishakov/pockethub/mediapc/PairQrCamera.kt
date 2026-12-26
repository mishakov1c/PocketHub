package dev.mishakov.pockethub.mediapc

import android.os.SystemClock
import android.util.Size
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.google.zxing.BinaryBitmap
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import dev.mishakov.pockethub.wallet.lumaPlane
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/** Foreground one-shot QR reader; never routes a pairing token through wallet records. */
@Composable
internal fun PairQrCamera(modifier:Modifier,onCode:(String)->Unit,onError:()->Unit) {
    val context=LocalContext.current
    val owner=LocalLifecycleOwner.current
    val result by rememberUpdatedState(onCode)
    val error by rememberUpdatedState(onError)
    val view=remember(context){PreviewView(context).apply {implementationMode=PreviewView.ImplementationMode.COMPATIBLE}}
    AndroidView(factory={view},modifier=modifier)
    DisposableEffect(owner,view) {
        val worker=Executors.newSingleThreadExecutor()
        val ui=ContextCompat.getMainExecutor(context)
        val active=AtomicBoolean(true)
        val preview=Preview.Builder().build()
        @Suppress("DEPRECATION")
        val analysis=ImageAnalysis.Builder().setTargetResolution(Size(1280,720)).setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST).build()
        var provider:ProcessCameraProvider?=null
        fun fail(){if(active.compareAndSet(true,false))error()}
        try {
            val future=ProcessCameraProvider.getInstance(context)
            future.addListener({
                if(!active.get())return@addListener
                try {
                    val p=future.get();provider=p
                    val selector=if(p.hasCamera(CameraSelector.DEFAULT_BACK_CAMERA))CameraSelector.DEFAULT_BACK_CAMERA else CameraSelector.DEFAULT_FRONT_CAMERA
                    preview.setSurfaceProvider(view.surfaceProvider)
                    var last=-1000L
                    analysis.setAnalyzer(worker){frame->
                        try {
                            val now=SystemClock.elapsedRealtime()
                            if(active.get()&&now-last>=200) {
                                last=now
                                val plane=frame.planes[0]
                                val y=lumaPlane(plane.buffer,frame.width,frame.height,plane.rowStride,plane.pixelStride)
                                val src=PlanarYUVLuminanceSource(y,frame.width,frame.height,0,0,frame.width,frame.height,false)
                                val raw=QRCodeReader().decode(BinaryBitmap(HybridBinarizer(src))).text
                                if(runCatching{MediaPcProtocol.parseQr(raw)}.isSuccess)ui.execute{if(active.compareAndSet(true,false))result(raw)}
                            }
                        }catch(_:Exception){}finally{frame.close()}
                    }
                    p.bindToLifecycle(owner,selector,preview,analysis)
                }catch(_:Exception){fail()}
            },ui)
        }catch(_:Exception){fail()}
        onDispose {active.set(false);analysis.clearAnalyzer();provider?.unbind(preview,analysis);worker.shutdown()}
    }
}
