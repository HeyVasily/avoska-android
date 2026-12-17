package app.avoska.ui.share

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.avoska.R
import app.avoska.engine.ChangeRefusal
import app.avoska.ui.common.AppIcon
import app.avoska.ui.common.AppTopBar
import app.avoska.ui.common.ThinProgress
import app.avoska.ui.common.formatProgress
import app.avoska.ui.common.formatSize

/** Add to Avoska: where and under which names the shared items go, then their copy. */
@Composable
fun ShareScreen(viewModel: ShareViewModel, onClose: () -> Unit) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    // While Add opens the shared items, the screen stays: its read permission ends with it.
    BackHandler(enabled = state.adding) {}
    Scaffold(
        topBar = { AppTopBar(title = stringResource(R.string.share_title), onBack = onClose.takeUnless { state.adding }) },
        bottomBar = {
            Row(
                Modifier.fillMaxWidth().navigationBarsPadding().padding(16.dp),
                horizontalArrangement = Arrangement.End,
            ) {
                val copies = state.copies
                if (copies == null) {
                    TextButton(onClick = onClose, enabled = !state.adding) { Text(stringResource(R.string.cancel)) }
                    Spacer(Modifier.size(8.dp))
                    Button(onClick = viewModel::add, enabled = state.canAdd, modifier = Modifier.testTag("share_add")) {
                        Text(stringResource(R.string.share_add))
                    }
                } else {
                    Button(onClick = onClose) { Text(stringResource(R.string.done)) }
                }
            }
        },
        containerColor = MaterialTheme.colorScheme.background,
    ) { padding ->
        val copies = state.copies
        LazyColumn(Modifier.fillMaxSize().padding(padding)) {
            if (copies != null) {
                item { Hint(stringResource(R.string.share_queued)) }
                items(copies) { CopyRow(it) }
                return@LazyColumn
            }
            when (state.block) {
                ShareBlock.NOTHING_SHARED -> item { Hint(stringResource(R.string.share_nothing)) }
                ShareBlock.NO_FOLDER -> item { Hint(stringResource(R.string.share_no_folder)) }
                ShareBlock.OFFLINE -> item { Hint(stringResource(R.string.share_offline)) }
                ShareBlock.STARTING -> item {
                    Row(Modifier.padding(16.dp), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 3.dp)
                        Text(stringResource(R.string.getting_file_list), color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                null -> Unit
            }
            if (state.block != null && state.block != ShareBlock.STARTING || state.folders.isEmpty()) return@LazyColumn
            item { FolderPicker(state, viewModel::selectFolder) }
            if (state.block == null) {
                item {
                    Text(
                        listOfNotNull(state.folderLabel).plus(state.dir.split('/').filter { it.isNotEmpty() }).joinToString(" / "),
                        style = MaterialTheme.typography.titleSmall,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                    )
                }
                if (state.dir.isNotEmpty()) item { DirRow(stringResource(R.string.share_up), viewModel::upDir) }
                items(state.dirs, key = { "dir/$it" }) { name -> DirRow(name) { viewModel.openDir(name) } }
                item { HorizontalDivider(Modifier.padding(vertical = 8.dp)) }
            }
            itemsIndexed(state.items) { index, item ->
                OutlinedTextField(
                    value = item.name,
                    onValueChange = { viewModel.rename(index, it) },
                    label = { Text(item.size?.let { stringResource(R.string.share_name_size, formatSize(it)) } ?: stringResource(R.string.share_name)) },
                    singleLine = true,
                    isError = item.problem != null,
                    supportingText = item.problem?.let { { Text(stringResource(refusalText(it))) } },
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp).testTag("share_name_$index"),
                )
            }
            if (state.openFailed) {
                item { Text(stringResource(R.string.share_open_failed), color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(16.dp)) }
            }
            state.refusal?.let { refusal ->
                item { Text(stringResource(refusalText(refusal)), color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(16.dp)) }
            }
        }
    }
}

internal fun refusalText(refusal: ChangeRefusal): Int = when (refusal) {
    ChangeRefusal.INVALID_NAME -> R.string.change_invalid_name
    ChangeRefusal.NAME_TAKEN, ChangeRefusal.PENDING_CHANGE -> R.string.change_name_taken
    ChangeRefusal.UNAVAILABLE -> R.string.change_unavailable
    ChangeRefusal.STORAGE -> R.string.change_storage
    ChangeRefusal.NO_SPACE -> R.string.change_no_space
}

@Composable
private fun Hint(text: String) {
    Text(text, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(16.dp))
}

@Composable
private fun FolderPicker(state: ShareUiState, onSelect: (String) -> Unit) {
    var open by rememberSaveable { mutableStateOf(false) }
    Column(Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) {
        Text(stringResource(R.string.share_folder), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        TextButton(onClick = { open = true }, enabled = state.folders.size > 1) {
            Text(state.folderLabel ?: stringResource(R.string.share_pick_folder))
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            state.folders.forEach { folder ->
                DropdownMenuItem(text = { Text(folder.label) }, onClick = {
                    open = false
                    onSelect(folder.id)
                })
            }
        }
    }
}

@Composable
private fun DirRow(name: String, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 16.dp, vertical = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        AppIcon(R.drawable.ic_folder)
        Text(name, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun CopyRow(copy: ShareCopy) {
    val progress = copy.progress
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
        Text(copy.name, maxLines = 1, overflow = TextOverflow.Ellipsis)
        when {
            progress == null -> Text(stringResource(R.string.share_copied), color = MaterialTheme.colorScheme.onSurfaceVariant)
            progress.failed -> Text(stringResource(R.string.share_copy_failed), color = MaterialTheme.colorScheme.error)
            else -> {
                val total = progress.totalBytes
                if (total != null && total > 0) {
                    ThinProgress(progress.doneBytes.toFloat() / total, Modifier.fillMaxWidth().padding(vertical = 6.dp))
                    val (done, all) = formatProgress(progress.doneBytes, total)
                    Text(stringResource(R.string.share_copying_of, done, all), color = MaterialTheme.colorScheme.onSurfaceVariant)
                } else {
                    Text(stringResource(R.string.share_copying, formatSize(progress.doneBytes)), color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}
