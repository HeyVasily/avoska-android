package app.avoska.ui.files

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp

/**
 * Pull to refresh under the top bar of a Scaffold with [padding]: the indicator comes from the
 * bar's lower edge and stays while [refreshing]. [content] gets the rest of the padding and must
 * scroll, so a pull reaches the box. Both read the padding when laid out, so a bar that changes
 * height, as a banner in it does, moves the list in the same frame and never overlaps it.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ListPullToRefresh(
    refreshing: Boolean,
    onRefresh: () -> Unit,
    padding: PaddingValues,
    content: @Composable (PaddingValues) -> Unit,
) {
    val top = remember(padding) { PaddingPart(padding, top = true) }
    val rest = remember(padding) { PaddingPart(padding, top = false) }
    PullToRefreshBox(
        isRefreshing = refreshing,
        onRefresh = onRefresh,
        modifier = Modifier.fillMaxSize().padding(top),
    ) {
        content(rest)
    }
}

/** The top of [padding], or the rest of it. */
private class PaddingPart(private val padding: PaddingValues, private val top: Boolean) : PaddingValues {
    override fun calculateTopPadding(): Dp = if (top) padding.calculateTopPadding() else 0.dp
    override fun calculateBottomPadding(): Dp = if (top) 0.dp else padding.calculateBottomPadding()
    override fun calculateLeftPadding(layoutDirection: LayoutDirection): Dp =
        if (top) 0.dp else padding.calculateLeftPadding(layoutDirection)
    override fun calculateRightPadding(layoutDirection: LayoutDirection): Dp =
        if (top) 0.dp else padding.calculateRightPadding(layoutDirection)
}
