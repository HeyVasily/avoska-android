package app.avoska.player

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import app.avoska.AppContainer
import app.avoska.AvoskaApp
import app.avoska.engine.OpenTarget
import app.avoska.open.FileOpener
import app.avoska.open.OpenResult
import app.avoska.ui.theme.AvoskaTheme
import com.google.common.util.concurrent.ListenableFuture

/**
 * Shows a video from the device full screen. [PlaybackService] plays it, so the sound goes on when
 * the user leaves with Home or the screen turns off. Closing the player ends playback.
 */
class PlayerActivity : ComponentActivity() {
    private lateinit var container: AppContainer
    private var target by mutableStateOf<OpenTarget?>(null)
    private var player by mutableStateOf<MediaController?>(null)
    private var connection: ListenableFuture<MediaController>? = null
    /** Play as soon as the video is loaded: the user has just opened it. */
    private var playNow = false

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge(SystemBarStyle.dark(Color.TRANSPARENT), SystemBarStyle.dark(Color.TRANSPARENT))
        super.onCreate(savedInstanceState)
        container = (application as AvoskaApp).container()
        target = intent.target()
        if (target == null) {
            finish() // The notification of a player that is already gone.
            return
        }
        playNow = savedInstanceState == null
        WindowCompat.getInsetsController(window, window.decorView).apply {
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            hide(WindowInsetsCompat.Type.systemBars())
        }
        setContent {
            AvoskaTheme {
                target?.let { PlayerScreen(it, player, onBack = ::finish, onOpenWith = ::openWith) }
            }
        }
    }

    /** The playback notification comes without a video and only brings the player back. */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        target = intent.target() ?: return
        setIntent(intent)
        playNow = true
        player?.let(::load)
    }

    override fun onStart() {
        super.onStart()
        container.visibleActivities++
        val connecting = MediaController.Builder(this, SessionToken(this, ComponentName(this, PlaybackService::class.java))).buildAsync()
        connection = connecting
        connecting.addListener({
            // Released, and so cancelled, when the activity stopped first.
            if (connection === connecting && !connecting.isCancelled) {
                player = connecting.get().also(::load)
            }
        }, mainExecutor)
    }

    private fun load(player: MediaController) {
        val video = target ?: return
        showPicture(player, true)
        if (player.currentMediaItem?.requestMetadata?.mediaUri != video.uri) {
            val position = video.contentId?.let(container.playbackPositions::get) ?: 0
            player.setMediaItem(video.mediaItem(resources.configuration.locales[0]), position)
        }
        if (player.playbackState == Player.STATE_IDLE) player.prepare()
        if (playNow) player.play()
        playNow = false
    }

    private fun showPicture(player: Player, show: Boolean) {
        player.trackSelectionParameters =
            player.trackSelectionParameters.buildUpon().setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, !show).build()
    }

    override fun onPause() {
        super.onPause()
        // Here and not in onStop or onDestroy, which can run after another video has opened.
        if (isFinishing) stopPlayback()
    }

    override fun onStop() {
        container.visibleActivities--
        // Nobody sees the picture now, so only the sound is decoded.
        if (!isChangingConfigurations) player?.let { showPicture(it, false) }
        disconnect()
        super.onStop()
    }

    override fun onDestroy() {
        // Closed from the background, for example by a sync notification that opens Files.
        if (isFinishing && !stopped) stopPlayback()
        super.onDestroy()
    }

    private var stopped = false

    private fun stopPlayback() {
        stopped = true
        // The service saves the position at once, so the same video can open again right away.
        container.stopPlayback()
        disconnect()
    }

    private fun disconnect() {
        // Releasing the controller leaves the service drawing on this window, which is about to go.
        player?.clearVideoSurface()
        player = null
        connection?.let(MediaController::releaseFuture)
        connection = null
    }

    private fun openWith(): OpenResult {
        player?.pause()
        return FileOpener.open(this, target, chooseApp = true).also { if (it == OpenResult.OPENED) finish() }
    }

    companion object {
        fun intent(context: Context, target: OpenTarget): Intent = Intent(context, PlayerActivity::class.java).putTarget(target)
    }
}
