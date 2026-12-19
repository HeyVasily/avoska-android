package app.avoska.player

import android.os.Looper
import android.view.View
import androidx.activity.ComponentActivity
import androidx.annotation.OptIn
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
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
                    player = SoundlessPlayer(),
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

    private fun playerView(): PlayerView = compose.activity.findViewById<View>(androidx.media3.ui.R.id.exo_controller).parent as PlayerView

    /** Plays a video whose sound the phone cannot decode. */
    private class SoundlessPlayer : SimpleBasePlayer(Looper.getMainLooper()) {
        override fun getState(): State = State.Builder()
            .setAvailableCommands(
                Player.Commands.Builder()
                    .addAll(Player.COMMAND_GET_TRACKS, Player.COMMAND_GET_TIMELINE, Player.COMMAND_GET_CURRENT_MEDIA_ITEM)
                    .build(),
            )
            .setPlaylist(listOf(MediaItemData.Builder("clip").setTracks(tracks).build()))
            .setPlaybackState(Player.STATE_READY)
            .setPlayWhenReady(true, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
            .build()

        override fun handleSetPlayWhenReady(playWhenReady: Boolean): ListenableFuture<*> = Futures.immediateVoidFuture()

        private val tracks = Tracks(
            listOf(
                group(MimeTypes.VIDEO_H264, C.FORMAT_HANDLED),
                group(MimeTypes.AUDIO_AC4, C.FORMAT_UNSUPPORTED_SUBTYPE),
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
