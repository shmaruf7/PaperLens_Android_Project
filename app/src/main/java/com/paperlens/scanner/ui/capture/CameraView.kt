package com.paperlens.scanner.ui.capture

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import android.view.MotionEvent
import android.view.Surface
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.AspectRatio
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.lifecycle.awaitInstance
import androidx.camera.view.PreviewView
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.paperlens.scanner.util.ShareUtils
import com.paperlens.scanner.util.findActivity
import kotlinx.coroutines.CancellationException
import java.io.File
import java.util.concurrent.Executors

/** What a capture screen needs from the camera. */
class CameraHandle {
    internal var capture: ImageCapture? = null
    internal var camera by mutableStateOf<Camera?>(null)
    val ready: Boolean get() = camera != null
    val hasTorch: Boolean get() = camera?.cameraInfo?.hasFlashUnit() == true

    fun setTorch(on: Boolean) { camera?.cameraControl?.enableTorch(on) }

    /** Takes a full-quality photo into [file]. Callbacks run on the main thread. */
    fun takePhoto(context: Context, file: File, onSaved: (File) -> Unit, onError: (String) -> Unit) {
        val c = capture ?: return onError("The camera isn't ready yet")
        file.parentFile?.mkdirs()
        c.takePicture(
            ImageCapture.OutputFileOptions.Builder(file).build(),
            ContextCompat.getMainExecutor(context),
            object : ImageCapture.OnImageSavedCallback {
                override fun onImageSaved(result: ImageCapture.OutputFileResults) = onSaved(file)
                override fun onError(e: ImageCaptureException) { file.delete(); onError("Couldn't take the photo: ${e.message}") }
            },
        )
    }
}

/**
 * Live preview. Preview and photo both use the 4:3 sensor shape, so give this a 3:4 box (4:3 in
 * landscape): a position in the box is then the same position in the photo.
 */
@Composable
fun CameraView(
    handle: CameraHandle,
    modifier: Modifier = Modifier,
    onError: (String) -> Unit,
    /** Tiny brightness image of each frame, on a background thread. */
    onFrame: ((IntArray, Long) -> Unit)? = null,
) {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val currentOnFrame by rememberUpdatedState(onFrame)
    val currentOnError by rememberUpdatedState(onError)
    val previewView = remember { PreviewView(context).apply { scaleType = PreviewView.ScaleType.FIT_CENTER } }
    val analysisThread = remember { Executors.newSingleThreadExecutor() }
    DisposableEffect(Unit) { onDispose { analysisThread.shutdown() } }

    LaunchedEffect(owner) {
        var provider: ProcessCameraProvider? = null
        try {
            provider = ProcessCameraProvider.awaitInstance(context)
            @Suppress("DEPRECATION")
            val rotation = context.findActivity()?.windowManager?.defaultDisplay?.rotation ?: Surface.ROTATION_0
            val shape = ResolutionSelector.Builder()
                .setAspectRatioStrategy(AspectRatioStrategy(AspectRatio.RATIO_4_3, AspectRatioStrategy.FALLBACK_RULE_AUTO))
                .build()
            val preview = Preview.Builder().setResolutionSelector(shape).setTargetRotation(rotation).build()
                .also { it.surfaceProvider = previewView.surfaceProvider }
            val capture = ImageCapture.Builder().setResolutionSelector(shape).setTargetRotation(rotation)
                .setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY).build()
            val analysis = ImageAnalysis.Builder().setResolutionSelector(shape)
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST).build()
            analysis.setAnalyzer(analysisThread) { image ->
                image.use { img -> currentOnFrame?.invoke(tinyFrame(img), img.imageInfo.timestamp / 1_000_000) }
            }
            val selector = if (provider.hasCamera(CameraSelector.DEFAULT_BACK_CAMERA)) CameraSelector.DEFAULT_BACK_CAMERA
            else CameraSelector.DEFAULT_FRONT_CAMERA
            provider.unbindAll()
            handle.camera = provider.bindToLifecycle(owner, selector, preview, capture, analysis)
            handle.capture = capture
            kotlinx.coroutines.awaitCancellation()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            currentOnError("The camera couldn't start: ${e.message}")
        } finally {
            handle.capture = null
            handle.camera = null
            provider?.unbindAll()
        }
    }

    AndroidView(
        factory = {
            previewView.apply {
                // tap to focus
                setOnTouchListener { v, event ->
                    if (event.action == MotionEvent.ACTION_UP) {
                        v.performClick()
                        val point = meteringPointFactory.createPoint(event.x, event.y)
                        handle.camera?.cameraControl?.startFocusAndMetering(FocusMeteringAction.Builder(point).build())
                    }
                    true
                }
            }
        },
        modifier = modifier,
    )
}

/** 64 x 48 samples of the brightness plane. */
private fun tinyFrame(image: ImageProxy): IntArray {
    val plane = image.planes[0]
    val buffer = plane.buffer
    val out = IntArray(64 * 48)
    for (y in 0 until 48) for (x in 0 until 64) {
        val px = x * (image.width - 1) / 63; val py = y * (image.height - 1) / 47
        out[y * 64 + x] = buffer.get(py * plane.rowStride + px * plane.pixelStride).toInt() and 0xFF
    }
    return out
}

/** Shows [content] once the camera may be used, and otherwise asks for permission. */
@Composable
fun CameraPermissionGate(onBack: () -> Unit, content: @Composable () -> Unit) {
    val context = LocalContext.current
    fun check() = ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
    var granted by remember { mutableStateOf(check()) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted = it }
    LaunchedEffect(Unit) { if (!granted) launcher.launch(Manifest.permission.CAMERA) }
    LifecycleResumeEffect(Unit) { granted = check(); onPauseOrDispose { } } // back from system settings
    if (granted) {
        content()
        return
    }
    Column(
        Modifier.fillMaxSize().padding(32.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text("Allow the camera to scan ID cards and books", style = MaterialTheme.typography.titleMedium, color = Color.White, textAlign = TextAlign.Center)
        Button(onClick = { launcher.launch(Manifest.permission.CAMERA) }) { Text("Allow camera") }
        TextButton(onClick = {
            ShareUtils.safeStart(context, Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + context.packageName)))
        }) { Text("Open app settings") }
        TextButton(onClick = onBack) { Text("Back") }
    }
}
