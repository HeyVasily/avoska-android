package app.avoska.ui.files

import androidx.compose.animation.core.animate
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * How far the Files header has scrolled away: a scroll down through the list moves it up first,
 * a scroll up brings it back before the list moves, and a fling takes it fully away or back.
 */
@Stable
internal class HeaderScroll(
    /** Pixels per second above which a fling decides the way the header settles. */
    private val flingVelocity: Float,
) {
    /** Pixels the header is moved up, from 0 (shown) to its height (hidden). */
    var hidden by mutableFloatStateOf(0f)
        private set

    /** The header's full height, from its last layout. */
    internal var height = 0
        private set

    /** The running settle animation; new input stops it. */
    private var settling: Job? = null

    /** Moves the header by [dy] (negative hides it); returns the part it took. */
    fun scrollBy(dy: Float): Float {
        settling?.cancel()
        val next = (hidden - dy).coerceIn(0f, height.toFloat())
        val used = hidden - next
        hidden = next
        return used
    }

    fun show() {
        settling?.cancel()
        hidden = 0f
    }

    /**
     * After a fling of [velocity], fully shown or hidden the way it went; a slow release leaves the
     * header where it is, so a header taller than the screen can be moved part of the way.
     */
    suspend fun settle(velocity: Float) {
        if (hidden <= 0f || hidden >= height || abs(velocity) < flingVelocity) return
        coroutineScope {
            val job = launch { animate(hidden, if (velocity < 0) height.toFloat() else 0f) { value, _ -> hidden = value } }
            settling = job
            job.join()
        }
    }

    /** For a list: it hides the header only while it can scroll on, so a short list keeps it. */
    fun connection(canScrollForward: () -> Boolean): NestedScrollConnection = object : NestedScrollConnection {
        override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
            if (available.y < 0 && !canScrollForward()) return Offset.Zero
            return Offset(0f, scrollBy(available.y))
        }

        override suspend fun onPostFling(consumed: Velocity, available: Velocity): Velocity {
            settle(consumed.y + available.y)
            return Velocity.Zero
        }
    }

    /** A header that grows while fully hidden stays fully hidden; one that shrinks never hides further than its height. */
    internal fun measured(height: Int) {
        val wasHidden = hidden > 0f && hidden >= this.height
        this.height = height
        if (wasHidden || hidden > height) hidden = height.toFloat()
    }
}

/**
 * The opaque header of Files: [content] slides up under the status bar by [scroll], and takes
 * only its visible height, so a Scaffold's list follows it without a gap. While [movable], a
 * drag on the header moves it too, so a header taller than the screen can be pushed away; focus
 * on one of its controls brings it back.
 */
@Composable
internal fun CollapsingHeader(scroll: HeaderScroll, movable: Boolean, content: @Composable ColumnScope.() -> Unit) {
    val drag = rememberDraggableState { scroll.scrollBy(it) }
    Column(
        Modifier
            .background(MaterialTheme.colorScheme.background)
            // The status bar stays covered; the bars inside no longer pad for it.
            .windowInsetsPadding(WindowInsets.statusBars),
    ) {
        Layout(
            content = { Column(Modifier.background(MaterialTheme.colorScheme.background), content = content) },
            modifier = Modifier
                .clipToBounds()
                .onFocusChanged { if (it.hasFocus) scroll.show() }
                .draggable(drag, Orientation.Vertical, enabled = movable, onDragStopped = { scroll.settle(it) }),
        ) { measurables, constraints ->
            val header = measurables.single().measure(constraints.copy(minHeight = 0, maxHeight = Constraints.Infinity))
            scroll.measured(header.height)
            val hidden = scroll.hidden.roundToInt().coerceIn(0, header.height)
            // Within the constraints: a taller layout would be centred by its parent, pushing its top off the screen.
            layout(header.width, (header.height - hidden).coerceAtMost(constraints.maxHeight)) { header.place(0, -hidden) }
        }
    }
}

/** Speed above which a release counts as a fling. */
private val FLING_VELOCITY = 100.dp

@Composable
internal fun rememberHeaderScroll(): HeaderScroll {
    val velocity = with(LocalDensity.current) { FLING_VELOCITY.toPx() }
    return remember(velocity) { HeaderScroll(velocity) }
}
