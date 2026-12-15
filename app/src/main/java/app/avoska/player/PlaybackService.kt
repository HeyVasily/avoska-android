package app.avoska.player

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.FileDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.session.DefaultMediaNotificationProvider
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import app.avoska.AppContainer
import app.avoska.AvoskaApp
import app.avoska.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Plays the video that [PlayerActivity] puts in its session and keeps playing when the screen turns
 * off or the app goes to the background. Media3 runs it in the foreground, with the media
 * notification, while a video plays; some time after a pause Android may end it.
 */
@OptIn(UnstableApi::class)
class PlaybackService : MediaSessionService() {
    private val scope = MainScope()
    private lateinit var container: AppContainer
    private lateinit var player: ExoPlayer
    private lateinit var session: MediaSession
    private var saving: Job? = null

    private val screenOff = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (!container.settings.preferences.value.playWithScreenOff) player.pause()
        }
    }

    override fun onCreate() {
        super.onCreate()
        container = (application as AvoskaApp).container()
        setMediaNotificationProvider(
            DefaultMediaNotificationProvider.Builder(this)
                .setNotificationId(nextNotificationId())
                .setChannelId(CHANNEL)
                .setChannelName(R.string.notification_channel_playback)
                .build()
                .apply { setSmallIcon(R.drawable.ic_video) },
        )
        // Reads files only, so playback cannot use the network.
        player = ExoPlayer.Builder(this, DefaultMediaSourceFactory(FileDataSource.Factory()))
            .setAudioAttributes(
                AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(),
                /* handleAudioFocus = */ true,
            )
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_LOCAL)
            .setSeekBackIncrementMs(SEEK_MS)
            .setSeekForwardIncrementMs(SEEK_MS)
            .build()
        player.addListener(listener)
        val open = Intent(this, PlayerActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        session = MediaSession.Builder(this, player)
            .setCallback(callback)
            .setSessionActivity(PendingIntent.getActivity(this, 0, open, PendingIntent.FLAG_IMMUTABLE))
            .build()
        container.stopPlayback = ::pauseAllPlayersAndStopSelf
        registerReceiver(screenOff, IntentFilter(Intent.ACTION_SCREEN_OFF), RECEIVER_NOT_EXPORTED)
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession = session

    /** The user swiped the app away. */
    override fun onTaskRemoved(rootIntent: Intent?) = pauseAllPlayersAndStopSelf()

    override fun onDestroy() {
        container.stopPlayback = {}
        unregisterReceiver(screenOff)
        scope.cancel()
        savePosition()
        player.release()
        session.release()
        super.onDestroy()
    }

    private val callback = object : MediaSession.Callback {
        /** Other apps and the system control playback; only this app chooses what plays. */
        override fun onConnect(session: MediaSession, controller: MediaSession.ControllerInfo): MediaSession.ConnectionResult {
            if (controller.packageName == packageName) return super.onConnect(session, controller)
            val commands = MediaSession.ConnectionResult.DEFAULT_PLAYER_COMMANDS.buildUpon()
                .removeAll(Player.COMMAND_SET_MEDIA_ITEM, Player.COMMAND_CHANGE_MEDIA_ITEMS)
                .build()
            return MediaSession.ConnectionResult.AcceptedResultBuilder(session).setAvailablePlayerCommands(commands).build()
        }
    }

    private val listener = object : Player.Listener {
        override fun onIsPlayingChanged(isPlaying: Boolean) {
            saving?.cancel()
            if (isPlaying) {
                saving = scope.launch {
                    while (isActive) {
                        delay(SAVE_MS)
                        savePosition()
                    }
                }
            } else {
                savePosition()
            }
        }

        override fun onPositionDiscontinuity(old: Player.PositionInfo, new: Player.PositionInfo, reason: Int) {
            if (reason == Player.DISCONTINUITY_REASON_SEEK) savePosition()
        }
    }

    private fun savePosition() {
        val id = player.currentMediaItem?.mediaId.orEmpty()
        // Until the file is read, the position is the one it was opened with.
        if (id.isEmpty() || player.playbackState == Player.STATE_IDLE) return
        val ended = player.playbackState == Player.STATE_ENDED
        val duration = player.duration.takeIf { it != C.TIME_UNSET }
        container.playbackPositions.set(id, if (ended) 0 else player.currentPosition, duration)
        // Not in the service's scope: the last position is written after the service ends.
        writes.launch { container.playbackPositions.write() }
    }

    internal companion object {
        const val CHANNEL = "playback"
        /** Apart from the transfer notifications, 710 to 718. */
        private const val FIRST_NOTIFICATION_ID = 730
        private const val NOTIFICATION_IDS = 10
        private var services = 0

        /**
         * A new one for each service: Android 14 clears a closed player by its notification's ID, some
         * time later, and would stop a video opened meanwhile under the same ID.
         */
        private fun nextNotificationId() = FIRST_NOTIFICATION_ID + services++ % NOTIFICATION_IDS

        private const val SEEK_MS = 10_000L
        private const val SAVE_MS = 10_000L
        private val writes = CoroutineScope(Dispatchers.IO)
    }
}
