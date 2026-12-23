package app.avoska.ui.pairing

import android.Manifest
import android.content.Intent
import android.net.wifi.WifiManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import app.avoska.R
import app.avoska.engine.AddDeviceResult
import app.avoska.ui.common.AppIcon
import app.avoska.ui.common.AccentOutlinedButton
import app.avoska.ui.common.AppTopBar
import app.avoska.ui.common.SettingsAction
import app.avoska.ui.files.OfflineBanner
import kotlinx.coroutines.launch

/** Flow 1, step 1. As the home screen of pairing it has no back arrow; Settings opens from the top bar. */
@Composable
internal fun AddDeviceScreen(
    viewModel: AddDeviceViewModel,
    firstLaunch: Boolean,
    /** Null where Add a device is the home screen of pairing. */
    onBack: (() -> Unit)?,
    onAdded: (deviceId: String) -> Boolean,
    onShowDeviceId: () -> Unit,
    active: Boolean = true,
    onTurnOffOffline: (() -> Unit)? = null,
    onRetryStart: (() -> Unit)? = null,
    onOpenDiscovery: (() -> Unit)? = null,
    deviceRequests: @Composable (untrusted: Boolean) -> Unit = {},
    /** Opens Settings from the top bar during pairing. */
    onOpenSettings: (() -> Unit)? = null,
    /** First run: starts a restore from a backup file. */
    onRestoreBackup: (() -> Unit)? = null,
    scanner: @Composable (onDismiss: () -> Unit, onUnavailable: () -> Unit, onScanned: (String) -> Unit) -> Unit =
        { onDismiss, onUnavailable, onScanned -> DeviceQrScanner(onDismiss, onUnavailable, onScanned) },
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val clipboard = LocalClipboard.current
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(viewModel, lifecycle, context, active) {
        if (active) lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            val wifi = context.applicationContext.getSystemService(WifiManager::class.java)
            val lock = wifi?.createMulticastLock("Avoska nearby devices")
            lock?.acquire()
            try {
                viewModel.watchNearbyDevices()
            } finally {
                lock?.release()
            }
        }
    }
    var advanced by rememberSaveable { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    LaunchedEffect(state.addedId, active) {
        val id = state.addedId
        if (active && id != null && onAdded(id)) viewModel.consumeAdded()
    }
    var scanning by rememberSaveable { mutableStateOf(false) }
    val permissionMessage = stringResource(R.string.scan_camera_permission)
    val cameraUnavailable = stringResource(R.string.scan_camera_unavailable)
    val cameraPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) scanning = true
        else scope.launch { snackbar.showSnackbar(permissionMessage) }
    }
    if (active && scanning) {
        scanner(
            { scanning = false },
            {
                if (scanning) {
                    scanning = false
                    scope.launch { snackbar.showSnackbar(cameraUnavailable) }
                }
            },
            {
                if (scanning) {
                    scanning = false
                    viewModel.onScannedId(it)
                }
            },
        )
    }
    Scaffold(
        topBar = {
            AppTopBar(
                stringResource(R.string.add_a_device),
                onBack = onBack,
                actions = { onOpenSettings?.let { SettingsAction(it) } },
            )
        },
        snackbarHost = { SnackbarHost(snackbar) },
        containerColor = MaterialTheme.colorScheme.background,
    ) { padding ->
        Column(
            Modifier
                .fillMaxSize()
                .padding(padding)
                .consumeWindowInsets(padding)
                .imePadding()
                .padding(horizontal = 16.dp),
        ) {
            Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
                onTurnOffOffline?.let { OfflineBanner(it, R.string.pairing_offline_banner) }
                onRetryStart?.let { PairingStartupFailure(it, onOpenDiscovery) }
                deviceRequests(state.untrusted)
                Text(
                    stringResource(R.string.add_device_intro),
                    fontSize = 13.sp,
                    lineHeight = 18.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 8.dp, bottom = 24.dp),
                )
                Button(
                    onClick = { cameraPermission.launch(Manifest.permission.CAMERA) },
                    enabled = !state.adding,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
                ) {
                    AppIcon(R.drawable.ic_qr, modifier = Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onPrimary)
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.scan_qr_code), fontSize = 16.sp)
                }
                Text(
                    stringResource(R.string.or),
                    fontSize = 13.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth().padding(vertical = 14.dp),
                )
                Text(
                    stringResource(R.string.device_id),
                    fontSize = 13.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(bottom = 6.dp),
                )
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = state.input,
                        onValueChange = { viewModel.onInput(it) },
                        placeholder = { Text(stringResource(R.string.device_id_placeholder)) },
                        isError = state.inputError != null || state.refusal == AddDeviceResult.OwnId,
                        enabled = !state.adding,
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(
                            capitalization = KeyboardCapitalization.Characters,
                            autoCorrectEnabled = false,
                            imeAction = ImeAction.Done,
                        ),
                        // Done on the keyboard adds the device, like the button below.
                        keyboardActions = KeyboardActions(onDone = { viewModel.add() }),
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(
                        enabled = !state.adding,
                        onClick = {
                            scope.launch {
                                val text = clipboard.getClipEntry()?.clipData?.let { clip ->
                                    (0 until clip.itemCount).joinToString("\n") { clip.getItemAt(it).text ?: "" }
                                }.orEmpty()
                                viewModel.onPaste(text)
                            }
                        },
                    ) { Text(stringResource(R.string.paste), fontSize = 16.sp) }
                }
                if (state.nearbyIds.isNotEmpty()) {
                    Text(
                        stringResource(R.string.nearby_devices),
                        style = MaterialTheme.typography.labelLarge,
                        modifier = Modifier.padding(top = 12.dp),
                    )
                    state.nearbyIds.forEach { id ->
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                                .clickable(enabled = !state.adding, role = Role.Button) { viewModel.onInput(id) },
                        ) {
                            DeviceIdenticon(id)
                            Text(id, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
                val error = when (state.inputError) {
                    DeviceIdInputError.INVALID -> R.string.invalid_device_id
                    DeviceIdInputError.PASTE_ONE_ID -> R.string.paste_one_device_id
                    null -> when (val refusal = state.refusal) {
                        AddDeviceResult.OwnId -> R.string.pairing_own_id
                        is AddDeviceResult.TrustConflict ->
                            if (refusal.existingUntrusted) R.string.pairing_already_untrusted else R.string.pairing_already_trusted
                        AddDeviceResult.Offline -> R.string.pairing_offline.takeIf { onTurnOffOffline == null && !firstLaunch }
                        AddDeviceResult.EngineUnavailable -> R.string.pairing_engine_unavailable.takeIf { onRetryStart == null }
                        AddDeviceResult.Failed -> R.string.pairing_save_failed
                        else -> null
                    }
                }
                if (error != null) {
                    Text(
                        stringResource(error), color = MaterialTheme.colorScheme.error,
                        fontSize = 13.sp, modifier = Modifier.padding(top = 4.dp),
                    )
                }
                val advancedState = stringResource(
                    if (advanced) R.string.pairing_advanced_expanded else R.string.pairing_advanced_collapsed,
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                        .clickable(role = Role.Button, onClick = { advanced = !advanced })
                        .semantics { stateDescription = advancedState },
                ) {
                    Text(
                        stringResource(R.string.pairing_advanced),
                        color = MaterialTheme.colorScheme.primary,
                        fontSize = 14.sp,
                        modifier = Modifier.weight(1f),
                    )
                    AppIcon(
                        R.drawable.ic_next,
                        modifier = Modifier.size(20.dp).rotate(if (advanced) 90f else 0f),
                        tint = MaterialTheme.colorScheme.primary,
                    )
                }
                if (advanced) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .fillMaxWidth()
                            .toggleable(value = state.untrusted, enabled = !state.adding, role = Role.Switch, onValueChange = { viewModel.setUntrusted(it) }),
                    ) {
                        Column(Modifier.weight(1f).padding(end = 12.dp)) {
                            Text(stringResource(R.string.untrusted_device), fontSize = 16.sp, lineHeight = 22.sp)
                            Text(
                                stringResource(R.string.untrusted_device_hint),
                                fontSize = 13.sp,
                                lineHeight = 18.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Switch(checked = state.untrusted, enabled = !state.adding, onCheckedChange = null)
                    }
                }
                AccentOutlinedButton(
                    onClick = viewModel::add,
                    enabled = !state.adding && onRetryStart == null,
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp).heightIn(min = 48.dp),
                ) {
                    if (state.adding) {
                        CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(8.dp))
                    }
                    val label = when {
                        state.adding -> R.string.pairing_adding
                        state.refusal == AddDeviceResult.EngineUnavailable && onRetryStart == null -> R.string.retry
                        else -> R.string.add_device
                    }
                    Text(stringResource(label), fontSize = 16.sp)
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                ) {
                    Text(
                        stringResource(R.string.pairing_needs_syncthing),
                        fontSize = 13.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(onClick = {
                        val send = Intent(Intent.ACTION_SEND).setType("text/plain")
                            .putExtra(Intent.EXTRA_TEXT, "https://syncthing.net/downloads/")
                        context.startActivity(Intent.createChooser(send, null))
                    }) { Text(stringResource(R.string.share)) }
                }
            }
            FlowRow(horizontalArrangement = Arrangement.SpaceEvenly, modifier = Modifier.fillMaxWidth().padding(vertical = 16.dp)) {
                TextButton(onClick = { onShowDeviceId() }, enabled = !state.adding) {
                    Text(stringResource(R.string.show_my_device_id), fontSize = 16.sp)
                }
                onRestoreBackup?.let {
                    TextButton(onClick = it, enabled = !state.adding) { Text(stringResource(R.string.restore_backup), fontSize = 16.sp) }
                }
            }
        }
    }
}


/** The symmetric five-by-five pattern shown in Syncthing's Add Device dialog. */
@Composable
private fun DeviceIdenticon(id: String) {
    val chars = id.replace("-", "")
    val color = MaterialTheme.colorScheme.primary
    Canvas(Modifier.size(24.dp)) {
        val cell = size.minDimension / 5
        for (row in 0..4) {
            for (column in 0..4) {
                if (chars[row + minOf(column, 4 - column) * 5].code % 2 == 0) {
                    drawRect(color, Offset(column * cell, row * cell), Size(cell, cell))
                }
            }
        }
    }
}
