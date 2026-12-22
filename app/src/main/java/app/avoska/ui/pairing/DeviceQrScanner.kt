package app.avoska.ui.pairing

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCharacteristics
import android.util.Log
import androidx.annotation.OptIn
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.compose.CameraXViewfinder
import androidx.camera.core.Camera
import androidx.camera.core.CameraInfo
import androidx.camera.core.CameraSelector
import androidx.camera.core.CameraState
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.core.SurfaceOrientedMeteringPointFactory
import androidx.camera.core.SurfaceRequest
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.concurrent.futures.await
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.Observer
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.lifecycleScope
import app.avoska.R
import app.avoska.ui.common.AppTopBar
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@Composable
internal fun DeviceQrScanner(
    onDismiss: () -> Unit,
    onUnavailable: () -> Unit,
    onScanned: (String) -> Unit,
) {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val camera = remember(context, owner) { ScannerCamera(context, owner) }
    val dismiss = {
        camera.close()
        onDismiss()
    }
    val unavailable by rememberUpdatedState(onUnavailable)
    val scanned by rememberUpdatedState(onScanned)
    DisposableEffect(camera) {
        camera.start({ unavailable() }, { scanned(it) })
        onDispose { camera.close() }
    }

    Dialog(dismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Scaffold(
            modifier = Modifier.fillMaxSize(),
            topBar = { AppTopBar(stringResource(R.string.scan_qr_code), onBack = dismiss) },
            containerColor = MaterialTheme.colorScheme.background,
        ) { padding ->
            Column(Modifier.fillMaxSize().padding(padding), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(stringResource(R.string.scan_aim), modifier = Modifier.padding(horizontal = 16.dp))
                Box(Modifier.fillMaxWidth().weight(1f)) {
                    camera.surfaceRequest?.let { CameraXViewfinder(it, contentScale = ContentScale.Fit) }
                }
            }
        }
    }
}

/** Owns the scanner's two CameraX use cases. Binding, closing and result delivery run on Main. */
private class ScannerCamera(private val context: Context, private val owner: LifecycleOwner) {
    /** What the preview draws into; CameraX replaces it when the camera restarts. */
    var surfaceRequest by mutableStateOf<SurfaceRequest?>(null)
        private set

    private val main = ContextCompat.getMainExecutor(context)
    private val preview = Preview.Builder().build().apply { setSurfaceProvider(main) { surfaceRequest = it } }
    private val analysis = ImageAnalysis.Builder()
        .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
        .build()
    private var provider: ProcessCameraProvider? = null
    private var removeCameraObserver: (() -> Unit)? = null
    private var focusJob: Job? = null
    private val frames = Channel<Unit>(Channel.CONFLATED)
    private var closed = false

    fun start(onUnavailable: () -> Unit, onScanned: (String) -> Unit) {
        fun unavailable(error: Throwable? = null) {
            if (closed) return
            Log.w("DeviceQrScanner", "Camera preview unavailable", error)
            close()
            onUnavailable()
        }
        if (context.checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            unavailable()
            return
        }
        val initialization = ProcessCameraProvider.getInstance(context)
        initialization.addListener({
            if (closed) return@addListener
            try {
                val initialized = initialization.get()
                val selector = scannerCameraSelector(initialized.availableCameraInfos)
                if (selector == null) {
                    unavailable()
                    return@addListener
                }
                analysis.setAnalyzer(Dispatchers.Default.asExecutor()) { image ->
                    frames.trySend(Unit)
                    val id = image.use {
                        val luminance = it.planes[0]
                        decodeDeviceQrCode(luminance.buffer, it.width, it.height, luminance.rowStride)
                    }
                    if (id != null) main.execute {
                        if (!closed && owner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                            close()
                            onScanned(id)
                        }
                    }
                }
                provider = initialized
                val camera = initialized.bindToLifecycle(owner, selector, preview, analysis)
                val state = camera.cameraInfo.cameraState
                val observer = Observer<CameraState> {
                    val error = it.error
                    if (error?.type == CameraState.ErrorType.CRITICAL) unavailable(error.cause)
                }
                removeCameraObserver = { state.removeObserver(observer) }
                state.observe(owner, observer)
                if (!closed && camera.cameraInfo.needsScannerFocusTrigger()) {
                    focusJob = owner.lifecycleScope.launch { focusAtCenter(camera) }
                }
            } catch (error: Exception) {
                unavailable(error)
            }
        }, main)
    }

    private suspend fun focusAtCenter(camera: Camera) {
        // The centre is the same point whatever the size, rotation and scale of the preview.
        val center = SurfaceOrientedMeteringPointFactory(1f, 1f).createPoint(0.5f, 0.5f)
        val action = FocusMeteringAction.Builder(center, FocusMeteringAction.FLAG_AF)
            .disableAutoCancel()
            .build()
        repeatScannerFocus {
            // Focus only while the camera delivers frames.
            frames.receive()
            if (camera.cameraInfo.isFocusMeteringSupported(action)) {
                try {
                    camera.cameraControl.startFocusAndMetering(action).await()
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    Log.w("DeviceQrScanner", "Camera autofocus request failed", error)
                }
            }
        }
    }

    fun close() {
        if (closed) return
        closed = true
        focusJob?.cancel()
        removeCameraObserver?.invoke()
        analysis.clearAnalyzer()
        provider?.unbind(preview, analysis)
    }
}

internal fun scannerCameraSelector(cameras: List<CameraInfo>): CameraSelector? =
    (cameras.firstOrNull { it.lensFacing == CameraSelector.LENS_FACING_BACK }
        ?: cameras.firstOrNull { it.lensFacing == CameraSelector.LENS_FACING_FRONT }
        ?: cameras.firstOrNull())?.cameraSelector

@OptIn(ExperimentalCamera2Interop::class)
private fun CameraInfo.needsScannerFocusTrigger(): Boolean {
    val modes = Camera2CameraInfo.from(this)
        .getCameraCharacteristic(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES)
        ?: return false
    return CameraCharacteristics.CONTROL_AF_MODE_AUTO in modes &&
        CameraCharacteristics.CONTROL_AF_MODE_CONTINUOUS_PICTURE !in modes &&
        CameraCharacteristics.CONTROL_AF_MODE_CONTINUOUS_VIDEO !in modes
}

internal suspend fun repeatScannerFocus(focusOnce: suspend () -> Unit): Nothing {
    while (true) {
        focusOnce()
        delay(1_500)
    }
}
