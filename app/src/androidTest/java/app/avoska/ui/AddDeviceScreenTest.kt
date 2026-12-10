package app.avoska.ui

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.pm.PackageManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.runtime.CompositionLocalProvider
import androidx.core.app.ActivityOptionsCompat
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.avoska.R
import app.avoska.engine.DemoData
import app.avoska.AppContainer
import app.avoska.ui.pairing.AddDeviceScreen
import app.avoska.ui.pairing.AddDeviceViewModel
import app.avoska.ui.theme.AvoskaTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AddDeviceScreenTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun refusingCameraAccessKeepsPastingAvailable() {
        var requestedPermission: Any? = null
        val registryOwner = object : ActivityResultRegistryOwner {
            override val activityResultRegistry = object : ActivityResultRegistry() {
                override fun <I, O> onLaunch(
                    requestCode: Int,
                    contract: ActivityResultContract<I, O>,
                    input: I,
                    options: ActivityOptionsCompat?,
                ) {
                    requestedPermission = input
                    dispatchResult(requestCode, Activity.RESULT_CANCELED, null)
                }
            }
        }
        showForm(registryOwner)
        assertCameraPermissionDenied()
        compose.runOnIdle { assertNull(requestedPermission) }
        compose.onNodeWithText(label(R.string.scan_qr_code)).performClick()
        compose.runOnIdle { assertEquals(Manifest.permission.CAMERA, requestedPermission) }
        compose.onNodeWithText(label(R.string.scan_camera_permission)).assertIsDisplayed()
        assertCameraPermissionDenied()
        compose.runOnIdle {
            val clipboard = compose.activity.getSystemService(ClipboardManager::class.java)
            clipboard.setPrimaryClip(ClipData.newPlainText(label(R.string.device_id), DemoData.SCANNED_DEVICE_ID))
        }
        compose.onNodeWithText(label(R.string.paste)).performClick()
        compose.onNodeWithText(DemoData.SCANNED_DEVICE_ID).assertIsDisplayed()
    }

    @Test
    fun advancedStartsCollapsedAndKeepsTheTrustChoice() {
        showForm()
        val advanced = compose.onNodeWithText(label(R.string.pairing_advanced))
        val untrusted = compose.onNodeWithText(label(R.string.untrusted_device))
        untrusted.assertDoesNotExist()
        advanced.performClick()
        untrusted.assertIsDisplayed().performClick()
        untrusted.assertIsOn()
        advanced.performClick()
        untrusted.assertDoesNotExist()
        advanced.performClick()
        untrusted.assertIsOn()
    }

    private fun showForm(registryOwner: ActivityResultRegistryOwner = compose.activity) {
        val model = AddDeviceViewModel(AppContainer(compose.activity.applicationContext, demo = true).engine)
        compose.setContent {
            AvoskaTheme {
                CompositionLocalProvider(LocalActivityResultRegistryOwner provides registryOwner) {
                    AddDeviceScreen(model, firstLaunch = true, onBack = {}, onAdded = { true }, onShowDeviceId = {})
                }
            }
        }
    }

    private fun assertCameraPermissionDenied() {
        assertEquals(PackageManager.PERMISSION_DENIED, compose.activity.checkSelfPermission(Manifest.permission.CAMERA))
    }

    private fun label(id: Int) = compose.activity.getString(id)
}
