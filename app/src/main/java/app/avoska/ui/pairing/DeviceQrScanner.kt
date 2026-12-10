@file:Suppress("DEPRECATION") // The platform API supplies the preview and NV21 frames directly.

package app.avoska.ui.pairing

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.hardware.Camera
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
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

@Composable
internal fun DeviceQrScanner(
    onDismiss: () -> Unit,
    onUnavailable: () -> Unit,
    onScanned: (String) -> Unit,
) {
    var preview by remember { mutableStateOf<QrPreview?>(null) }
    val dismiss = {
        preview?.dispose()
        onDismiss()
    }
    Dialog(dismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Scaffold(
            modifier = Modifier.fillMaxSize(),
            topBar = { AppTopBar(stringResource(R.string.scan_qr_code), onBack = dismiss) },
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
                                    .also { preview = it }
                            },
                            modifier = Modifier.aspectRatio(ratio),
                            onRelease = {
                                it.dispose()
                                if (preview === it) preview = null
                            },
                            update = {},
                        )
                    }
                }
            }
        }
    }
}

// A new preview waits for the previous one to finish releasing its camera.
private val cameraHandler by lazy {
    Handler(HandlerThread("DeviceQrCamera").apply { start() }.looper)
}
private val mainHandler = Handler(Looper.getMainLooper())
private const val REFOCUS_INTERVAL_MS = 1_500L

@SuppressLint("ViewConstructor") // AndroidView constructs the preview with its camera callbacks.
private class QrPreview(
    context: Context,
    private val scope: CoroutineScope,
    private val onRatio: (Float) -> Unit,
    private val onUnavailable: () -> Unit,
    private val onScanned: (String) -> Unit,
) : SurfaceView(context), SurfaceHolder.Callback {

    // Surface callbacks invalidate the session on the UI thread, even while Camera.open blocks.
    @Volatile private var session: Any? = null
    private var camera: Camera? = null // Accessed only on the camera thread.

    init {
        holder.addCallback(this)
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        if (context.checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            onUnavailable()
            return
        }
        val token = Any()
        session = token
        val degrees = when (display?.rotation) {
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 0
        }
        cameraHandler.post { openCamera(holder, degrees, token) }
    }

    private fun openCamera(holder: SurfaceHolder, degrees: Int, token: Any) {
        if (session !== token) return
        val info = Camera.CameraInfo()
        try {
            val cameras = 0 until Camera.getNumberOfCameras()
            val id = cameras.firstOrNull {
                Camera.getCameraInfo(it, info)
                info.facing == Camera.CameraInfo.CAMERA_FACING_BACK
            } ?: cameras.firstOrNull()
            if (id == null) {
                cameraUnavailable(token)
                return
            }
            Camera.getCameraInfo(id, info)
            val opened = Camera.open(id)
            camera = opened
            if (session !== token) {
                releaseCamera(token)
                return
            }
            val orientation = if (info.facing == Camera.CameraInfo.CAMERA_FACING_FRONT) {
                (360 - (info.orientation + degrees) % 360) % 360
            } else {
                (info.orientation - degrees + 360) % 360
            }
            opened.setDisplayOrientation(orientation)
            val parameters = opened.parameters
            parameters.previewFormat = ImageFormat.NV21
            val supportedFocus = parameters.supportedFocusModes.orEmpty()
            val focusMode = listOf(
                Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE,
                Camera.Parameters.FOCUS_MODE_CONTINUOUS_VIDEO,
                Camera.Parameters.FOCUS_MODE_AUTO,
            ).firstOrNull { it in supportedFocus }
            if (focusMode != null) parameters.focusMode = focusMode
            opened.parameters = parameters
            val size = opened.parameters.previewSize
            val ratio = if (orientation % 180 == 0) size.width.toFloat() / size.height else size.height.toFloat() / size.width
            opened.setErrorCallback { _, _ ->
                if (ownsCamera(opened, token)) cameraUnavailable(token)
            }
            if (session !== token) {
                releaseCamera(token)
                return
            }
            opened.setPreviewDisplay(holder)
            opened.startPreview()
            deliver(token) { onRatio(ratio) }
            if (focusMode == Camera.Parameters.FOCUS_MODE_AUTO) refocus(opened, token)
            readFrame(opened, size, token)
        } catch (error: RuntimeException) {
            cameraUnavailable(token, error)
        } catch (error: IOException) {
            cameraUnavailable(token, error)
        }
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit

    override fun surfaceDestroyed(holder: SurfaceHolder) = close()

    private fun ownsCamera(opened: Camera, token: Any): Boolean = session === token && camera === opened

    private fun refocus(opened: Camera, token: Any) {
        if (!ownsCamera(opened, token)) return
        try {
            opened.cancelAutoFocus()
            opened.autoFocus { _, _ -> }
        } catch (error: RuntimeException) {
            Log.w("DeviceQrScanner", "Camera autofocus unavailable", error)
        }
        cameraHandler.postDelayed({ refocus(opened, token) }, token, REFOCUS_INTERVAL_MS)
    }

    private fun readFrame(opened: Camera, size: Camera.Size, token: Any) {
        if (!ownsCamera(opened, token)) return
        // Request the next frame after decoding so the preview never queues work.
        try {
            opened.setOneShotPreviewCallback { frame, _ ->
                if (ownsCamera(opened, token)) {
                    scope.launch(Dispatchers.Default) {
                        val id = decodeDeviceQrCode(frame, size.width, size.height)
                        cameraHandler.post {
                            if (ownsCamera(opened, token)) {
                                if (id == null) readFrame(opened, size, token)
                                else {
                                    releaseCamera(token)
                                    deliver(token) { onScanned(id) }
                                }
                            }
                        }
                    }
                }
            }
        } catch (error: RuntimeException) {
            cameraUnavailable(token, error)
        }
    }

    private fun deliver(token: Any, action: () -> Unit) {
        mainHandler.post { if (session === token) action() }
    }

    private fun cameraUnavailable(token: Any, error: Exception? = null) {
        Log.w("DeviceQrScanner", "Camera preview unavailable", error)
        releaseCamera(token)
        deliver(token, onUnavailable)
    }

    fun dispose() {
        holder.removeCallback(this)
        close()
    }

    private fun close() {
        val token = session ?: return
        session = null
        cameraHandler.post { releaseCamera(token) }
    }

    private fun releaseCamera(token: Any) {
        cameraHandler.removeCallbacksAndMessages(token)
        val opened = camera ?: return
        camera = null
        try {
            opened.release()
        } catch (error: RuntimeException) {
            Log.w("DeviceQrScanner", "Camera release failed", error)
        }
    }
}
