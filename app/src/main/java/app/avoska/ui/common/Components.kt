package app.avoska.ui.common

import androidx.annotation.DrawableRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.ButtonDefaults
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.avoska.R
import app.avoska.ui.theme.LocalStatusColors

/**
 * Puts the actions below the text when they need more than the available width. [textPadding] is above
 * and below the text; buttons under it bring their own space, so they follow at once. [textEnd] is after
 * the text when nothing is beside it.
 */
@Composable
internal fun TextAndActions(
    text: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    textPadding: Dp = 0.dp,
    textEnd: Dp = 0.dp,
    actions: @Composable () -> Unit,
) {
    Layout(
        modifier = modifier.fillMaxWidth(),
        content = {
            Column { text() }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) { actions() }
        },
    ) { (text, buttons), constraints ->
        val width = constraints.maxWidth
        val gap = 8.dp.roundToPx()
        val buttonsWidth = buttons.maxIntrinsicWidth(Constraints.Infinity)
        val loose = constraints.copy(minWidth = 0, minHeight = 0)
        val actionRow = buttons.measure(loose)
        val inlineWidth = width - actionRow.width - gap
        val stacked = buttonsWidth > width || text.maxIntrinsicWidth(Constraints.Infinity) > inlineWidth
        val padding = textPadding.roundToPx()
        val labels = text.measure(loose.copy(maxWidth = if (stacked) width - textEnd.roundToPx() else inlineWidth))
        val actionsTop = padding + labels.height + if (padding > 0) 0 else gap
        val height = if (stacked) actionsTop + actionRow.height else maxOf(labels.height + 2 * padding, actionRow.height)
        layout(width, height) {
            labels.placeRelative(0, if (stacked) padding else (height - labels.height) / 2)
            actionRow.placeRelative(
                width - actionRow.width,
                if (stacked) actionsTop else (height - actionRow.height) / 2,
            )
        }
    }
}

/** The plain top bar used on every screen: optional back, title, optional status line and actions. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AppTopBar(
    title: String,
    onBack: (() -> Unit)?,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    subtitleColor: Color = MaterialTheme.colorScheme.onSurfaceVariant,
    onSubtitleClick: (() -> Unit)? = null,
    /** Follows [subtitle] after a separator, in the secondary text colour. */
    subtitleSuffix: String? = null,
    /** Keeps the title on one line: smaller when it needs that, then cut short. */
    titleOnOneLine: Boolean = false,
    actions: @Composable () -> Unit = {},
) {
    TopAppBar(
        modifier = modifier,
        title = {
            Column {
                val style = MaterialTheme.typography.titleLarge
                Text(
                    title,
                    style = style,
                    autoSize = if (titleOnOneLine) TextAutoSize.StepBased(minFontSize = 14.sp, maxFontSize = style.fontSize) else null,
                    maxLines = if (titleOnOneLine) 1 else Int.MAX_VALUE,
                    overflow = TextOverflow.Ellipsis,
                )
                if (subtitle != null) {
                    Text(
                        statusText(subtitle, subtitleSuffix),
                        modifier = if (onSubtitleClick != null) Modifier.clickable(onClick = onSubtitleClick) else Modifier,
                        fontSize = 13.sp,
                        lineHeight = 18.sp,
                        color = subtitleColor,
                    )
                }
            }
        },
        navigationIcon = {
            if (onBack != null) {
                IconButton(onClick = onBack) {
                    Icon(painterResource(R.drawable.ic_back), contentDescription = stringResource(R.string.back))
                }
            }
        },
        actions = { actions() },
        colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background),
    )
}

/**
 * Whether the text is so large that Files is laid out to leave room for its list on a small screen:
 * from 1.5 times the usual size.
 */
@Composable
internal fun isLargeText(): Boolean = LocalDensity.current.fontScale >= 1.5f

/** [status], then [suffix] after a separator in the secondary text colour. */
@Composable
internal fun statusText(status: String, suffix: String?): AnnotatedString {
    val separator = stringResource(R.string.separator)
    val secondary = MaterialTheme.colorScheme.onSurfaceVariant
    return buildAnnotatedString {
        append(status)
        if (suffix != null) withStyle(SpanStyle(color = secondary)) { append(separator + suffix) }
    }
}

/** The gear that opens Settings, at the end of a top bar. */
@Composable
fun SettingsAction(onClick: () -> Unit) {
    IconButton(onClick = onClick) {
        Icon(
            painterResource(R.drawable.ic_gear),
            contentDescription = stringResource(R.string.settings),
            tint = MaterialTheme.colorScheme.onSurface,
        )
    }
}

@Composable
fun AppIcon(@DrawableRes id: Int, modifier: Modifier = Modifier, tint: Color = MaterialTheme.colorScheme.onSurfaceVariant) {
    Icon(painterResource(id), contentDescription = null, modifier = modifier, tint = tint)
}

/** The 6 dp rounded progress bar from the mockups. */
@Composable
fun ThinProgress(progress: Float, modifier: Modifier = Modifier) {
    LinearProgressIndicator(
        progress = { progress },
        modifier = modifier.height(6.dp),
        color = MaterialTheme.colorScheme.primary,
        trackColor = LocalStatusColors.current.progressTrack,
        strokeCap = StrokeCap.Round,
        gapSize = 0.dp,
        drawStopIndicator = {},
    )
}

/** Outlined button with the accent-coloured label used in the mockups. */
@Composable
fun AccentOutlinedButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    contentPadding: PaddingValues = ButtonDefaults.ContentPadding,
    content: @Composable RowScope.() -> Unit,
) {
    OutlinedButton(
        onClick = onClick,
        modifier = modifier.heightIn(min = 48.dp),
        enabled = enabled,
        colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.primary),
        contentPadding = contentPadding,
        content = content,
    )
}
