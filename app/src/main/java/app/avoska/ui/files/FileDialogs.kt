package app.avoska.ui.files

import android.content.ClipData
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.OutlinedTextField
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.testTag
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.avoska.R
import app.avoska.engine.Entry
import app.avoska.engine.EntryState
import app.avoska.open.FileOpener
import app.avoska.ui.common.MenuLine
import app.avoska.ui.common.AppIcon
import app.avoska.ui.common.formatSize
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

/** The row menu (ui.md): only the actions that apply to the file's state. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FileMenuSheet(
    row: FileRow,
    canDownload: Boolean,
    onAction: (MenuAction) -> Unit,
    onDismiss: () -> Unit,
) {
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = MaterialTheme.colorScheme.surfaceContainer,
        // Also picks light or dark system bars. The default is looked up by the container's value, which
        // surfaceVariant shares, and so would be the grey onSurfaceVariant: light bars in the dark theme.
        contentColor = MaterialTheme.colorScheme.onSurface,
    ) {
        FileMenu(row, canDownload, onAction)
    }
}

/** The menu's lines; they scroll where they do not all fit, as on a small screen with large text. */
@Composable
internal fun FileMenu(row: FileRow, canDownload: Boolean, onAction: (MenuAction) -> Unit) {
    Column(Modifier.verticalScroll(rememberScrollState()).padding(bottom = 16.dp)) {
        MenuLine(
            icon = rowIcon(row.entry),
            title = row.entry.name,
            hint = sizeText(row.entry) + stateSuffix(row.entry.state),
            enabled = true,
            onClick = null,
        )
        row.menuActions.forEach { action ->
            when (action) {
                MenuAction.OPEN -> MenuLine(R.drawable.ic_play, stringResource(R.string.action_open)) { onAction(action) }
                MenuAction.OPEN_WITH -> MenuLine(R.drawable.ic_play, stringResource(R.string.action_open_with)) { onAction(action) }
                MenuAction.SHARE -> MenuLine(R.drawable.ic_share, stringResource(R.string.action_share)) { onAction(action) }
                MenuAction.SAVE_TO_DOWNLOADS -> MenuLine(R.drawable.ic_save, stringResource(R.string.action_save_to_downloads)) { onAction(action) }
                MenuAction.DOWNLOAD_NOW -> MenuLine(
                    icon = R.drawable.ic_down,
                    title = stringResource(R.string.action_download_now),
                    hint = stringResource(
                        when {
                            !canDownload -> R.string.action_download_unavailable_hint
                            row.entry.state == EntryState.Outdated -> R.string.action_download_new_version_hint
                            else -> R.string.action_download_now_hint
                        },
                    ),
                    enabled = canDownload,
                ) { onAction(action) }
                MenuAction.RENAME -> MenuLine(R.drawable.ic_doc, stringResource(R.string.action_rename)) { onAction(action) }
                MenuAction.MOVE -> MenuLine(R.drawable.ic_folder, stringResource(R.string.action_move)) { onAction(action) }
                MenuAction.DELETE -> MenuLine(R.drawable.ic_trash, stringResource(R.string.action_delete)) { onAction(action) }
                MenuAction.CANCEL_CHANGE -> row.change?.let { change ->
                    MenuLine(R.drawable.ic_close, stringResource(cancelLabel(change))) { onAction(action) }
                }
                MenuAction.DETAILS -> MenuLine(R.drawable.ic_info, stringResource(R.string.action_details)) { onAction(action) }
            }
        }
    }
}

@Composable
private fun stateSuffix(state: EntryState): String {
    // A partly selected folder already says so in its size ("2.9 of 8.4 GB selected").
    if (state == EntryState.SomeSelected) return ""
    val text = stateText(state) ?: return ""
    return stringResource(R.string.separator) + text
}

@Composable
private fun stateText(state: EntryState): String? = when (state) {
    EntryState.NotSelected -> null
    EntryState.SomeSelected -> stringResource(R.string.state_some_selected)
    is EntryState.Waiting -> stringResource(R.string.state_waiting_for_sync)
    is EntryState.Downloading -> stringResource(R.string.state_downloading)
    EntryState.OnDevice -> stringResource(R.string.state_on_device)
    EntryState.Outdated -> stringResource(R.string.state_outdated)
}

@Composable
fun MeteredDownloadDialog(entry: Entry, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.metered_download_title)) },
        text = { Text(stringResource(R.string.metered_download_text, entry.name, formatSize(entry.sizeBytes))) },
        confirmButton = { TextButton(onClick = onConfirm) { Text(stringResource(R.string.action_download_now)) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
    )
}

/** Flow 4: deleting the local copy asks first and shows the size it frees. */
@Composable
fun RemoveDialog(row: FileRow, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    val entry = row.entry
    val size = formatSize(entry.localBytes)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.remove_title)) },
        text = {
            Text(
                stringResource(if (entry.isFolder) R.string.remove_folder_text else R.string.remove_file_text, entry.name, size),
                fontSize = 15.sp,
                lineHeight = 22.sp,
            )
        },
        confirmButton = { TextButton(onClick = onConfirm) { Text(stringResource(R.string.remove), fontSize = 15.sp) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel), fontSize = 15.sp) } },
    )
}

/** One confirmation for all files of an On device group. */
@Composable
fun RemoveGroupDialog(group: OnDeviceGroup, title: String, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    val count = group.rows.size
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.remove_title)) },
        text = {
            Text(
                pluralStringResource(R.plurals.remove_group_text, count, count, title, formatSize(group.localBytes)),
                fontSize = 15.sp,
                lineHeight = 22.sp,
            )
        },
        confirmButton = { TextButton(onClick = onConfirm) { Text(stringResource(R.string.remove), fontSize = 15.sp) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel), fontSize = 15.sp) } },
    )
}

