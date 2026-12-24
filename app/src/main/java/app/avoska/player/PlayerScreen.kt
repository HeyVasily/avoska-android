package app.avoska.player

import android.view.View
import android.view.ViewGroup
import androidx.annotation.OptIn
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.exclude
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsIgnoringVisibility
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.ViewCompat
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.PlayerView
import app.avoska.R
import app.avoska.engine.OpenTarget
import app.avoska.open.FileOpener
import app.avoska.open.OpenResult
import app.avoska.ui.common.TextAndActions
import app.avoska.ui.files.NoPlayerDialog
import kotlinx.coroutines.delay
import kotlin.math.abs

/** What keeps the video from playing in full. Only a missing file cannot open in another app either. */
private enum class Problem(val text: Int) {
    MISSING(R.string.message_file_missing),
    CANNOT_PLAY(R.string.player_cannot_play),
    NO_PICTURE(R.string.player_no_picture),
    NO_SOUND(R.string.player_no_sound),
}

private fun problem(player: Player, target: OpenTarget): Problem? {
    if (player.playerError != null) return if (target.file.isFile) Problem.CANNOT_PLAY else Problem.MISSING
    if (player.playbackState != Player.STATE_READY && player.playbackState != Player.STATE_ENDED) return null
    val tracks = player.currentTracks
    // The picture's own track can be off while the player is in the background, so this asks what could play.
    val picture = tracks.isTypeSupported(C.TRACK_TYPE_VIDEO, /* allowExceedsCapabilities = */ true)
    val sound = tracks.isTypeSupported(C.TRACK_TYPE_AUDIO, /* allowExceedsCapabilities = */ true)
    return when {
        !picture -> if (sound) Problem.NO_PICTURE else Problem.CANNOT_PLAY
        !sound && tracks.containsType(C.TRACK_TYPE_AUDIO) -> Problem.NO_SOUND
        else -> null
    }
}

