package app.avoska.ui

import android.Manifest
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.avoska.AppSettings
import app.avoska.R
import app.avoska.engine.DemoData
import app.avoska.engine.DemoSyncEngine
import app.avoska.engine.DeviceIds
import app.avoska.ui.pairing.ComputersScreen
import app.avoska.ui.pairing.SetupViewModel
import app.avoska.ui.theme.AvoskaTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Scans a code through the device's camera. The emulator's back camera has to show
 * dev/testdata/scanner/device-id-qr.png, so dev/instrumented-tests.sh runs this class on its own.
 */
@RunWith(AndroidJUnit4::class)
class QrScannerCameraTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Before
    fun allowCamera() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.uiAutomation.grantRuntimePermission(
            instrumentation.targetContext.packageName, Manifest.permission.CAMERA,
        )
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun scanningAddsTheComputerAndTheScannerStaysOpenUntilDone() {
        val initial = DemoData.initialState().copy(devices = emptyList(), folders = emptyList(), connecting = false)
        val engine = DemoSyncEngine(CoroutineScope(Dispatchers.Main), initial = initial, autoAdvance = false)
        val model = SetupViewModel(engine, AppSettings())
        compose.setContent {
            AvoskaTheme { ComputersScreen(model, onBack = null, onOpenFiles = {}, onShowDeviceId = {}, onOfferPassword = { _, _ -> }) }
        }
        fun text(id: Int, vararg args: Any) = compose.activity.getString(id, *args)
        val short = DeviceIds.short(DemoData.SCANNED_DEVICE_ID)
        compose.onNodeWithText(text(R.string.scan_qr_code)).performClick()
        // The result and the count are one node.
        val one = compose.activity.resources.getQuantityString(R.plurals.computers_added, 1, 1)
        compose.waitUntilExactlyOneExists(hasText(text(R.string.scan_added, short)) and hasText(one), timeoutMillis = 30_000)
        compose.onNodeWithText(text(R.string.scan_aim_each)).assertIsDisplayed()
        compose.onNodeWithText(text(R.string.done)).performClick()
        compose.onNodeWithText(text(R.string.scan_aim_each)).assertDoesNotExist()
        compose.onNodeWithText("$short…").assertIsDisplayed()
        assertEquals(listOf(DemoData.SCANNED_DEVICE_ID), engine.status.value.devices.map { it.id })
    }
}
