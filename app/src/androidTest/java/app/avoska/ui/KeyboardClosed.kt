package app.avoska.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.platform.InterceptPlatformTextInput
import kotlinx.coroutines.awaitCancellation

/**
 * [content] whose text fields take focus and text but never open the keyboard. The keyboard opens
 * when the system gets to it, which a test's wait for idle does not cover, and shrinks the screen:
 * a button that was just scrolled into view is then out of sight, and a tap on it hits nothing.
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun KeyboardClosed(content: @Composable () -> Unit) =
    InterceptPlatformTextInput(interceptor = { _, _ -> awaitCancellation() }, content = content)
