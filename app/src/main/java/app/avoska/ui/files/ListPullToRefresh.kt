package app.avoska.ui.files

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection

/**
 * Pull to refresh under the top bar of a Scaffold with [padding]: the indicator comes from the
 * bar's lower edge and stays while [refreshing]. [content] gets the rest of the padding and must
 * scroll, so a pull reaches the box.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ListPullToRefresh(
    refreshing: Boolean,
    onRefresh: () -> Unit,
    padding: PaddingValues,
    content: @Composable (PaddingValues) -> Unit,
) {
    val direction = LocalLayoutDirection.current
    PullToRefreshBox(
        isRefreshing = refreshing,
        onRefresh = onRefresh,
        modifier = Modifier.fillMaxSize().padding(top = padding.calculateTopPadding()),
    ) {
        content(
            PaddingValues(
                start = padding.calculateStartPadding(direction),
                end = padding.calculateEndPadding(direction),
                bottom = padding.calculateBottomPadding(),
            ),
        )
    }
}
