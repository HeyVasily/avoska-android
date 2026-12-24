package app.avoska.ui.settings

import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.avoska.R
import app.avoska.diagnostics.DiagnosticsReport
import app.avoska.ui.common.AppIcon
import app.avoska.ui.common.AppTopBar
import app.avoska.ui.common.formatSize
import app.avoska.ui.theme.LocalStatusColors

@Composable
internal fun SettingsScreen(
    viewModel: SettingsViewModel,
    onBack: () -> Unit,
    onAddDevice: () -> Unit,
    onChangesNetwork: () -> Unit,
    onLargeNetwork: () -> Unit,
    onLargeFileSize: () -> Unit,
    onStorage: () -> Unit,
    onDataUsed: () -> Unit,
    onNetworkServers: () -> Unit,
    onShowDeviceId: () -> Unit,
    onOpenSourceLicenses: () -> Unit,
    onViewLog: () -> Unit,
    collectDiagnostics: suspend () -> DiagnosticsReport,
    shareDiagnostics: suspend (DiagnosticsReport) -> Boolean,
    /** Opens the Folder password screen for a device, which lets the user pick the folder. */
    onFolderPassword: (deviceId: String) -> Unit = {},
    onOpenFolder: (folderId: String) -> Unit = {},
    onSaveBackup: () -> Unit = {},
    onRestoreBackup: () -> Unit = {},
    onReset: () -> Unit = {},
    deviceRequests: @Composable () -> Unit = {},
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val sheet by viewModel.sheet.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val uriHandler = LocalUriHandler.current
    LaunchedEffect(viewModel, context) {
        viewModel.removalMessages.collect { Toast.makeText(context, it, Toast.LENGTH_LONG).show() }
    }
    var showAbout by rememberSaveable { mutableStateOf(false) }
    Scaffold(
        topBar = { AppTopBar(stringResource(R.string.settings), onBack = onBack) },
        containerColor = MaterialTheme.colorScheme.background,
    ) { padding ->
        Column(
            Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(padding)
                .padding(bottom = 16.dp),
        ) {
            SectionHeader(stringResource(R.string.section_sync))
            SettingsRow(
                title = stringResource(R.string.background_sync),
                hint = stringResource(R.string.background_sync_hint),
                onClick = { viewModel.setBackgroundSync(!state.backgroundSync) },
                trailing = { Switch(checked = state.backgroundSync, onCheckedChange = viewModel::setBackgroundSync) },
            )
            SettingsRow(
                title = stringResource(R.string.sync_changes_on),
                value = stringResource(levelTitle(state.levels.changes)),
                chevron = true,
                onClick = onChangesNetwork,
            )
            SettingsRow(
                title = stringResource(R.string.download_large_on),
                value = stringResource(levelTitle(state.levels.large)),
                chevron = true,
                onClick = onLargeNetwork,
            )
            SettingsRow(
                title = stringResource(R.string.large_file_size),
                value = formatSize(state.levels.largeBytes),
                chevron = true,
                onClick = onLargeFileSize,
            )
            SettingsRow(
                title = stringResource(R.string.offline_mode),
                hint = stringResource(R.string.offline_mode_hint),
                onClick = { viewModel.setOfflineMode(!state.offlineMode) },
                trailing = { Switch(checked = state.offlineMode, onCheckedChange = viewModel::setOfflineMode) },
            )
            SectionHeader(stringResource(R.string.section_devices))
            Column(Modifier.padding(horizontal = 16.dp)) { deviceRequests() }
            state.devices.forEach { device ->
                val problem = passwordProblem(device.password)
                SettingsRow(
                    icon = R.drawable.ic_pc,
                    title = device.name ?: device.id.substringBefore('-'),
                    hint = if (device.untrusted) stringResource(R.string.untrusted_device) else null,
                    value = stringResource(problem ?: if (device.connected) R.string.connected else R.string.offline),
                    valueColor = when {
                        problem != null -> MaterialTheme.colorScheme.error
                        device.connected -> LocalStatusColors.current.ok
                        else -> MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    onClick = { viewModel.openItem(SettingsItem.Device(device.id)) },
                )
            }
            SettingsRow(
                icon = R.drawable.ic_plus,
                title = stringResource(R.string.add_device),
                titleColor = MaterialTheme.colorScheme.primary,
                iconTint = MaterialTheme.colorScheme.primary,
                onClick = onAddDevice,
            )
            SectionHeader(stringResource(R.string.section_folders))
            state.folders.forEach { folder ->
                SettingsRow(
                    icon = R.drawable.ic_folder,
                    title = folder.label,
                    value = pluralStringResource(R.plurals.folder_devices, folder.deviceCount, folder.deviceCount),
                    onClick = { viewModel.openItem(SettingsItem.Folder(folder.id)) },
                )
            }
            SettingsRow(
                title = stringResource(R.string.storage),
                value = stringResource(R.string.storage_value, formatSize(state.usedBytes), formatSize(state.freeBytes)),
                chevron = true,
                onClick = onStorage,
            )
            SettingsRow(title = stringResource(R.string.data_used), chevron = true, onClick = onDataUsed)
            SectionHeader(stringResource(R.string.section_video))
            SettingsRow(
                title = stringResource(R.string.play_screen_off),
                hint = stringResource(R.string.play_screen_off_hint),
                onClick = { viewModel.setPlayWithScreenOff(!state.playWithScreenOff) },
                trailing = { Switch(checked = state.playWithScreenOff, onCheckedChange = viewModel::setPlayWithScreenOff) },
            )
            SectionHeader(stringResource(R.string.pairing_advanced))
            SettingsRow(
                title = stringResource(R.string.network_servers),
                value = stringResource(state.networkMode?.let(::networkServersTitle) ?: R.string.network_servers_unreadable_short),
                chevron = true,
                onClick = onNetworkServers,
            )
            SettingsRow(title = stringResource(R.string.show_my_device_id), chevron = true, onClick = onShowDeviceId)
            SectionHeader(stringResource(R.string.section_backup))
            BackupRows(viewModel, state.backupToGoogle, onSaveBackup, onRestoreBackup)
            SectionHeader(stringResource(R.string.section_about))
            SettingsRow(
                title = stringResource(R.string.open_source_software),
                hint = stringResource(R.string.open_source_software_hint),
                chevron = true,
                onClick = onOpenSourceLicenses,
            )
            SettingsRow(title = stringResource(R.string.about), chevron = true, onClick = { showAbout = true })
            val noBrowser = stringResource(R.string.privacy_policy_no_browser, PRIVACY_POLICY_URL)
            SettingsRow(
                title = stringResource(R.string.privacy_policy),
                chevron = true,
                onClick = {
                    try {
                        uriHandler.openUri(PRIVACY_POLICY_URL)
                    } catch (_: IllegalArgumentException) {
                        Toast.makeText(context, noBrowser, Toast.LENGTH_LONG).show()
                    }
                },
            )
            val reveal = remember { BringIntoViewRequester() }
            LaunchedEffect(viewModel) {
                if (viewModel.revealReset) {
                    viewModel.revealReset = false
                    reveal.bringIntoView()
                }
            }
            Column(Modifier.bringIntoViewRequester(reveal)) {
                SettingsRow(title = stringResource(R.string.reset_avoska), onClick = onReset)
            }
        }
    }
    sheet?.let {
        SettingsItemSheet(
            it, state, viewModel,
            onOpenFolder = { id -> viewModel.closeItem(); onOpenFolder(id) },
            onFolderPassword = { id -> viewModel.closeItem(); onFolderPassword(id) },
        )
    }
    if (showAbout) {
        AboutDialog(
            onDismiss = { showAbout = false },
            onViewLog = { showAbout = false; onViewLog() },
            collectDiagnostics = collectDiagnostics,
            shareDiagnostics = shareDiagnostics,
        )
    }
}

/** The privacy policy page in the public repository (docs/privacy.md). */
const val PRIVACY_POLICY_URL = "https://github.com/HeyVasily/avoska-android/blob/master/docs/privacy.md"

@Composable
private fun SectionHeader(text: String) {
    Text(
        text,
        fontSize = 13.sp,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 4.dp),
    )
}

