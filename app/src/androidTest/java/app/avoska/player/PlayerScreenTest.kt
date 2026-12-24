package app.avoska.player

import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Looper
import android.view.View
import androidx.activity.ComponentActivity
import androidx.annotation.OptIn
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.Player
import androidx.media3.common.SimpleBasePlayer
import androidx.media3.common.TrackGroup
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.PlayerView
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.avoska.R
import app.avoska.engine.OpenTarget
import app.avoska.open.OpenResult
import app.avoska.ui.theme.AvoskaTheme
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import kotlin.math.abs

@OptIn(UnstableApi::class)
@RunWith(AndroidJUnit4::class)
class PlayerScreenTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun aClosedMessageLeavesTheSystemBarsToTheControls() {
        var bars: Boolean? = null
        compose.setContent {
            AvoskaTheme {
                PlayerScreen(
                    OpenTarget(File(compose.activity.filesDir, "Clip.mp4"), "Clip.mp4"),
                    missing = false,
                    player = StillPlayer(sound = C.FORMAT_UNSUPPORTED_SUBTYPE),
                    onBack = {},
                    onOpenWith = { OpenResult.OPENED },
                    onSystemBars = { bars = it },
                )
            }
        }
        compose.onNodeWithText(compose.activity.getString(R.string.player_no_sound)).assertExists()
        // As after the controls' timeout or a tap on the video: the message keeps the bars and Back.
        compose.runOnUiThread { playerView().hideController() }
        compose.waitUntil("the controls hide", 10_000) { playerView().findViewById<View>(androidx.media3.ui.R.id.exo_controller).visibility != View.VISIBLE }
        compose.waitForIdle()
        assertTrue("the bars show with the message", bars == true)
        compose.onNodeWithContentDescription(compose.activity.getString(R.string.back)).assertExists()

        compose.onNodeWithText(compose.activity.getString(R.string.close)).performClick()
        compose.waitUntil("the bars hide with the message", 10_000) { bars == false }
        compose.onNodeWithContentDescription(compose.activity.getString(R.string.back)).assertDoesNotExist()
    }

    /** Sizes of a common phone and of the smallest one, upright and on its side. A side can go past the test's window. */
    @Test
    fun theOnlyButtonInTheMiddleFitsBetweenTheBarsAndLeavesTheEdgesToTaps() {
        var size by mutableStateOf(DpSize(400.dp, 700.dp))
        // Paused, so the controls stay.
        val player = StillPlayer(sound = C.FORMAT_HANDLED, playing = false)
        compose.setContent {
            AvoskaTheme {
                CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, fontScale = 2f)) {
                    Box(Modifier.requiredSize(size).testTag("player")) {
                        PlayerScreen(
                            OpenTarget(File(compose.activity.filesDir, "Clip.mp4"), "A long name of a video from a trip.mp4"),
                            missing = false, player = player, onBack = {}, onOpenWith = { OpenResult.OPENED }, onSystemBars = {},
                        )
                    }
                }
            }
        }
        val density = compose.density.density
        listOf(DpSize(400.dp, 700.dp), DpSize(320.dp, 568.dp), DpSize(568.dp, 320.dp)).forEach { next ->
            compose.runOnIdle { size = next }
            compose.waitUntil("the player is $next", 10_000) { abs(playerView().width - next.width.value * density) < 2 }
            compose.waitForIdle()
            compose.runOnUiThread {
                val view = playerView()
                val button = bounds(view.findViewById(androidx.media3.ui.R.id.exo_play_pause))
                val timeBar = bounds(view.findViewById(androidx.media3.ui.R.id.exo_progress))
                val whole = bounds(view)
                val at = "$next: button $button, time bar $timeBar, player $whole"
                assertTrue(at, button.width() >= (if (next.width == 400.dp) 128 else 96) * density - 1)
                assertTrue(at, button.left >= whole.left + whole.width() / 3 && button.right <= whole.right - whole.width() / 3)
                assertTrue(at, button.bottom <= timeBar.top + 1)
                listOf(androidx.media3.ui.R.id.exo_rew_with_amount, androidx.media3.ui.R.id.exo_ffwd_with_amount).forEach {
                    assertTrue("no seek button beside it", view.findViewById<View>(it)?.isShown != true)
                }
            }
            val back = compose.onNodeWithContentDescription(compose.activity.getString(R.string.back)).getUnclippedBoundsInRoot()
            val root = IntArray(2)
            compose.runOnUiThread {
                compose.activity.findViewById<View>(android.R.id.content).getLocationInWindow(root)
                val button = bounds(playerView().findViewById(androidx.media3.ui.R.id.exo_play_pause))
                assertTrue("$next: under the top bar", button.top >= root[1] + back.bottom.value * density - 1)
            }
            if (next.width == 320.dp) {
                val picture = compose.onNodeWithTag("player").captureToImage().asAndroidBitmap()
                File(compose.activity.filesDir, "player-small.png").outputStream().use { picture.compress(Bitmap.CompressFormat.PNG, 100, it) }
            }
        }
    }

    private fun bounds(view: View) = IntArray(2).also(view::getLocationInWindow).let { (x, y) -> Rect(x, y, x + view.width, y + view.height) }

    private fun playerView(): PlayerView = compose.activity.findViewById<View>(androidx.media3.ui.R.id.exo_controller).parent as PlayerView

    /** Shows a video of two minutes; [sound] says whether the phone can decode its sound. */
    private class StillPlayer(sound: Int, private val playing: Boolean = true) : SimpleBasePlayer(Looper.getMainLooper()) {
        override fun getState(): State = State.Builder()
            .setAvailableCommands(
                Player.Commands.Builder()
                    .addAll(Player.COMMAND_PLAY_PAUSE, Player.COMMAND_GET_TRACKS, Player.COMMAND_GET_TIMELINE, Player.COMMAND_GET_CURRENT_MEDIA_ITEM)
                    .build(),
            )
            .setPlaylist(listOf(MediaItemData.Builder("clip").setTracks(tracks).setDurationUs(120_000_000).build()))
            .setPlaybackState(Player.STATE_READY)
            .setPlayWhenReady(playing, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
            .build()

        override fun handleSetPlayWhenReady(playWhenReady: Boolean): ListenableFuture<*> = Futures.immediateVoidFuture()

        private val tracks = Tracks(
            listOf(
                group(MimeTypes.VIDEO_H264, C.FORMAT_HANDLED),
                group(MimeTypes.AUDIO_AC4, sound),
            ),
        )

        private fun group(mime: String, support: Int) = Tracks.Group(
            TrackGroup(Format.Builder().setSampleMimeType(mime).build()),
            false,
            intArrayOf(support),
            booleanArrayOf(support == C.FORMAT_HANDLED),
        )
    }
}
