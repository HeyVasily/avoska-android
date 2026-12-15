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
import androidx.lifecycle.lifecycleScope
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Shows a video from the device full screen. [PlaybackService] plays it, so the sound goes on when
 * the user leaves with Home or the screen turns off. Closing the player ends playback.
 */
class PlayerActivity : ComponentActivity() {
    private lateinit var container: AppContainer
    private var target by mutableStateOf<OpenTarget?>(null)
    /** The engine no longer has the file. */
    private var missing by mutableStateOf(false)
    private var player by mutableStateOf<MediaController?>(null)
    private var connection: ListenableFuture<MediaController>? = null
    private var loading: Job? = null
    /** Play as soon as the video is loaded: the user has just opened it. */
    private var playNow = false

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge(SystemBarStyle.dark(Color.TRANSPARENT), SystemBarStyle.dark(Color.TRANSPARENT))
        super.onCreate(savedInstanceState)
        container = (application as AvoskaApp).container()
        target = intent.target()
        if (target == null) {
            stopped = true // Nothing to show, and no playback of its own to end.
            finish()
            return
        }
        playNow = savedInstanceState == null && !intent.hasExtra(RETURN)
        WindowCompat.getInsetsController(window, window.decorView).apply {
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            hide(WindowInsetsCompat.Type.systemBars())
        }
        setContent {
            AvoskaTheme {
                target?.let { PlayerScreen(it, missing, player, onBack = ::finish, onOpenWith = ::openWith) }
            }
        }
    }

    /** Another video, or the playback notification, which only brings the player back. */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        target = intent.target() ?: return
        setIntent(intent)
        playNow = !intent.hasExtra(RETURN)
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
        showPicture(player, true)
        loading?.cancel()
        loading = lifecycleScope.launch {
            var video = target ?: return@launch
            if (!player.has(video)) {
                // Android may have kept this screen while an update replaced the file.
                val published = withContext(Dispatchers.IO) { video.published(container.engine::openTarget) }
                missing = published == null
                if (published == null) {
                    player.pause()
                    return@launch
                }
                video = published
                target = video
            }
            missing = false
            if (!player.has(video)) {
                val position = video.contentId?.let(container.playbackPositions::get) ?: 0
                player.setMediaItem(video.mediaItem(resources.configuration.locales[0]), position)
                player.prepare()
            }
            if (playNow) player.play()
            playNow = false
        }
    }

    /** The session has this content of this file open, and not only its name. */
    private fun Player.has(video: OpenTarget): Boolean = playbackState != Player.STATE_IDLE &&
        currentMediaItem?.let { it.requestMetadata.mediaUri == video.uri && it.mediaId == video.contentId.orEmpty() } == true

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
        loading?.cancel()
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
        /** In the notification's intent: show the video as it is, playing or paused. */
        private const val RETURN = "return"

        /** For the notification, with the extras of the video that plays; closes what is above the player. */
        internal fun returnIntent(context: Context, video: Bundle): Intent = Intent(context, PlayerActivity::class.java)
            .putExtras(video).putExtra(RETURN, true)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)

        fun intent(context: Context, target: OpenTarget): Intent = Intent(context, PlayerActivity::class.java).putTarget(target)
    }
}