@OptIn(UnstableApi::class)
@Composable
internal fun PlayerScreen(
    target: OpenTarget,
    missing: Boolean,
    player: Player?,
    onBack: () -> Unit,
    onOpenWith: () -> OpenResult,
    onSystemBars: (show: Boolean) -> Unit,
) {
    val context = LocalContext.current
    // The view shows its controls as it is created, and reports every change.
    var controls by remember { mutableStateOf(true) }
    var playing by remember { mutableStateOf(false) }
    var playback by remember(target) { mutableStateOf<Problem?>(null) }
    val problem = if (missing) Problem.MISSING else playback
    // Only this message is closed: a later, different problem shows.
    var dismissed by rememberSaveable(target.file.path) { mutableStateOf<Problem?>(null) }
    // Null without the dialog; true once nothing could open VLC's page.
    var noPlayer by rememberSaveable { mutableStateOf<Boolean?>(null) }
    var tapSeek by remember { mutableStateOf<SeekFeedback?>(null) }
    LaunchedEffect(tapSeek) {
        if (tapSeek != null) {
            delay(TapSeek.SERIES_MS + FEEDBACK_AFTER_MS)
            tapSeek = null
        }
    }

    DisposableEffect(player, target) {
        val listener = object : Player.Listener {
            override fun onEvents(player: Player, events: Player.Events) {
                playing = player.isPlaying
                playback = problem(player, target)
            }
        }
        player?.let {
            playing = it.isPlaying
            playback = problem(it, target)
            it.addListener(listener)
        }
        onDispose { player?.removeListener(listener) }
    }
    LaunchedEffect(player, problem) {
        if (problem == Problem.CANNOT_PLAY) player?.pause()
    }
    // A message until it is closed; one that nothing plays without has no Close.
    val message = problem?.takeUnless { it == dismissed }
    // Back and the name show with the controls or a message, and Android's navigation with them.
    val bars = controls || message != null
    LaunchedEffect(bars) { onSystemBars(bars) }
    // Where the system bars are whether they show or not, so nothing moves as they appear. The video stays
    // where it is; only the controls keep clear of the bars.
    val clear = WindowInsets.systemBarsIgnoringVisibility
    val density = LocalDensity.current
    val controlsInsets = clear.exclude(WindowInsets.displayCutout).let {
        Insets(it.getLeft(density, LayoutDirection.Ltr), it.getTop(density), it.getRight(density, LayoutDirection.Ltr), it.getBottom(density))
    }

    BoxWithConstraints(Modifier.fillMaxSize().background(Color.Black).windowInsetsPadding(WindowInsets.displayCutout)) {
        val playPause = placePlayPause(constraints.maxWidth, constraints.maxHeight, controlsInsets, density.density)
        // Controls and subtitles would do nothing for a video that cannot play.
        if (problem != Problem.CANNOT_PLAY && problem != Problem.MISSING) {
            AndroidView(
                factory = {
                    TapSeekPlayerView(it).apply {
                        onSeek = { forward, seek, x, y -> tapSeek = SeekFeedback(forward, seek.total, Offset(x, y), (tapSeek?.taps ?: 0) + 1) }
                        setShowSubtitleButton(true)
                        setShowPreviousButton(false)
                        setShowNextButton(false)
                        // Taps at the edges and the time bar seek.
                        setShowRewindButton(false)
                        setShowFastForwardButton(false)
                        setShowBuffering(PlayerView.SHOW_BUFFERING_WHEN_PLAYING)
                        setEnableComposeSurfaceSyncWorkaround(true)
                        setControllerVisibilityListener(
                            PlayerView.ControllerVisibilityListener { visibility -> controls = visibility == View.VISIBLE },
                        )
                        // The shade behind the controls still covers the whole video, under the bars too.
                        findViewById<ViewGroup>(androidx.media3.ui.R.id.exo_controller)?.clipToPadding = false
                        findViewById<View>(androidx.media3.ui.R.id.exo_play_pause)
                            ?.setBackgroundResource(R.drawable.player_play_pause_background)
                        addSeekActions()
                        // So the controls and the bars show together whenever the screen opens.
                        showController()
                    }
                },
                update = {
                    it.player = player
                    it.keepScreenOn = playing
                    it.findViewById<View>(androidx.media3.ui.R.id.exo_controller)
                        ?.setPadding(controlsInsets.left, controlsInsets.top, controlsInsets.right, controlsInsets.bottom)
                    it.place(playPause)
                },
                onRelease = { it.player = null },
                modifier = Modifier.fillMaxSize(),
            )
            tapSeek?.let { SeekOverlay(it) }
        }
        Column(Modifier.fillMaxWidth()) {
            if (bars) {
                Row(
                    // The shade goes under the status bar, its content below it.
                    Modifier.fillMaxWidth().background(Color.Black.copy(alpha = 0.6f))
                        .windowInsetsPadding(clear.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal)),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconButton(onClick = onBack) {
                        Icon(painterResource(R.drawable.ic_back), stringResource(R.string.back), tint = Color.White)
                    }
                    Text(target.name, color = Color.White, fontSize = 18.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            message?.let {
                ProblemCard(
                    it,
                    Modifier.windowInsetsPadding(clear.only(WindowInsetsSides.Horizontal)),
                    onOpenWith = { if (onOpenWith() == OpenResult.NO_APP) noPlayer = false },
                    onClose = { dismissed = it },
                )
            }
        }
    }
    noPlayer?.let { showAddress ->
        NoPlayerDialog(
            showAddress = showAddress,
            onGetVlc = { noPlayer = if (FileOpener.getVlc(context)) null else true },
            onDismiss = { noPlayer = null },
        )
    }
}

/** Puts Media3's play and pause where [placePlayPause] says. */
@OptIn(UnstableApi::class)
private fun PlayerView.place(place: PlayPausePlace) {
    val button = findViewById<View>(androidx.media3.ui.R.id.exo_play_pause) ?: return
    // Media3 moves the buttons in the middle only by their opacity, so this stays.
    findViewById<View>(androidx.media3.ui.R.id.exo_center_controls)?.translationY = place.shift
    if (button.layoutParams.width == place.size && button.layoutParams.height == place.size) return
    button.layoutParams = button.layoutParams.apply {
        width = place.size
        height = place.size
    }
    button.setPadding(place.iconPadding, place.iconPadding, place.iconPadding, place.iconPadding)
}

/**
 * TalkBack's swipes on the time bar move by a twentieth of the video, minutes in a film. Its actions menu
 * offers the session's 10 seconds too.
 */
@OptIn(UnstableApi::class)
private fun PlayerView.addSeekActions() {
    val timeBar = findViewById<View>(androidx.media3.ui.R.id.exo_progress) ?: return
    ViewCompat.addAccessibilityAction(timeBar, context.getString(R.string.player_back_10)) { _, _ ->
        player?.seekBack()
        true
    }
    ViewCompat.addAccessibilityAction(timeBar, context.getString(R.string.player_forward_10)) { _, _ ->
        player?.seekForward()
        true
    }
}

/** The feedback of a [TapSeek] series: its side, signed amount so far, and the latest tap. */
private data class SeekFeedback(val forward: Boolean, val total: Long, val tap: Offset, val taps: Int)

/** How long the overlay stays after the series has ended. */
private const val FEEDBACK_AFTER_MS = 300L

/** A shade over the series' third of the video with the amount, and a ripple from each tap. */
@Composable
private fun SeekOverlay(feedback: SeekFeedback) {
    val ripple = remember { Animatable(0f) }
    LaunchedEffect(feedback.taps) {
        ripple.snapTo(0f)
        ripple.animateTo(1f, tween(RIPPLE_MS))
    }
    val text = stringResource(
        if (feedback.forward) R.string.player_seek_forward else R.string.player_seek_back,
        (abs(feedback.total) + 500) / 1_000,
    )
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val side = Modifier.fillMaxHeight().width(maxWidth / 3).align(if (feedback.forward) Alignment.CenterEnd else Alignment.CenterStart)
        // The shade bulges toward the middle, as the edge of a circle.
        val bulge = if (feedback.forward) {
            RoundedCornerShape(topStartPercent = 50, bottomStartPercent = 50)
        } else {
            RoundedCornerShape(topEndPercent = 50, bottomEndPercent = 50)
        }
        Box(side.clip(bulge).background(Color.White.copy(alpha = 0.12f)), contentAlignment = Alignment.Center) {
            Text(text, color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.Medium)
        }
        Canvas(Modifier.fillMaxSize()) {
            val progress = ripple.value
            drawCircle(
                Color.White.copy(alpha = 0.3f * (1 - progress)),
                radius = size.minDimension / 4 * (0.3f + 0.7f * progress),
                center = feedback.tap,
            )
        }
    }
}

private const val RIPPLE_MS = 400

@Composable
private fun ProblemCard(problem: Problem, modifier: Modifier, onOpenWith: () -> Unit, onClose: () -> Unit) {
    Surface(
        modifier.fillMaxWidth().padding(16.dp),
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
    ) {
        TextAndActions(
            text = { Text(stringResource(problem.text), fontSize = 15.sp, lineHeight = 22.sp) },
            modifier = Modifier.padding(start = 16.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
        ) {
            // Nothing plays without the card's reason, so only a partly playing video can hide it.
            if (problem == Problem.NO_PICTURE || problem == Problem.NO_SOUND) {
                TextButton(onClick = onClose) { Text(stringResource(R.string.close), fontSize = 15.sp) }
            }
            if (problem != Problem.MISSING) {
                TextButton(onClick = onOpenWith) { Text(stringResource(R.string.action_open_with), fontSize = 15.sp) }
            }
        }
    }
}
