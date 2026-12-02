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
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ExperimentalGetImage
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.border
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size as GeoSize
import androidx.compose.ui.graphics.Color as UiColor
import androidx.compose.ui.graphics.drawscope.Stroke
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
    private var cameraRef: Camera? = null
    private var zoomed by mutableStateOf(false)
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
                    ScanFrame()
                    ZoomButton(
                        zoomed = zoomed,
                        onToggle = ::toggleZoom,
                        modifier = Modifier.align(Alignment.BottomCenter),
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
                val bound = camera.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis)
                cameraRef = bound
                zoomed = false
                softenExposure(bound)
            } catch (_: Exception) {
                finish()
            }
        }, mainExecutor)
    }

    /** 双击在 1× 和 2× 之间切换，靠数码变焦把屏幕上的码放大。 */
    private fun toggleZoom() {
        val camera = cameraRef ?: return
        zoomed = !zoomed
        val max = camera.cameraInfo.zoomState.value?.maxZoomRatio ?: 2f
        camera.cameraControl.setZoomRatio(if (zoomed) minOf(2f, max) else 1f)
    }

    /**
     * 仪表屏很亮时自动测光会把二维码打到过曝、黑白对比糊掉。
     * 统一压一档曝光补偿把高光细节拉回来；不支持补偿的机型直接跳过。
     */
    private fun softenExposure(camera: Camera) {
        val state = camera.cameraInfo.exposureState
        if (!state.isExposureCompensationSupported) return
        val step = state.exposureCompensationStep.toFloat()
        if (step <= 0f) return
        val wanted = Math.round(-EXPOSURE_EV / step)
        val range = state.exposureCompensationRange
        camera.cameraControl.setExposureCompensationIndex(wanted.coerceIn(range.lower, range.upper))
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

    /** 取景框：四周压暗、四角提亮。 */
    @Composable
    private fun ScanFrame() {
        Canvas(Modifier.fillMaxSize()) {
            val side = size.minDimension * 0.7f
            val left = (size.width - side) / 2f
            val top = (size.height - side) / 2f
            val right = left + side
            val bottom = top + side
            val scrim = UiColor.Black.copy(alpha = 0.5f)
            drawRect(scrim, Offset(0f, 0f), GeoSize(size.width, top))
            drawRect(scrim, Offset(0f, bottom), GeoSize(size.width, size.height - bottom))
            drawRect(scrim, Offset(0f, top), GeoSize(left, side))
            drawRect(scrim, Offset(right, top), GeoSize(size.width - right, side))

            drawRoundRect(
                color = UiColor.White.copy(alpha = 0.3f),
                topLeft = Offset(left, top),
                size = GeoSize(side, side),
                cornerRadius = CornerRadius(16.dp.toPx()),
                style = Stroke(1.dp.toPx()),
            )
            val arm = side * 0.16f
            val width = 3.5.dp.toPx()
            fun bracket(x: Float, y: Float, dx: Float, dy: Float) {
                drawLine(UiColor.White, Offset(x, y), Offset(x + dx * arm, y), strokeWidth = width)
                drawLine(UiColor.White, Offset(x, y), Offset(x, y + dy * arm), strokeWidth = width)
            }
            bracket(left, top, 1f, 1f)
            bracket(right, top, -1f, 1f)
            bracket(left, bottom, 1f, -1f)
            bracket(right, bottom, -1f, -1f)
        }
    }

    /** 底部倍率按钮：点一下在 1× 与 2× 之间切换。 */
    @Composable
    private fun ZoomButton(zoomed: Boolean, onToggle: () -> Unit, modifier: Modifier = Modifier) {
        Row(
            modifier.padding(bottom = 40.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Box(
                Modifier
                    .size(64.dp)
                    .background(UiColor.Black.copy(alpha = 0.55f), CircleShape)
                    .border(1.dp, UiColor.White.copy(alpha = 0.35f), CircleShape)
                    .clickable { onToggle() },
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    if (zoomed) "2×" else "1×",
                    color = UiColor.White,
                    style = MaterialTheme.typography.titleMedium,
                )
            }
            Box(
                Modifier
                    .align(Alignment.CenterVertically)
                    .background(UiColor.Black.copy(alpha = 0.45f), RoundedCornerShape(14.dp))
                    .padding(horizontal = 12.dp, vertical = 6.dp),
            ) {
                Text(
                    if (zoomed) "点一下恢复 1×" else "点一下放大 2×",
                    color = UiColor.White.copy(alpha = 0.8f),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
    }

    /** ML Kit 自带旋转与容错，比手工取 Y 平面再转置稳。 */
    private class QrAnalyzer(private val found: (String) -> Unit) : ImageAnalysis.Analyzer {
        private val scanner = BarcodeScanning.getClient(
            BarcodeScannerOptions.Builder().setBarcodeFormats(Barcode.FORMAT_QR_CODE).build(),
        )

        @ExperimentalGetImage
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
        /** 默认压一档曝光，治仪表亮屏过曝。 */
        private const val EXPOSURE_EV = 1
    }
}
