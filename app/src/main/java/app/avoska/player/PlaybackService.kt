package app.avoska.player

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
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
import app.avoska.engine.OpenTarget
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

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
    /** The open file of the video in the player. */
    private var pinned: PinnedVideo? = null
    private var saving: Job? = null
    private val notificationId = nextNotificationId()
    /** The service ends: its notification goes and Media3 posts it no more. */
    private var ending = false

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
                .setNotificationId(notificationId)
                .setChannelId(CHANNEL)
                .setChannelName(R.string.notification_channel_playback)
                .build()
                .apply { setSmallIcon(R.drawable.ic_video) },
        )
        // Reads files only, so playback cannot use the network; [open] gives each video its own source.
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
        session = MediaSession.Builder(this, player).setCallback(callback).build()
        container.openVideo = ::open
        container.stopPlayback = ::end
        registerReceiver(screenOff, IntentFilter(Intent.ACTION_SCREEN_OFF), RECEIVER_NOT_EXPORTED)
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession = session

    /** The user swiped the app away. */
    override fun onTaskRemoved(rootIntent: Intent?) = end()

    /**
     * Playback ends: the player was closed or the app swiped away. Android posts the notification of a
     * foreground service on its own thread, so a post Media3 asked for while the video played can come
     * after Media3 removed the notification at the service's end. Leaving the foreground with the
     * notification removes it after any such post. A video opened before the service is destroyed
     * lets Media3 post again ([open]).
     */
    private fun end() {
        ending = true
        stopForeground(STOP_FOREGROUND_REMOVE)
        pauseAllPlayersAndStopSelf()
    }

    /** Here and not in onUpdateNotification: once Media3's own was called, it updates regardless. */
    override fun onUpdateNotificationAsync(session: MediaSession, startInForegroundRequired: Boolean): ListenableFuture<Void?> =
        if (ending) Futures.immediateVoidFuture() else super.onUpdateNotificationAsync(session, startInForegroundRequired)

    override fun onDestroy() {
        ending = true
        container.openVideo = { _, _ -> false }
        container.stopPlayback = {}
        unregisterReceiver(screenOff)
        scope.cancel()
        savePosition()
        player.release()
        pinned?.close()
        session.release()
        super.onDestroy()
        // Media3 posts no update from now on, so this removal is the last word.
        getSystemService(NotificationManager::class.java).cancel(notificationId)
    }

    /**
     * Opens the file that is at the video's path now. The session stays as it is when it has this very
     * file; another file takes its place, paused where it stopped last time. False without a file, or
     * without a [video]: then the session has nothing to play either.
     */
    private suspend fun open(video: OpenTarget?, locale: Locale): Boolean {
        var spare: PinnedVideo? = null
        try {
            if (video != null) withContext(Dispatchers.IO) { spare = PinnedVideo.open(video.file) }
            val opened = spare
            if (video == null || opened == null) {
                clear()
                return false
            }
            // A player opened again before the closed one's service was destroyed plays on this one.
            ending = false
            if (player.playbackState != Player.STATE_IDLE && player.currentMediaItem?.mediaId == opened.key) return true
            player.pause()
            savePosition()
            val source = DefaultMediaSourceFactory(PinnedDataSource.Factory(opened)).createMediaSource(video.mediaItem(locale, opened.key))
            player.setMediaSource(source, container.playbackPositions.get(opened.key))
            spare = pinned
            pinned = opened
            player.prepare()
            return true
        } finally {
            // The file that was replaced, or the new one when it is not needed or the caller has gone.
            spare?.close()
        }
    }

    /** Only pausing would let a headset or the system's controls play on a video that is gone. */
    private fun clear() {
        player.pause()
        savePosition()
        player.stop()
        player.clearMediaItems()
        pinned?.close()
        pinned = null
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
        /** The notification returns to the video that plays now. */
        override fun onMediaItemTransition(item: MediaItem?, reason: Int) {
            val video = item?.requestMetadata?.extras ?: return
            val open = PlayerActivity.returnIntent(this@PlaybackService, video)
            val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            session.setSessionActivity(PendingIntent.getActivity(this@PlaybackService, 0, open, flags))
        }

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
        val key = player.currentMediaItem?.mediaId ?: return
        // Until the file is read, the position is the one it was opened with.
        if (player.playbackState == Player.STATE_IDLE) return
        val ended = player.playbackState == Player.STATE_ENDED
        val duration = player.duration.takeIf { it != C.TIME_UNSET }
        container.playbackPositions.set(key, if (ended) 0 else player.currentPosition, duration)
        // Not in the service's scope: the last position is written after the service ends.
        writes.launch { container.playbackPositions.write() }
    }

    internal companion object {
        const val CHANNEL = "playback"
        /** Above the transfer notifications, 710 to 718. */
        private const val FIRST_NOTIFICATION_ID = 1_000
        private const val NOTIFICATION_IDS = 1_000_000_000L

        /**
         * A new one for each service, also after the process restarts: Android 14 clears a closed player
         * by its notification's ID, some time later, and would stop a video opened meanwhile under the
         * same ID. The clock repeats an ID after 11 days.
         */
        private fun nextNotificationId() = FIRST_NOTIFICATION_ID + (SystemClock.elapsedRealtime() % NOTIFICATION_IDS).toInt()

        private const val SEEK_MS = 10_000L
        private const val SAVE_MS = 5_000L
        private val writes = CoroutineScope(Dispatchers.IO)
    }
}
