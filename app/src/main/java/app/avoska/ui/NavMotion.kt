package app.avoska.ui

import androidx.compose.animation.AnimatedContentTransitionScope
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.core.FastOutLinearInEasing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.togetherWith
import androidx.navigation3.scene.Scene

/*
 * Material's shared axis Z, shortened: going deeper the new screen grows from 92 % as the old one
 * grows past 100 % and fades out first; back is the mirror. The fades do not overlap, so the two
 * screens never show through each other. Compose scales every duration by the system animator duration scale, so
 * "Remove animations" turns this off.
 */
private const val DURATION_MILLIS = 220
private const val FADE_OUT_MILLIS = 70
private const val NEAR_SCALE = 0.92f
private const val FAR_SCALE = 1.06f

private fun zoom(enterFrom: Float, exitTo: Float): ContentTransform =
    (fadeIn(tween(DURATION_MILLIS - FADE_OUT_MILLIS, FADE_OUT_MILLIS, LinearOutSlowInEasing)) +
        scaleIn(tween(DURATION_MILLIS, easing = FastOutSlowInEasing), initialScale = enterFrom))
        .togetherWith(
            fadeOut(tween(FADE_OUT_MILLIS, easing = FastOutLinearInEasing)) +
                scaleOut(tween(DURATION_MILLIS, easing = FastOutSlowInEasing), targetScale = exitTo),
        )

/** Opening a screen: zoom in. */
internal fun <T : Any> zoomIn(): AnimatedContentTransitionScope<Scene<T>>.() -> ContentTransform =
    { zoom(enterFrom = NEAR_SCALE, exitTo = FAR_SCALE) }

/** Back: zoom out. */
internal fun <T : Any> zoomOut(): AnimatedContentTransitionScope<Scene<T>>.() -> ContentTransform =
    { zoom(enterFrom = FAR_SCALE, exitTo = NEAR_SCALE) }

/**
 * The predictive back gesture plays this as it moves: the screen shrinks over the one beneath, as
 * the system's own back preview does, and fades out in the second half, so a short peek shows the
 * parent without mixing the two.
 */
internal fun <T : Any> predictiveZoomOut(): AnimatedContentTransitionScope<Scene<T>>.(Int) -> ContentTransform = {
    ContentTransform(
        targetContentEnter = scaleIn(tween(DURATION_MILLIS, easing = FastOutSlowInEasing), initialScale = FAR_SCALE),
        initialContentExit = scaleOut(tween(DURATION_MILLIS, easing = FastOutSlowInEasing), targetScale = NEAR_SCALE) +
            fadeOut(tween(DURATION_MILLIS / 2, DURATION_MILLIS / 2, FastOutLinearInEasing)),
        // The leaving screen stays on top.
        targetContentZIndex = -1f,
    )
}
