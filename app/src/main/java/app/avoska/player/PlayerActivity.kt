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
import androidx.lifecycle.Lifecycle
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
    /** There is no file to play any more. */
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
        // Full screen while the controls are hidden; a swipe from an edge shows the bars for a moment.
        WindowCompat.getInsetsController(window, window.decorView).systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        setContent {
            AvoskaTheme {
                target?.let {
                    PlayerScreen(it, missing, player, onBack = ::finish, onOpenWith = ::openWith, onSystemBars = ::showSystemBars)
                }
            }
        }
        // Kept until the screen goes, so a return shows the paused picture and controls at once.
        val connecting = MediaController.Builder(this, SessionToken(this, ComponentName(this, PlaybackService::class.java))).buildAsync()
        connection = connecting
        connecting.addListener({
            // Released, and so cancelled, when the screen went first.
            if (connection === connecting && !connecting.isCancelled) {
                player = connecting.get().also {
                    it.addListener(background)
                    if (lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) load(it)
                }
            }
        }, mainExecutor)
    }

    /** Another video, or the playback notification, which only brings the player back. */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        target = intent.target() ?: return
        setIntent(intent)
        playNow = !intent.hasExtra(RETURN)
        // A return from the background loads in onStart, which follows.
        if (lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) player?.let(::load)
    }

    override fun onStart() {
        super.onStart()
        container.visibleActivities++
        visiblePlayers++
        player?.let(::load)
    }

    /** The status and navigation bars show with the player's controls, so Back, Home and Recents can be reached. */
    private fun showSystemBars(show: Boolean) = WindowCompat.getInsetsController(window, window.decorView).run {
        if (show) show(WindowInsetsCompat.Type.systemBars()) else hide(WindowInsetsCompat.Type.systemBars())
    }

    private fun load(player: MediaController) {
        showPicture(player, true)
        loading?.cancel()
        loading = lifecycleScope.launch {
            val video = target ?: return@launch
            // The file can be gone, or be another one, since this screen was opened.
            val published = withContext(Dispatchers.IO) { video.published(container.engine::openTarget) }
            missing = !container.openVideo(published, resources.configuration.locales[0])
            if (published == null || missing) return@launch
            target = published
            if (playNow) player.play()
            playNow = false
        }
    }

    /**
     * Playback that starts while no player screen shows, from the notification or a headset, decodes only
     * the sound. A covered screen leaves the picture to a newer one that shows.
     */
    private val background = object : Player.Listener {
        override fun onIsPlayingChanged(isPlaying: Boolean) {
            if (isPlaying && visiblePlayers == 0) player?.let { showPicture(it, false) }
        }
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
        visiblePlayers--
        // Nobody sees the picture now, so only the sound is decoded. A paused video keeps its picture,
        // which costs nothing and shows at once on return.
        if (!isChangingConfigurations) player?.takeIf { it.isPlaying }?.let { showPicture(it, false) }
        loading?.cancel()
        super.onStop()
    }

    override fun onDestroy() {
        // Closed from the background, for example by a sync notification that opens Files.
        if (isFinishing && !stopped) stopPlayback()
        // A recreation clears its surface, which still shows. Otherwise the surface went with the window;
        // released first, the controller cannot clear the surface of a newer player screen when the view
        // lets it go.
        disconnect(clearSurface = isChangingConfigurations)
        super.onDestroy()
    }

    private var stopped = false

    private fun stopPlayback() {
        stopped = true
        // The service saves the position at once, so the same video can open again right away.
        container.stopPlayback()
        disconnect()
    }

    private fun disconnect(clearSurface: Boolean = true) {
        loading?.cancel()
        // Releasing the controller leaves the service drawing on this window, which is about to go.
        if (clearSurface) player?.clearVideoSurface()
        player = null
        connection?.let(MediaController::releaseFuture)
        connection = null
    }

    private fun openWith(): OpenResult {
        player?.pause()
        return FileOpener.open(this, target, chooseApp = true).also { if (it == OpenResult.OPENED) finish() }
    }

    companion object {
        /** Started player screens; only the main thread counts them. */
        private var visiblePlayers = 0

        /** In the notification's intent: show the video as it is, playing or paused. */
        private const val RETURN = "return"

        /** For the notification, with the extras of the video that plays; closes what is above the player. */
        internal fun returnIntent(context: Context, video: Bundle): Intent = Intent(context, PlayerActivity::class.java)
            .putExtras(video).putExtra(RETURN, true)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)

        fun intent(context: Context, target: OpenTarget): Intent = Intent(context, PlayerActivity::class.java).putTarget(target)
    }
}
