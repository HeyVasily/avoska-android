@file:Suppress("DEPRECATION") // The platform API supplies the preview and NV21 frames directly.

package app.avoska.ui.pairing

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.hardware.Camera
import android.util.Log
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.LifecycleResumeEffect
import app.avoska.R
import app.avoska.ui.common.AppTopBar
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun DeviceQrScanner(
    onDismiss: () -> Unit,
    onUnavailable: () -> Unit,
    onScanned: (String) -> Unit,
) {
    Dialog(onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Scaffold(
            modifier = Modifier.fillMaxSize(),
            topBar = { AppTopBar(stringResource(R.string.scan_qr_code), onBack = onDismiss) },
            containerColor = MaterialTheme.colorScheme.background,
        ) { padding ->
            var resumed by remember { mutableStateOf(false) }
            LifecycleResumeEffect(Unit) {
                resumed = true
                onPauseOrDispose { resumed = false }
            }
            Column(Modifier.fillMaxSize().padding(padding), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(stringResource(R.string.scan_aim), modifier = Modifier.padding(horizontal = 16.dp))
                if (resumed) {
                    Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                        var ratio by remember { mutableFloatStateOf(1f) }
                        val scope = rememberCoroutineScope()
                        val unavailable by rememberUpdatedState(onUnavailable)
                        val scanned by rememberUpdatedState(onScanned)
                        AndroidView(
                            factory = { context ->
                                QrPreview(context, scope, { ratio = it }, { unavailable() }, { scanned(it) })
                            },
                            modifier = Modifier.aspectRatio(ratio),
                            onRelease = { it.close() },
                            update = {},
                        )
                    }
                }
            }
        }
    }
}

@SuppressLint("ViewConstructor") // AndroidView constructs the preview with its camera callbacks.
private class QrPreview(
    context: Context,
    private val scope: CoroutineScope,
    private val onRatio: (Float) -> Unit,
    private val onUnavailable: () -> Unit,
    private val onScanned: (String) -> Unit,
) : SurfaceView(context), SurfaceHolder.Callback {

    private var camera: Camera? = null

    init {
        holder.addCallback(this)
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        if (context.checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            onUnavailable()
            return
        }
        val info = Camera.CameraInfo()
        try {
            val cameras = 0 until Camera.getNumberOfCameras()
            val id = cameras.firstOrNull {
                Camera.getCameraInfo(it, info)
                info.facing == Camera.CameraInfo.CAMERA_FACING_BACK
            } ?: cameras.firstOrNull()
            if (id == null) {
                onUnavailable()
                return
            }
            Camera.getCameraInfo(id, info)
            val opened = Camera.open(id)
            camera = opened
            val degrees = when (display?.rotation) {
                Surface.ROTATION_90 -> 90
                Surface.ROTATION_180 -> 180
                Surface.ROTATION_270 -> 270
                else -> 0
            }
            val orientation = if (info.facing == Camera.CameraInfo.CAMERA_FACING_FRONT) {
                (360 - (info.orientation + degrees) % 360) % 360
            } else {
                (info.orientation - degrees + 360) % 360
            }
            opened.setDisplayOrientation(orientation)
            val parameters = opened.parameters
            parameters.previewFormat = ImageFormat.NV21
            if (Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE in parameters.supportedFocusModes.orEmpty()) {
                parameters.focusMode = Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE
            }
            opened.parameters = parameters
            val size = opened.parameters.previewSize
            onRatio(if (orientation % 180 == 0) size.width.toFloat() / size.height else size.height.toFloat() / size.width)
            opened.setErrorCallback { _, _ -> cameraUnavailable() }
            opened.setPreviewDisplay(holder)
            opened.startPreview()
            readFrame(opened, size)
        } catch (error: RuntimeException) {
            cameraUnavailable(error)
        } catch (error: IOException) {
            cameraUnavailable(error)
        }
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit

    override fun surfaceDestroyed(holder: SurfaceHolder) = close()

    private fun readFrame(opened: Camera, size: Camera.Size) {
        // Request the next frame after decoding so the preview never queues work.
        try {
            opened.setOneShotPreviewCallback { frame, _ ->
                scope.launch {
                    val id = withContext(Dispatchers.Default) { decodeDeviceQrCode(frame, size.width, size.height) }
                    if (camera === opened) {
                        if (id == null) readFrame(opened, size)
                        else {
                            close()
                            onScanned(id)
                        }
                    }
                }
            }
        } catch (error: RuntimeException) {
            cameraUnavailable(error)
        }
    }

    private fun cameraUnavailable(error: Exception? = null) {
        Log.w("DeviceQrScanner", "Camera preview unavailable", error)
        close()
        onUnavailable()
    }

    fun close() {
        val opened = camera ?: return
        camera = null
        opened.release()
    }
}
