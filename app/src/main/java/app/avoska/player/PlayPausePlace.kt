package app.avoska.player

/** Padding in pixels. */
internal data class Insets(val left: Int, val top: Int, val right: Int, val bottom: Int)

/** In pixels: the touch target's side, the padding around its icon, and how far down it moves from the middle of the controls. */
internal data class PlayPausePlace(val size: Int, val iconPadding: Int, val shift: Float)

/**
 * Where the round play and pause button goes in a player of [width] by [height] pixels whose controls
 * keep [insets] clear; [density] is the pixels in a dp. It is a 112 dp circle in a 128 dp touch target, or the
 * largest that stays inside the middle third, where taps do not seek, and between the top bar and the
 * time bar. It is in the middle of the controls, and moves only as far as those two bars need.
 */
internal fun placePlayPause(width: Int, height: Int, insets: Insets, density: Float): PlayPausePlace {
    val middleX = (insets.left + width - insets.right) / 2f
    val third = 2 * minOf(middleX - width / 3f, width * 2 / 3f - middleX)
    val top = insets.top + TOP_BAR_DP * density
    val bottom = height - insets.bottom - TIME_BAR_DP * density
    val size = minOf(TARGET_DP * density, third, bottom - top).coerceAtLeast(MIN_TARGET_DP * density)
    val middleY = (insets.top + height - insets.bottom) / 2f
    // A window too low for both bars and the smallest button keeps it in the middle.
    val shift = if (size > bottom - top) 0f else middleY.coerceIn(top + size / 2, maxOf(top + size / 2, bottom - size / 2)) - middleY
    val icon = (size - 2 * RING_DP * density) * ICON_SHARE
    return PlayPausePlace(size.toInt(), ((size - icon) / 2).toInt(), shift)
}

private const val TARGET_DP = 128
private const val MIN_TARGET_DP = 48
/** From the touch target's edge to the circle, as in player_play_pause_background. */
private const val RING_DP = 8
private const val ICON_SHARE = 2 / 3f
/** The row with Back and the video's name. */
private const val TOP_BAR_DP = 48
/** From the bottom of the controls to the top of the time bar's touch target, in Media3's layout. */
private const val TIME_BAR_DP = 100
