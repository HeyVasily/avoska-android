package app.avoska.ui.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.avoska.R
import app.avoska.engine.NetworkLevel
import app.avoska.engine.SyncLevels
import app.avoska.engine.TransferClass
import app.avoska.ui.common.AppTopBar
import app.avoska.ui.common.formatSize

/** "Sync changes on" or "Download large files on": the networks of one class. Large never goes wider than Changes. */
@Composable
fun NetworkLevelScreen(viewModel: SyncLevelsViewModel, transferClass: TransferClass, onBack: () -> Unit) {
    val levels by viewModel.levels.collectAsStateWithLifecycle()
    val changes = transferClass == TransferClass.CHANGES
    ChoiceScreen(
        title = stringResource(if (changes) R.string.sync_changes_on else R.string.download_large_on),
        intro = stringResource(if (changes) R.string.sync_changes_intro else R.string.download_large_intro),
        options = NetworkLevel.entries,
        selected = levels.of(transferClass),
        enabled = { changes || it <= levels.changes },
        label = { stringResource(levelTitle(it)) },
        hint = { stringResource(levelHint(it)) },
        onSelect = { if (changes) viewModel.setChanges(it) else viewModel.setLarge(it) },
        onBack = onBack,
    )
}

/** The size over which a file is large. */
@Composable
fun LargeFileSizeScreen(viewModel: SyncLevelsViewModel, onBack: () -> Unit) {
    val levels by viewModel.levels.collectAsStateWithLifecycle()
    ChoiceScreen(
        title = stringResource(R.string.large_file_size),
        intro = stringResource(R.string.large_file_size_intro),
        options = SyncLevels.LARGE_SIZES,
        selected = levels.largeBytes,
        enabled = { true },
        label = { formatSize(it) },
        hint = { null },
        onSelect = viewModel::setLargeBytes,
        onBack = onBack,
    )
}

@Composable
private fun <T> ChoiceScreen(
    title: String,
    intro: String,
    options: List<T>,
    selected: T,
    enabled: (T) -> Boolean,
    label: @Composable (T) -> String,
    hint: @Composable (T) -> String?,
    onSelect: (T) -> Unit,
    onBack: () -> Unit,
) {
    Scaffold(
        topBar = { AppTopBar(title, onBack = onBack) },
        containerColor = MaterialTheme.colorScheme.background,
    ) { padding ->
        Column(
            Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(padding)
                .selectableGroup(),
        ) {
            Text(
                intro,
                fontSize = 13.sp,
                lineHeight = 18.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 12.dp),
            )
            options.forEach { option ->
                val on = enabled(option)
                val optionHint = hint(option)
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = if (optionHint == null) 56.dp else 72.dp)
                        .selectable(selected = option == selected, enabled = on, role = Role.RadioButton) { onSelect(option) }
                        .padding(horizontal = 4.dp)
                        .alpha(if (on) 1f else DISABLED_ALPHA),
                ) {
                    RadioButton(selected = option == selected, onClick = null, modifier = Modifier.padding(12.dp))
                    Column {
                        Text(label(option), fontSize = 16.sp, lineHeight = 22.sp)
                        optionHint?.let {
                            Text(it, fontSize = 13.sp, lineHeight = 18.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }
        }
    }
}

private const val DISABLED_ALPHA = 0.38f

fun levelTitle(level: NetworkLevel): Int = when (level) {
    NetworkLevel.LOCAL -> R.string.level_local
    NetworkLevel.WIFI -> R.string.level_wifi
    NetworkLevel.WIFI_MOBILE -> R.string.level_wifi_mobile
    NetworkLevel.EVERYWHERE -> R.string.level_everywhere
}

private fun levelHint(level: NetworkLevel): Int = when (level) {
    NetworkLevel.LOCAL -> R.string.level_local_hint
    NetworkLevel.WIFI -> R.string.level_wifi_hint
    NetworkLevel.WIFI_MOBILE -> R.string.level_wifi_mobile_hint
    NetworkLevel.EVERYWHERE -> R.string.level_everywhere_hint
}
