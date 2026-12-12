package app.avoska.ui.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import app.avoska.R
import app.avoska.ui.common.MenuLine
import app.avoska.ui.common.formatSize

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SettingsItemSheet(
    sheet: ItemSheet,
    state: SettingsUiState,
    viewModel: SettingsViewModel,
    onOpenFolder: (String) -> Unit,
    onFolderPassword: (String) -> Unit,
) {
    val item = sheet.item
    val device = if (item is SettingsItem.Device) state.devices.find { it.id == item.id } else null
    val folder = if (item is SettingsItem.Folder) state.folders.find { it.id == item.id } else null
    if (device == null && folder == null) {
        LaunchedEffect(item) { viewModel.closeItem() }
        return
    }
    val title = folder?.label ?: device?.name ?: item.id.substringBefore('-')
    val removal = stringResource(if (folder == null) R.string.remove_device else R.string.remove_folder)
    ModalBottomSheet(
        onDismissRequest = viewModel::closeItem,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
    ) {
        Column(Modifier.padding(bottom = 16.dp)) {
            MenuLine(
                icon = if (folder == null) R.drawable.ic_pc else R.drawable.ic_folder,
                title = title,
                hint = if (device?.untrusted == true) stringResource(R.string.untrusted_device) else null,
                onClick = null,
            )
            Column(Modifier.padding(start = 20.dp, end = 20.dp, bottom = 8.dp)) {
                if (device != null) {
                    SelectionContainer { Text(device.id) }
                    val status = passwordProblem(device.password) ?: if (device.connected) R.string.connected else R.string.offline
                    Text(stringResource(status))
                    device.introducedBy?.let { id ->
                        val introducer = state.devices.find { it.id == id }?.name ?: id.substringBefore('-')
                        Text(stringResource(R.string.device_introduced_by, introducer))
                    }
                }
                if (folder != null) {
                    Text(folder.id)
                    val connected = state.devices.count { it.id in folder.deviceIds && it.connected }
                    Text(
                        if (folder.deviceCount == 0) stringResource(R.string.folder_shared_with_none)
                        else pluralStringResource(R.plurals.status_connected, folder.deviceCount, connected, folder.deviceCount),
                    )
                    Text(
                        sheet.removalBytes?.let { stringResource(R.string.folder_local_size, formatSize(it)) }
                            ?: stringResource(R.string.folder_local_size_unknown),
                    )
                }
                sheet.error?.let { Text(stringResource(it), color = MaterialTheme.colorScheme.error) }
            }
            if (device != null) {
                val enabled = state.canEditDevices && !sheet.busy && !device.untrusted
                SettingsRow(title = stringResource(R.string.introducer), trailing = {
                    Switch(checked = device.introducer, enabled = enabled, onCheckedChange = viewModel::setIntroducer)
                })
                sheet.retryIntroducer?.let { requested ->
                    Column(Modifier.padding(horizontal = 20.dp)) {
                        Text(stringResource(R.string.introducer_save_failed), color = MaterialTheme.colorScheme.error)
                        TextButton(onClick = { viewModel.setIntroducer(requested) }, enabled = enabled) {
                            Text(stringResource(R.string.retry))
                        }
                    }
                }
            }
            if (folder != null) {
                MenuLine(R.drawable.ic_play, stringResource(R.string.action_open)) { onOpenFolder(folder.id) }
            }
            if (device != null && state.folders.any { shared ->
                    device.id in shared.deviceIds &&
                        (device.untrusted || passwordProblem(device.password) != null || device.id in shared.passwordDeviceIds)
                }) {
                MenuLine(R.drawable.ic_gear, stringResource(R.string.folder_password)) { onFolderPassword(device.id) }
            }
            MenuLine(
                R.drawable.ic_trash,
                removal,
                enabled = !sheet.busy,
                onClick = viewModel::askRemove,
            )
        }
    }
    if (sheet.confirming) {
        AlertDialog(
            onDismissRequest = viewModel::cancelRemove,
            title = { Text(removal) },
            text = {
                Text(
                    when {
                        folder == null -> stringResource(R.string.remove_device_confirm, title)
                        sheet.removalBytes == null -> stringResource(R.string.remove_folder_confirm_unknown, title)
                        sheet.removalBytes == 0L -> stringResource(R.string.remove_folder_confirm_empty, title)
                        else -> stringResource(R.string.remove_folder_confirm, title, formatSize(sheet.removalBytes))
                    },
                )
            },
            confirmButton = {
                TextButton(onClick = { viewModel.confirmRemove(sheet.removalBytes) }, enabled = !sheet.busy) { Text(removal) }
            },
            dismissButton = { TextButton(onClick = viewModel::cancelRemove) { Text(stringResource(R.string.cancel)) } },
        )
    }
}
