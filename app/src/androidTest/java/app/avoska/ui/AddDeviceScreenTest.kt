package app.avoska.ui

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.CompositionLocalProvider
import androidx.core.app.ActivityOptionsCompat
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.Clipboard
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.window.Dialog
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.avoska.AppContainer
import app.avoska.R
import app.avoska.engine.AddDeviceResult
import app.avoska.engine.DemoData
import app.avoska.engine.SyncEngine
import app.avoska.ui.pairing.AddDeviceScreen
import app.avoska.ui.pairing.AddDeviceViewModel
import app.avoska.ui.theme.AvoskaTheme
import java.util.concurrent.atomic.AtomicInteger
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
        showForm(
            registryOwner = cameraRegistry {
                requestedPermission = it
                Activity.RESULT_CANCELED
            },
            clipboard = clipboardWith(DemoData.SCANNED_DEVICE_ID),
        )
        compose.runOnIdle { assertNull(requestedPermission) }
        compose.onNodeWithText(label(R.string.scan_qr_code)).performClick()
        compose.runOnIdle { assertEquals(Manifest.permission.CAMERA, requestedPermission) }
        compose.onNodeWithText(label(R.string.scan_camera_permission)).assertIsDisplayed()
        compose.onNodeWithText(label(R.string.paste)).performClick()
        compose.onNodeWithText(DemoData.SCANNED_DEVICE_ID).assertIsDisplayed()
    }

    @Test
    fun pastingOneIdFromAMessageReplacesTheFieldWithTheCanonicalId() {
        val spaced = DemoData.SCANNED_DEVICE_ID.lowercase().replace('-', ' ')
        showForm(clipboard = clipboardWith("Desktop\n$spaced "), initialInput = "Existing field text")
        compose.onNodeWithText(label(R.string.paste)).performScrollTo().performClick()
        assertField(DemoData.SCANNED_DEVICE_ID)
        compose.onNodeWithText(label(R.string.paste_one_device_id)).assertDoesNotExist()
    }

    @Test
    fun pastingSeveralIdsShowsThePasteOneMessageAndKeepsTheField() =
        assertPasteKeepsField(clipboardWith(DemoData.HOME_PC_ID, DemoData.SCANNED_DEVICE_ID))

    @Test
    fun pastingWithoutAnIdShowsThePasteOneMessageAndKeepsTheField() =
        assertPasteKeepsField(clipboardWith("No device ID here"))

    @Test
    fun pastingFromAnEmptyClipboardShowsThePasteOneMessageAndKeepsTheField() =
        assertPasteKeepsField(clipboardWith(null))

    @Test
    fun pastingANonTextClipShowsThePasteOneMessageAndKeepsTheField() =
        assertPasteKeepsField(clipboardWith(ClipData.newRawUri("Attachment", Uri.parse("content://app.avoska.test/file"))))

    @Test
    fun addRejectsALabelledIdInTheField() {
        val initialInput = "Computer: ${DemoData.SCANNED_DEVICE_ID}"
        showForm(initialInput = initialInput)
        compose.onNodeWithText(label(R.string.add_device)).performScrollTo().performClick()
        compose.onNodeWithText(label(R.string.invalid_device_id)).performScrollTo().assertIsDisplayed()
        assertField(initialInput)
    }

    @Test
    fun aScanResultAfterDismissalDoesNotAddTheDevice() {
        val demo = AppContainer(compose.activity.applicationContext, demo = true).engine
        val addCalls = AtomicInteger()
        val engine = object : SyncEngine by demo {
            override suspend fun addDevice(deviceId: String, untrusted: Boolean): AddDeviceResult {
                addCalls.incrementAndGet()
                return AddDeviceResult.Added
            }
        }
        val model = AddDeviceViewModel(engine)
        val registry = cameraRegistry { Activity.RESULT_OK }
        val dismiss = "Dismiss and deliver scan"
        compose.setContent {
            AvoskaTheme {
                CompositionLocalProvider(LocalActivityResultRegistryOwner provides registry) {
                    AddDeviceScreen(
                        model, firstLaunch = true, onBack = {}, onAdded = { true }, onShowDeviceId = {},
                        scanner = { onDismiss, _, onScanned ->
                            Dialog(onDismiss) {
                                TextButton(onClick = {
                                    // Deliver before recomposition can remove the scanner.
                                    onDismiss()
                                    onScanned(DemoData.SCANNED_DEVICE_ID)
                                }) { Text(dismiss) }
                            }
                        },
                    )
                }
            }
        }

        compose.onNodeWithText(label(R.string.scan_qr_code)).performClick()
        compose.onNodeWithText(dismiss).assertIsDisplayed().performClick()
        compose.onNodeWithText(dismiss).assertDoesNotExist()
        compose.onNodeWithText(DemoData.SCANNED_DEVICE_ID).assertDoesNotExist()
        assertEquals(0, addCalls.get())
    }

    @Test
    fun advancedStartsCollapsedAndKeepsTheTrustChoice() {
        showForm()
        val advanced = compose.onNodeWithText(label(R.string.pairing_advanced))
        val untrusted = compose.onNodeWithText(label(R.string.untrusted_device))
        val collapsed = SemanticsMatcher.expectValue(
            SemanticsProperties.StateDescription, label(R.string.pairing_advanced_collapsed),
        )
        val expanded = SemanticsMatcher.expectValue(
            SemanticsProperties.StateDescription, label(R.string.pairing_advanced_expanded),
        )

        advanced.assert(collapsed)
        untrusted.assertDoesNotExist()
        advanced.performClick().assert(expanded)
        untrusted.assertIsDisplayed().performClick()
        untrusted.assertIsOn()
        advanced.performClick().assert(collapsed)
        untrusted.assertDoesNotExist()
        advanced.performClick().assert(expanded)
        untrusted.assertIsOn()
    }

    private fun assertField(text: String) {
        compose.onNode(SemanticsMatcher.expectValue(SemanticsProperties.EditableText, AnnotatedString(text)))
            .assertExists()
    }

    private fun assertPasteKeepsField(clipboard: Clipboard) {
        val initialInput = "Existing field text"
        showForm(clipboard = clipboard, initialInput = initialInput)
        compose.onNodeWithText(label(R.string.paste)).performScrollTo().performClick()
        compose.onNodeWithText(label(R.string.paste_one_device_id)).performScrollTo().assertIsDisplayed()
        assertField(initialInput)
    }

    private fun clipboardWith(text: String, vararg moreText: String): Clipboard =
        clipboardWith(ClipData.newPlainText(label(R.string.device_id), text).apply {
            moreText.forEach { addItem(ClipData.Item(it)) }
        })

    private fun clipboardWith(clip: ClipData?): Clipboard = object : Clipboard {
        override val nativeClipboard = compose.activity.getSystemService(ClipboardManager::class.java)
        private var entry: ClipEntry? = clip?.let(::ClipEntry)

        override suspend fun getClipEntry(): ClipEntry? = entry

        override suspend fun setClipEntry(clipEntry: ClipEntry?) {
            entry = clipEntry
        }
    }

    private fun showForm(
        registryOwner: ActivityResultRegistryOwner = compose.activity,
        clipboard: Clipboard? = null,
        initialInput: String = "",
    ) {
        val model = AddDeviceViewModel(AppContainer(compose.activity.applicationContext, demo = true).engine)
        model.onInput(initialInput)
        compose.setContent {
            AvoskaTheme {
                CompositionLocalProvider(
                    LocalActivityResultRegistryOwner provides registryOwner,
                    LocalClipboard provides (clipboard ?: LocalClipboard.current),
                ) {
                    AddDeviceScreen(model, firstLaunch = true, onBack = {}, onAdded = { true }, onShowDeviceId = {})
                }
            }
        }
    }

    private fun cameraRegistry(result: (Any?) -> Int): ActivityResultRegistryOwner =
        object : ActivityResultRegistryOwner {
            override val activityResultRegistry = object : ActivityResultRegistry() {
                override fun <I, O> onLaunch(
                    requestCode: Int,
                    contract: ActivityResultContract<I, O>,
                    input: I,
                    options: ActivityOptionsCompat?,
                ) {
                    if (result(input) == Activity.RESULT_OK) dispatchResult(requestCode, true)
                    else dispatchResult(requestCode, Activity.RESULT_CANCELED, null)
                }
            }
        }

    private fun label(id: Int) = compose.activity.getString(id)
}
