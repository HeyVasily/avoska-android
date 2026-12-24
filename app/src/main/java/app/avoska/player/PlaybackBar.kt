package app.avoska.player

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.MutableIntState
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.avoska.R

/**
 * What the app's screens know of the bar of a video that plays without its player screen. [beside] draws
 * it: on a low window the transfer bar shows it at its end, so that the two leave room for the list.
 * [transferBars] counts the transfer bars on the screen.
 */
internal class PlaybackBarPlace(val transferBars: MutableIntState, val beside: (@Composable (Modifier) -> Unit)?)

internal val LocalPlaybackBarPlace = compositionLocalOf<PlaybackBarPlace?> { null }

/**
 * The app's screens with the bar of [video] under them, or beside their transfer bar on a low window. The
 * screens end where the bar begins, so it covers nothing.
 */
@Composable
internal fun WithPlaybackBar(
    video: BackgroundVideo?,
    onReturn: (BackgroundVideo) -> Unit,
    onPlayOrPause: () -> Unit,
    onStop: () -> Unit,
    screens: @Composable () -> Unit,
) {
    var height by remember { mutableIntStateOf(0) }
    val transferBars = remember { mutableIntStateOf(0) }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        // Such as a phone on its side.
        val low = maxHeight < 480.dp && maxWidth >= 600.dp
        val controls = video?.let {
            @Composable { modifier: Modifier -> PlaybackControls(it, { onReturn(it) }, onPlayOrPause, onStop, modifier) }
        }
        val under = controls?.takeUnless { low && transferBars.intValue > 0 }
        // The bar keeps clear of the navigation bar for the screens, and a keyboard covers the bar first.
        val underScreens =
            if (under == null) WindowInsets() else playbackBarEdges.only(WindowInsetsSides.Bottom).union(WindowInsets(bottom = height))
        Column(Modifier.fillMaxSize()) {
            Box(Modifier.weight(1f).consumeWindowInsets(underScreens)) {
                CompositionLocalProvider(LocalPlaybackBarPlace provides PlaybackBarPlace(transferBars, controls.takeIf { low }), content = screens)
            }
            under?.let {
                Surface(Modifier.fillMaxWidth().onSizeChanged { size -> height = size.height }, color = MaterialTheme.colorScheme.surfaceContainer) {
                    Column {
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                        it(Modifier.windowInsetsPadding(playbackBarEdges))
                    }
                }
            }
        }
    }
}

/** What a bar at the bottom of the window keeps clear of. */
internal val playbackBarEdges
    @Composable get() = WindowInsets.systemBars.union(WindowInsets.displayCutout).only(WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom)

/** Controls a video that plays, or waits, without its player screen; as low as its touch targets. */
@Composable
private fun PlaybackControls(video: BackgroundVideo, onReturn: () -> Unit, onPlayOrPause: () -> Unit, onStop: () -> Unit, modifier: Modifier) {
    Row(modifier.padding(end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(
            Modifier.weight(1f)
                .clickable(onClickLabel = stringResource(R.string.playback_bar_return), role = Role.Button, onClick = onReturn)
                .heightIn(min = 48.dp)
                .padding(start = 20.dp, end = 8.dp),
            contentAlignment = Alignment.CenterStart,
        ) {
            Text(video.name, color = MaterialTheme.colorScheme.onSurface, fontSize = 16.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        IconButton(onClick = onPlayOrPause) {
            Icon(
                painterResource(if (video.playing) R.drawable.ic_pause else R.drawable.ic_play),
                stringResource(if (video.playing) R.string.playback_bar_pause else R.string.playback_bar_play),
                tint = MaterialTheme.colorScheme.onSurface,
            )
        }
        IconButton(onClick = onStop) {
            Icon(
                painterResource(R.drawable.ic_close),
                stringResource(R.string.playback_bar_stop),
                tint = MaterialTheme.colorScheme.onSurface,
            )
        }
    }
}
