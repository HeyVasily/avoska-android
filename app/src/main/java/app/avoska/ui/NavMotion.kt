package app.avoska.ui

import androidx.compose.animation.AnimatedContentTransitionScope
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.SharedTransitionScope
import androidx.compose.animation.core.FastOutLinearInEasing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.togetherWith
import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Shape
import androidx.navigation3.scene.Scene
import androidx.navigation3.ui.LocalNavAnimatedContentScope
import androidx.navigation3.ui.NavDisplay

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

/** The layout around the screens, for elements that move from one screen into the next; null outside it. */
internal val LocalSharedTransitionScope = staticCompositionLocalOf<SharedTransitionScope?> { null }

private const val PENDING_CHANGES_KEY = "pending-changes"
private const val CONTAINER_MILLIS = 300

/**
 * Material's container transform between the strip of changes and the Pending changes screen:
 * the strip's bounds grow into the screen, the strip fading out as the screen fades in; Back is
 * the mirror. Only a strip and the Pending changes screen opened from it share a key, so a strip
 * never moves between two screens that both show one. Without the screens' layout (previews,
 * tests), nothing moves.
 */
@Composable
internal fun Modifier.pendingChangesBounds(shape: Shape): Modifier {
    val layout = LocalSharedTransitionScope.current ?: return this
    val key = LocalPendingChangesKey.current ?: return this
    val screen = LocalNavAnimatedContentScope.current
    return with(layout) {
        this@pendingChangesBounds.sharedBounds(
            rememberSharedContentState(PENDING_CHANGES_KEY + "\n" + key),
            screen,
            enter = fadeIn(tween(CONTAINER_MILLIS / 2, CONTAINER_MILLIS / 6, LinearOutSlowInEasing)),
            exit = fadeOut(tween(CONTAINER_MILLIS / 4, easing = FastOutLinearInEasing)),
            boundsTransform = { _, _ -> tween(CONTAINER_MILLIS, easing = FastOutSlowInEasing) },
            resizeMode = SharedTransitionScope.ResizeMode.RemeasureToBounds,
            clipInOverlayDuringTransition = OverlayClip(shape),
        )
    }
}

/**
 * The Pending changes screen's own transitions: the screen beneath stays as it is while the shared
 * bounds above move, both ways and under the predictive back gesture.
 */
internal fun containerTransformMetadata(): Map<String, Any> {
    // A fade to full opacity: the screen beneath stays until the bounds have moved.
    val keep = ContentTransform(EnterTransition.None, fadeOut(tween(CONTAINER_MILLIS), targetAlpha = 1f))
    return NavDisplay.transitionSpec { keep } +
        NavDisplay.popTransitionSpec { keep } +
        NavDisplay.predictivePopTransitionSpec { keep }
}

/** The shared bounds' key of a screen's strip of changes, or of the Pending changes screen opened from it. */
internal val LocalPendingChangesKey = staticCompositionLocalOf<String?> { null }

/** A screen's own route, or for Pending changes the route of the screen beneath it. */
internal fun pendingChangesKey(screen: Screen, stack: List<Screen>): String? =
    if (screen == Screen.PendingChanges) stack.getOrNull(stack.indexOf(screen) - 1)?.route else screen.route
