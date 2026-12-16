package app.avoska.player

import android.content.Context
import android.view.MotionEvent
import android.view.ViewConfiguration
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.PlayerView
import kotlin.math.abs

/**
 * Media3's player view with [TapSeek] in the left and right thirds. Only taps that no control takes
 * reach it. A single tap there shows or hides the controls once no second tap can follow; the
 * center third and accessibility services keep the view's own behaviour.
 */
@OptIn(UnstableApi::class)
internal class TapSeekPlayerView(context: Context) : PlayerView(context) {
    /** A tap of a series sought on the side [forward], at [x], [y] in this view. */
    var onSeek: ((forward: Boolean, seek: TapSeek.Seek, x: Float, y: Float) -> Unit)? = null

    private val doubleTapMs = ViewConfiguration.getDoubleTapTimeout().toLong()
    private val seek = TapSeek(doubleTapMs)
    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    /** The side of the touch in progress, null when the view handles the touch itself. */
    private var side: Boolean? = null
    /** The touch reached [onTouchEvent]: no control took it. */
    private var reached = false
    /** The touch went down as the second tap of a double tap, so the first one's toggle waits for it. */
    private var held = false
    private var dragged = false
    private var downX = 0f
    private var downY = 0f
    private val singleTap = Runnable { performClick() }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) reached = false
        val handled = super.dispatchTouchEvent(event)
        if (event.actionMasked == MotionEvent.ACTION_DOWN && !reached) {
            // A control took the touch: the controls stay as they are, and no series runs through it.
            removeCallbacks(singleTap)
            seek.reset()
        }
        return handled
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) down(event)
        val forward = side ?: return super.onTouchEvent(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_MOVE -> if (abs(event.x - downX) > slop || abs(event.y - downY) > slop) notATap()
            MotionEvent.ACTION_POINTER_DOWN -> notATap()
            MotionEvent.ACTION_CANCEL -> {
                notATap()
                side = null
            }
            MotionEvent.ACTION_UP -> {
                side = null
                // As the view does after any other touch, a drag shows or hides the controls.
                if (dragged) return performClick()
                tap(forward, event)
            }
        }
        return true
    }

    private fun down(event: MotionEvent) {
        reached = true
        dragged = false
        held = false
        downX = event.x
        downY = event.y
        side = side(event.x).takeIf { canSeek() }
        val waits = handler?.hasCallbacks(singleTap) == true
        if (seek.down(side, event.eventTime, waits)) {
            // Only a toggle that was still waiting is applied later, should this touch not be a tap.
            held = waits
            removeCallbacks(singleTap)
        } else {
            flushSingleTap()
        }
    }

    private fun tap(forward: Boolean, event: MotionEvent) {
        val player = player?.takeIf { canSeek() }
        if (player == null) {
            notATap()
            performClick()
            return
        }
        val sought = seek.tap(event.eventTime, player.currentPosition, player.duration.takeIf { it != C.TIME_UNSET })
        if (sought == null) {
            // A single tap waits for a second one, as in GestureDetector, on the clock of the events.
            if (handler?.postAtTime(singleTap, event.eventTime + doubleTapMs) != true) performClick()
            return
        }
        player.seekTo(sought.target)
        onSeek?.invoke(forward, sought, event.x, event.y)
    }

    /** The touch on a side is not a tap. A first tap it held back shows or hides the controls now. */
    private fun notATap() {
        dragged = true
        seek.reset()
        if (held) performClick()
        held = false
    }

    /** A single tap still waiting takes effect now, before the next touch. */
    private fun flushSingleTap() {
        if (handler?.hasCallbacks(singleTap) == true) {
            removeCallbacks(singleTap)
            performClick()
        }
    }

    /** Forward on the right third, back on the left one, null in the middle. */
    private fun side(x: Float): Boolean? = when {
        x < width / 3f -> false
        x > width * 2 / 3f -> true
        else -> null
    }

    private fun canSeek(): Boolean {
        val player = player ?: return false
        return player.playbackState != Player.STATE_IDLE && player.isCommandAvailable(Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM) &&
            player.isCurrentMediaItemSeekable
    }

    /** Accessibility services click here, and still show or hide the controls at once. */
    override fun performClick(): Boolean = super.performClick()

    override fun onDetachedFromWindow() {
        removeCallbacks(singleTap)
        super.onDetachedFromWindow()
    }
}
