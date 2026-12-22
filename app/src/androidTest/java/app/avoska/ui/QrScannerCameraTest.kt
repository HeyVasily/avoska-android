package app.avoska.ui

import android.Manifest
import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.text.AnnotatedString
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.avoska.AppContainer
import app.avoska.R
import app.avoska.engine.DemoData
import app.avoska.ui.pairing.AddDeviceScreen
import app.avoska.ui.pairing.AddDeviceViewModel
import app.avoska.ui.theme.AvoskaTheme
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
    fun scanningFillsTheFieldAndClosesTheScanner() {
        val model = AddDeviceViewModel(AppContainer(compose.activity.applicationContext, demo = true).engine)
        compose.setContent {
            AvoskaTheme {
                AddDeviceScreen(model, firstLaunch = true, onBack = {}, onAdded = { true }, onShowDeviceId = {})
            }
        }
        compose.onNodeWithText(compose.activity.getString(R.string.scan_qr_code)).performClick()
        compose.waitUntilExactlyOneExists(
            SemanticsMatcher.expectValue(
                SemanticsProperties.EditableText, AnnotatedString(DemoData.SCANNED_DEVICE_ID),
            ),
            timeoutMillis = 30_000,
        )
        compose.onNodeWithText(compose.activity.getString(R.string.scan_aim)).assertDoesNotExist()
    }
}
