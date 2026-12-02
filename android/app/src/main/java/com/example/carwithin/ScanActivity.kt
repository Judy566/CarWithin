package com.example.carwithin

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Size
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color as UiColor
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.google.mlkit.vision.barcode.BarcodeScannerOptions
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.common.InputImage
import java.util.concurrent.Executor
import java.util.concurrent.Executors

/** 扫一扫春风仪表二维码，取链接里的 ssid / pwd 直接登记 Wi-Fi。 */
class ScanActivity : ComponentActivity() {
    private var provider: ProcessCameraProvider? = null
    private var granted by mutableStateOf(false)
    private val scanExecutor = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private val mainExecutor = Executor { command -> main.post(command) }
    private var finished = false

    private val cameraPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { allowed ->
        granted = allowed
        if (!allowed) finish()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        granted = checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        if (!granted) cameraPermission.launch(Manifest.permission.CAMERA)
        setContent {
            Box(Modifier.fillMaxSize().background(UiColor.Black)) {
                if (granted) {
                    AndroidView(
                        modifier = Modifier.fillMaxSize(),
                        factory = { context ->
                            PreviewView(context).also { view -> start(view) }
                        },
                    )
                }
                Column(
                    Modifier.align(Alignment.TopCenter).statusBarsPadding().fillMaxWidth().padding(24.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text("扫仪表二维码", color = UiColor.White, style = MaterialTheme.typography.titleLarge)
                    Text(
                        if (granted) "把仪表屏幕上的二维码放进取景框，识别后自动记住 Wi-Fi。"
                        else "需要相机权限才能扫码。",
                        color = UiColor(0xFFB8C4E0), style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        }
    }

    private fun start(view: PreviewView) {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            try {
                val camera = future.get()
                provider = camera
                val preview = Preview.Builder().build().also { it.setSurfaceProvider(view.surfaceProvider) }
                // 默认分析分辨率只有 640×480，仪表上这块码会被压到几十像素，必须提到 1080p 才解得开。
                val analysis = ImageAnalysis.Builder()
                    .setResolutionSelector(
                        ResolutionSelector.Builder()
                            .setResolutionStrategy(
                                ResolutionStrategy(
                                    Size(1920, 1080),
                                    ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER,
                                ),
                            )
                            .build(),
                    )
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .build()
                    .also { it.setAnalyzer(scanExecutor, QrAnalyzer(::deliver)) }
                camera.unbindAll()
                camera.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis)
            } catch (_: Exception) {
                finish()
            }
        }, mainExecutor)
    }

    private fun deliver(text: String) {
        main.post {
            if (finished) return@post
            finished = true
            setResult(RESULT_OK, Intent().putExtra(EXTRA_TEXT, text))
            finish()
        }
    }

    override fun onDestroy() {
        provider?.unbindAll()
        scanExecutor.shutdown()
        super.onDestroy()
    }

    /** ML Kit 自带旋转与容错，比手工取 Y 平面再转置稳。 */
    private class QrAnalyzer(private val found: (String) -> Unit) : ImageAnalysis.Analyzer {
        private val scanner = BarcodeScanning.getClient(
            BarcodeScannerOptions.Builder().setBarcodeFormats(Barcode.FORMAT_QR_CODE).build(),
        )

        override fun analyze(image: ImageProxy) {
            val media = image.image
            if (media == null) {
                image.close()
                return
            }
            val input = InputImage.fromMediaImage(media, image.imageInfo.rotationDegrees)
            scanner.process(input)
                .addOnSuccessListener { codes ->
                    codes.firstOrNull()?.rawValue?.takeIf { it.isNotBlank() }?.let(found)
                }
                .addOnCompleteListener { image.close() }
        }
    }

    companion object {
        const val EXTRA_TEXT = "scan_text"
    }
}