@Composable
internal fun SettingsRow(
    title: String,
    icon: Int? = null,
    hint: String? = null,
    value: String? = null,
    valueColor: Color = MaterialTheme.colorScheme.onSurfaceVariant,
    titleColor: Color = MaterialTheme.colorScheme.onSurface,
    iconTint: Color = MaterialTheme.colorScheme.onSurfaceVariant,
    chevron: Boolean = false,
    onClick: (() -> Unit)? = null,
    trailing: (@Composable () -> Unit)? = null,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 52.dp)
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
            .padding(horizontal = 16.dp, vertical = 4.dp),
    ) {
        if (icon != null) {
            AppIcon(icon, tint = iconTint)
            Spacer(Modifier.width(16.dp))
        }
        FlowRow(
            modifier = Modifier.weight(1f),
            horizontalArrangement = Arrangement.SpaceBetween,
            itemVerticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.padding(end = if (value != null) 8.dp else 0.dp)) {
                Text(title, fontSize = 16.sp, lineHeight = 22.sp, color = titleColor)
                if (hint != null) {
                    Text(hint, fontSize = 13.sp, lineHeight = 18.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            if (value != null) Text(value, fontSize = 13.sp, color = valueColor)
        }
        if (chevron) {
            Spacer(Modifier.width(12.dp))
            AppIcon(R.drawable.ic_next, tint = MaterialTheme.colorScheme.onSurface)
        }
        trailing?.invoke()
    }
}
