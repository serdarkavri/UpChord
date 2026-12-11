package com.music.bitchord.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.google.zxing.BinaryBitmap
import com.google.zxing.MultiFormatReader
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.HybridBinarizer
import java.util.concurrent.Executors

/**
 * Reads one QR code — a Listen Together invite, or the same link a friend
 * shared — with the camera, and hands the text back to the caller.
 *
 * The decode runs on a single analysis thread over the camera's Y plane, the
 * only plane ZXing needs, and the first successful read closes the screen: a
 * QR is a one-shot action here, not a scanner to keep pointing.
 */
class QrScanActivity : ComponentActivity() {

    companion object {
        const val EXTRA_RESULT = "com.music.bitchord.QR_RESULT"
    }

    private var granted by mutableStateOf(false)

    @Volatile
    private var delivered = false

    private val requestPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { allowed ->
        granted = allowed
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        granted = ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        if (!granted) requestPermission.launch(Manifest.permission.CAMERA)

        setContent {
            MaterialTheme {
                Box(Modifier.fillMaxSize().background(Color.Black)) {
                    if (granted) {
                        Scanner(onDecoded = ::deliver)
                    } else {
                        Column(
                            modifier = Modifier.align(Alignment.Center).padding(32.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Text(
                                text = "Camera access is needed to read a QR code.",
                                color = Color.White,
                                textAlign = TextAlign.Center,
                            )
                            TextButton(onClick = { requestPermission.launch(Manifest.permission.CAMERA) }) {
                                Text("Allow camera")
                            }
                        }
                    }
                }
            }
        }
    }

    private fun deliver(text: String) {
        // Off the analysis thread, and only once: the camera keeps producing
        // frames for as long as the window is up.
        if (delivered) return
        delivered = true
        runOnUiThread {
            setResult(RESULT_OK, Intent().putExtra(EXTRA_RESULT, text))
            finish()
        }
    }
}

@Composable
private fun Scanner(onDecoded: (String) -> Unit) {
    val lifecycleOwner = LocalLifecycleOwner.current
    Box(Modifier.fillMaxSize()) {
        AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { viewContext ->
                val previewView = PreviewView(viewContext)
                val analysisExecutor = Executors.newSingleThreadExecutor { runnable ->
                    Thread(runnable, "qr-analysis").apply { isDaemon = true }
                }
                val providerFuture = ProcessCameraProvider.getInstance(viewContext)
                providerFuture.addListener(
                    {
                        val provider = providerFuture.get()
                        val preview = Preview.Builder().build()
                        preview.setSurfaceProvider(previewView.surfaceProvider)
                        val analysis = ImageAnalysis.Builder()
                            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                            .build()
                        analysis.setAnalyzer(analysisExecutor) { image ->
                            val text = runCatching { decodeQr(image) }.getOrNull()
                            image.close()
                            if (text != null) onDecoded(text)
                        }
                        provider.unbindAll()
                        provider.bindToLifecycle(
                            lifecycleOwner,
                            CameraSelector.DEFAULT_BACK_CAMERA,
                            preview,
                            analysis,
                        )
                    },
                    ContextCompat.getMainExecutor(viewContext),
                )
                previewView
            },
        )
        // A frame, so there is something to aim with.
        Canvas(Modifier.align(Alignment.Center).size(240.dp)) {
            drawRect(
                color = Color.White,
                topLeft = Offset.Zero,
                size = Size(size.width, size.height),
                style = Stroke(width = 3.dp.toPx()),
            )
        }
        Text(
            text = "Point the camera at a QR code",
            color = Color.White,
            modifier = Modifier.align(Alignment.BottomCenter).padding(32.dp),
        )
    }
}

/** ZXing over the camera's Y plane: luminance, exactly what it expects. */
private fun decodeQr(image: ImageProxy): String? {
    val plane = image.planes.firstOrNull() ?: return null
    val width = image.width
    val height = image.height
    val rowStride = plane.rowStride
    val buffer = plane.buffer
    val luminance = ByteArray(width * height)
    for (row in 0 until height) {
        buffer.position(row * rowStride)
        buffer.get(luminance, row * width, width)
    }
    val source = PlanarYUVLuminanceSource(luminance, width, height, 0, 0, width, height, false)
    val bitmap = BinaryBitmap(HybridBinarizer(source))
    return runCatching { MultiFormatReader().decodeWithState(bitmap).text }
        .onFailure { Log.d("QrScan", "no code in frame: ${it.message}") }
        .getOrNull()
}
