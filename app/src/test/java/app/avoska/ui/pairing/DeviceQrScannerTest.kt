package app.avoska.ui.pairing

import androidx.camera.core.CameraInfo
import androidx.camera.core.CameraSelector
import java.lang.reflect.Proxy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class DeviceQrScannerTest {
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun slowFocusFinishesBeforeAnotherAttemptStarts() = runTest {
        val firstFocus = CompletableDeferred<Unit>()
        var attempts = 0
        var firstFocusCancelled = false
        backgroundScope.launch {
            repeatScannerFocus {
                if (++attempts == 1) {
                    try {
                        firstFocus.await()
                    } catch (error: CancellationException) {
                        firstFocusCancelled = true
                        throw error
                    }
                }
            }
        }

        advanceTimeBy(6_000)
        assertEquals(1, attempts)
        assertFalse(firstFocusCancelled)

        firstFocus.complete(Unit)
        advanceTimeBy(1_500)
        runCurrent()
        assertEquals(2, attempts)
    }

    @Test
    fun selectsTheAvailableExternalCamera() {
        val selector = CameraSelector.Builder().build()

        assertSame(selector, scannerCameraSelector(listOf(camera(CameraSelector.LENS_FACING_EXTERNAL, selector))))
    }

    @Test
    fun returnsNoSelectorWhenTheProviderHasNoCameras() {
        assertNull(scannerCameraSelector(emptyList()))
    }

    @Test
    fun prefersRearThenFrontOverExternal() {
        val external = CameraSelector.Builder().build()
        val front = CameraSelector.DEFAULT_FRONT_CAMERA
        val back = CameraSelector.DEFAULT_BACK_CAMERA
        val externalCamera = camera(CameraSelector.LENS_FACING_EXTERNAL, external)
        val frontCamera = camera(CameraSelector.LENS_FACING_FRONT, front)
        val backCamera = camera(CameraSelector.LENS_FACING_BACK, back)

        assertSame(back, scannerCameraSelector(listOf(externalCamera, frontCamera, backCamera)))
        assertSame(front, scannerCameraSelector(listOf(externalCamera, frontCamera)))
    }

    private fun camera(lensFacing: Int, selector: CameraSelector): CameraInfo =
        Proxy.newProxyInstance(CameraInfo::class.java.classLoader, arrayOf(CameraInfo::class.java)) { _, method, _ ->
            when (method.name) {
                "getLensFacing" -> lensFacing
                "getCameraSelector" -> selector
                else -> error("Unexpected CameraInfo call: ${method.name}")
            }
        } as CameraInfo
}