/** Flow 8: no app can play the video. Suggests VLC; shows its address when nothing can open it. */
@Composable
fun NoPlayerDialog(showAddress: Boolean, onGetVlc: () -> Unit, onDismiss: () -> Unit) {
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.no_player_title)) },
        text = {
            Column {
                Text(stringResource(R.string.no_player_text), fontSize = 15.sp, lineHeight = 22.sp)
                if (showAddress) {
                    Spacer(Modifier.height(12.dp))
                    Text(stringResource(R.string.no_player_address), fontSize = 15.sp, lineHeight = 22.sp)
                    SelectionContainer { Text(FileOpener.VLC_PAGE, fontSize = 15.sp, lineHeight = 22.sp) }
                }
            }
        },
        confirmButton = {
            if (showAddress) {
                TextButton(onClick = {
                    scope.launch { clipboard.setClipEntry(ClipEntry(ClipData.newPlainText("VLC", FileOpener.VLC_PAGE))) }
                }) { Text(stringResource(R.string.copy), fontSize = 15.sp) }
            } else {
                TextButton(onClick = onGetVlc) { Text(stringResource(R.string.no_player_get_vlc), fontSize = 15.sp) }
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.close), fontSize = 15.sp) } },
    )
}

/** Flow 8: an app package opens in the installer only after the user allows Avoska to install apps. */
@Composable
fun AllowInstallsDialog(onOpenSettings: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.allow_installs_title)) },
        text = { Text(stringResource(R.string.allow_installs_text), fontSize = 15.sp, lineHeight = 22.sp) },
        confirmButton = { TextButton(onClick = onOpenSettings) { Text(stringResource(R.string.allow_installs_open_settings), fontSize = 15.sp) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel), fontSize = 15.sp) } },
    )
}

@Composable
fun DetailsDialog(row: FileRow, onDismiss: () -> Unit) {
    val entry = row.entry
    val date = DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM)
        .format(Instant.ofEpochMilli(entry.modifiedMillis).atZone(ZoneId.systemDefault()))
    val folder = entry.ref.parent.ifEmpty { "/" }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(entry.name) },
        text = {
            Column {
                Text(stringResource(R.string.details_size, sizeText(entry)))
                Text(stringResource(R.string.details_modified, date))
                Text(stringResource(R.string.details_location, folder))
                Text(stringResource(R.string.details_state, stateText(entry.state) ?: stringResource(R.string.state_not_selected)))
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.close)) } },
    )
}

/** Delete…: the file or the folder with its content goes from the phone and from every computer. */
@Composable
fun DeleteDialog(row: FileRow, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.delete_title, row.entry.name)) },
        text = {
            Text(
                stringResource(if (row.entry.isFolder) R.string.delete_folder_text else R.string.delete_text),
                fontSize = 15.sp,
                lineHeight = 22.sp,
            )
        },
        confirmButton = { TextButton(onClick = onConfirm) { Text(stringResource(R.string.delete_confirm), fontSize = 15.sp) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel), fontSize = 15.sp) } },
    )
}

/** Rename…: a new name in the same directory, on the phone and on every computer. */
@Composable
fun RenameDialog(dialog: ChangeDialog, onConfirm: (String) -> Unit, onDismiss: () -> Unit) {
    var name by rememberSaveable(dialog.ref) { mutableStateOf(dialog.ref.name) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.rename_title)) },
        text = {
            OutlinedTextField(
                value = name,
                onValueChange = { name = it },
                singleLine = true,
                isError = dialog.refusal != null,
                supportingText = dialog.refusal?.let { { Text(stringResource(app.avoska.ui.share.refusalText(it))) } },
                modifier = Modifier.fillMaxWidth().testTag("rename_name"),
            )
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(name) }, enabled = name.isNotEmpty() && name != dialog.ref.name) {
                Text(stringResource(R.string.rename_confirm), fontSize = 15.sp)
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel), fontSize = 15.sp) } },
    )
}

/** Move…: another directory of the same folder, on the phone and on every computer. */
@Composable
fun MoveDialog(
    dialog: ChangeDialog,
    folderLabel: String,
    dirs: List<String>,
    onOpen: (String) -> Unit,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.move_title, dialog.ref.name)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(
                    (listOf(folderLabel) + dialog.dir.split('/').filter { it.isNotEmpty() }).joinToString(" / "),
                    style = MaterialTheme.typography.titleSmall,
                )
                if (dialog.dir.isNotEmpty()) {
                    MenuLine(R.drawable.ic_back, stringResource(R.string.share_up)) { onOpen(dialog.dir.substringBeforeLast('/', "")) }
                }
                dirs.forEach { name ->
                    MenuLine(R.drawable.ic_folder, name) { onOpen(if (dialog.dir.isEmpty()) name else "${dialog.dir}/$name") }
                }
                dialog.refusal?.let { Text(stringResource(app.avoska.ui.share.refusalText(it)), color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = {
            TextButton(onClick = onConfirm, enabled = dialog.dir != dialog.ref.parent) {
                Text(stringResource(R.string.move_confirm), fontSize = 15.sp)
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel), fontSize = 15.sp) } },
    )
}

/** Reset changes: sets the unreadable queue aside; files added on the phone stay in the app. */
@Composable
fun ResetChangesDialog(onConfirm: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.reset_changes_title)) },
        text = { Text(stringResource(R.string.reset_changes_text), fontSize = 15.sp, lineHeight = 22.sp) },
        confirmButton = { TextButton(onClick = onConfirm) { Text(stringResource(R.string.reset_changes), fontSize = 15.sp) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel), fontSize = 15.sp) } },
    )
}
