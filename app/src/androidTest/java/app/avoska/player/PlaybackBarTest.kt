package app.avoska.player

import android.graphics.Bitmap
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.DeviceConfigurationOverride
import androidx.compose.ui.test.WindowInsets
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTouchHeightIsEqualTo
import androidx.compose.ui.test.assertTouchWidthIsEqualTo
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.core.graphics.Insets
import androidx.core.view.WindowInsetsCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.avoska.AppContainer
import app.avoska.R
import app.avoska.engine.DemoData
import app.avoska.engine.DemoSyncEngine
import app.avoska.ui.AppNavigation
import app.avoska.ui.Screen
import app.avoska.ui.theme.AvoskaTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** The bar of a video that plays without its player screen, under the app's screens. */
@RunWith(AndroidJUnit4::class)
class PlaybackBarTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val video = BackgroundVideo("Altai trip 2024, Chuya highway and the Katun valley.mp4", playing = true, Bundle.EMPTY)

    @Test
    fun theBarControlsTheVideoAndGoesWithIt() {
        var shown by mutableStateOf<BackgroundVideo?>(video)
        val taps = mutableListOf<String>()
        var onSurface = Color.Unspecified
        compose.setContent {
            AvoskaTheme {
                onSurface = MaterialTheme.colorScheme.onSurface
                WithPlaybackBar(shown, { taps += it.name }, { taps += "play or pause" }, { taps += "stop" }) {
                    Box(Modifier.fillMaxSize().testTag("screens"))
                }
            }
        }
        val name = mutableListOf<TextLayoutResult>()
        compose.onNodeWithText(video.name).performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(name) }
        assertEquals("the name has the colour of main text", onSurface, name.single().layoutInput.style.color)
        val bar = compose.onNodeWithText(video.name).getUnclippedBoundsInRoot()
        assertTrue(compose.onNodeWithTag("screens").getUnclippedBoundsInRoot().bottom <= bar.top)
        compose.onNodeWithText(video.name).performClick()
        control(R.string.playback_bar_pause).performClick()
        compose.runOnIdle { shown = video.copy(playing = false) }
        control(R.string.playback_bar_play).performClick()
        control(R.string.playback_bar_stop).performClick()
        compose.runOnIdle {
            assertEquals(listOf(video.name, "play or pause", "play or pause", "stop"), taps)
            shown = null
        }
        compose.onNodeWithText(video.name).assertDoesNotExist()
        assertTrue("the screens take its place", compose.onNodeWithTag("screens").getUnclippedBoundsInRoot().bottom >= bar.bottom)
    }

    /** Reset Avoska… is the last row, so the bar is right under it. */
    @Test
    fun theDialogsOfAResetOpenOverTheBar() {
        val container = AppContainer(compose.activity.applicationContext, demo = true)
        container.backgroundVideo.value = video
        compose.setContent { AvoskaTheme { AppNavigation(container, listOf(Screen.Files(DemoData.FOLDER_ID), Screen.Settings), onExit = {}) } }
        fun text(id: Int) = compose.onNodeWithText(compose.activity.getString(id))
        text(R.string.reset_avoska).performScrollTo()
        val row = text(R.string.reset_avoska).getUnclippedBoundsInRoot()
        val bar = compose.onNodeWithText(video.name).getUnclippedBoundsInRoot()
        assertTrue("the row at $row ends above the bar at $bar", row.bottom <= bar.top)
        text(R.string.reset_avoska).performClick()
        text(R.string.reset_title).assertIsDisplayed()
        text(R.string.reset_continue).assertIsDisplayed().performClick()
        text(R.string.reset_confirm_title).assertIsDisplayed()
        text(R.string.reset_action).assertIsDisplayed()
        text(R.string.cancel).assertIsDisplayed().performClick()
        text(R.string.reset_confirm_title).assertDoesNotExist()
        compose.onNodeWithText(video.name).assertIsDisplayed()
        control(R.string.playback_bar_pause).assertIsDisplayed()
    }

    @Test
    fun onAPhoneInLightTheme() = overFiles("player-bar-light", DpSize(400.dp, 700.dp))

    @Test
    fun onAPhoneInDarkTheme() = overFiles("player-bar-dark", DpSize(400.dp, 700.dp), dark = true)

    @Test
    fun onTheSmallestPhoneWithLargeTextInLightTheme() = overFiles("player-bar-small-light", DpSize(320.dp, 568.dp), fontScale = 2f)

    @Test
    fun onTheSmallestPhoneWithLargeTextInDarkTheme() = overFiles("player-bar-small-dark", DpSize(320.dp, 568.dp), fontScale = 2f, dark = true)

    @Test
    fun onAPhoneOnItsSide() = overFiles("player-bar-landscape", DpSize(780.dp, 360.dp), navigationBar = 24.dp)

    @Test
    fun onATablet() = overFiles("player-bar-tablet", DpSize(800.dp, 1_200.dp))

    /**
     * Files with something to download in a window of [size], drawn smaller where the test's own is, with a
     * status bar and Android's three buttons, or the gesture bar, of a phone.
     */
    private fun overFiles(name: String, size: DpSize, fontScale: Float = 1f, dark: Boolean = false, navigationBar: Dp = 48.dp) {
        val screen = compose.activity.resources.configuration
        val scale = minOf(1f, screen.screenWidthDp / size.width.value, screen.screenHeightDp / size.height.value)
        val container = AppContainer(compose.activity.applicationContext, demo = true)
        (container.engine as DemoSyncEngine).run {
            autoAdvance = false
            connectPendingDevices()
        }
        compose.setContent {
            val density = Density(LocalDensity.current.density * scale, fontScale)
            val bars = with(density) {
                WindowInsetsCompat.Builder()
                    .setInsets(WindowInsetsCompat.Type.statusBars(), Insets.of(0, 24.dp.roundToPx(), 0, 0))
                    .setInsets(WindowInsetsCompat.Type.navigationBars(), Insets.of(0, 0, 0, navigationBar.roundToPx()))
                    .build()
            }
            DeviceConfigurationOverride(DeviceConfigurationOverride.WindowInsets(bars)) {
                // Inside: the insets come with a view, which has the device's density.
                CompositionLocalProvider(LocalDensity provides density) {
                    Box(Modifier.requiredSize(size).testTag("window")) {
                        AvoskaTheme(darkTheme = dark) { AppNavigation(container, listOf(Screen.Files(DemoData.FOLDER_ID)), onExit = {}) }
                    }
                }
            }
        }
        // What the header and the transfer bar leave without the bar.
        if (fontScale > 1f) save("$name-none")
        compose.runOnIdle { container.backgroundVideo.value = video }
        val bar = compose.onNodeWithText(video.name).getUnclippedBoundsInRoot()
        val download = compose.onNodeWithText(compose.activity.getString(R.string.action_download_now)).getUnclippedBoundsInRoot()
        val onItsSide = size.width > size.height
        if (onItsSide) {
            assertTrue("the transfer bar at $download ends before the bar at $bar", download.right <= bar.left)
        } else {
            assertTrue("the transfer bar at $download ends above the bar at $bar", download.bottom <= bar.top)
        }
        assertTrue("the bar is inside the window", bar.bottom <= compose.onNodeWithTag("window").getUnclippedBoundsInRoot().bottom)
        assertTrue("the name leaves room for the buttons", bar.right <= control(R.string.playback_bar_pause).getUnclippedBoundsInRoot().left)
        if (scale == 1f) listOf(R.string.playback_bar_pause, R.string.playback_bar_stop).forEach {
            control(it).assertTouchWidthIsEqualTo(48.dp).assertTouchHeightIsEqualTo(48.dp)
        }
        save(name)
        // With large text the header takes the smallest phone's window, bar or no bar, until it is pushed away.
        if (fontScale > 1f) compose.onNodeWithText(DemoData.FOLDER_LABEL).performTouchInput { swipeUp(startY = centerY, endY = centerY - 600.dp.toPx()) }
        val transferBar = compose.onNodeWithText(compose.activity.getString(R.string.to_download, "").trim(), substring = true)
            .getUnclippedBoundsInRoot()
        listOf("Courses", "Series").forEach {
            val row = compose.onNodeWithText(it).getUnclippedBoundsInRoot()
            assertTrue("the row at $row is above the transfer bar at $transferBar", row.top >= 24.dp && row.bottom <= transferBar.top)
        }
        compose.runOnIdle { container.backgroundVideo.value = null }
        compose.onNodeWithText(video.name).assertDoesNotExist()
    }

    /** For dev/instrumented-tests.sh to collect. */
    private fun save(name: String) {
        val picture = compose.onNodeWithTag("window").captureToImage().asAndroidBitmap()
        File(compose.activity.filesDir, "$name.png").outputStream().use { picture.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private fun control(description: Int) = compose.onNodeWithContentDescription(compose.activity.getString(description))
}
