package app.avoska.ui.pairing

import android.Manifest
import android.content.Intent
import android.net.wifi.WifiManager
import android.os.SystemClock
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import app.avoska.R
import app.avoska.engine.DeviceIds
import app.avoska.engine.FolderOffer
import app.avoska.ui.common.AccentOutlinedButton
import app.avoska.ui.common.AppIcon
import app.avoska.ui.common.AppTopBar
import app.avoska.ui.common.SettingsAction
import app.avoska.ui.files.OfflineBanner
import app.avoska.ui.files.PendingFolderBanner
import app.avoska.ui.theme.LocalStatusColors
import kotlinx.coroutines.launch

internal typealias Scanner =
    @Composable (ScanState, onDone: () -> Unit, onUnavailable: () -> Unit, onCode: (ScannedCode) -> Unit) -> Unit

internal val CameraScanner: Scanner = { state, onDone, onUnavailable, onCode -> DeviceQrScanner(state, onDone, onUnavailable, onCode) }

/**
 * Flow 1: every computer with its state, the folders they share, what needs an answer and the ways
 * to add more. Titled Add a device while the phone has no computer.
 */
@Composable
internal fun ComputersScreen(
    viewModel: SetupViewModel,
    /** Null where it is the home screen. */
    onBack: (() -> Unit)?,
    onOpenFiles: () -> Unit,
    onShowDeviceId: () -> Unit,
    /** Opens the Folder password screen to accept an offer that needs the folder password. */
    onOfferPassword: (folderId: String, deviceId: String) -> Unit,
    active: Boolean = true,
    onOpenSettings: (() -> Unit)? = null,
    onRestoreBackup: (() -> Unit)? = null,
    onTurnOffOffline: (() -> Unit)? = null,
    onRetryStart: (() -> Unit)? = null,
    onOpenDiscovery: (() -> Unit)? = null,
    /** Computers that ask to connect, above everything else. */
    deviceRequests: @Composable () -> Unit = {},
    scanner: Scanner = CameraScanner,
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val canAdd = onTurnOffOffline == null && onRetryStart == null
    val empty = state.computers.isEmpty()
    WatchNearby(viewModel, active && canAdd)
    KeepScreenOnWhileWaiting(active && canAdd && state.computers.any { it.state != ComputerState.READY })

    val snackbar = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val undo = state.undo
    val undoLabel = stringResource(R.string.undo)
    val added = undo?.let { pluralStringResource(R.plurals.computers_added, it.saved.size, it.saved.size) }
    LaunchedEffect(undo, active) {
        if (undo == null || added == null || !active) return@LaunchedEffect
        when (snackbar.showSnackbar(added, undoLabel, duration = SnackbarDuration.Long)) {
            SnackbarResult.ActionPerformed -> viewModel.undo(undo)
            SnackbarResult.Dismissed -> viewModel.undoShown(undo)
        }
    }

    val permissionMessage = stringResource(R.string.scan_camera_permission)
    val cameraUnavailable = stringResource(R.string.scan_camera_unavailable)
    val cameraPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        when {
            !granted -> scope.launch { snackbar.showSnackbar(permissionMessage) }
            active -> viewModel.openScanner()
        }
    }
    if (active && state.scan.open) {
        scanner(state.scan, viewModel::closeScanner, {
            viewModel.closeScanner()
            scope.launch { snackbar.showSnackbar(cameraUnavailable) }
        }, viewModel::onCode)
    }

    val clipboard = LocalClipboard.current
    // Android tells the user of each read, so the clipboard is read on this tap only.
    val paste: () -> Unit = {
        scope.launch {
            viewModel.paste(clipboard.getClipEntry()?.clipData?.let { clip ->
                (0 until clip.itemCount).joinToString("\n") { clip.getItemAt(it).text ?: "" }
            }.orEmpty())
        }
    }
    val scan = { cameraPermission.launch(Manifest.permission.CAMERA) }

    val focus = LocalFocusManager.current
    var input by rememberSaveable { mutableStateOf("") }
    var untrusted by rememberSaveable { mutableStateOf(false) }
    var inputError by rememberSaveable { mutableStateOf<Int?>(null) }
    val addTyped = {
        inputError = viewModel.addTyped(input, untrusted)
        if (inputError == null) {
            input = ""
            // The switch is for one ID: hidden under Advanced it would apply to the next one too.
            untrusted = false
            // Closes the keyboard, which would cover the new row.
            focus.clearFocus()
        }
    }
    val idField: @Composable ColumnScope.(onPaste: (() -> Unit)?) -> Unit = { onPaste ->
        IdField(
            input, { input = it; inputError = null }, inputError, untrusted, { untrusted = it; inputError = null },
            enabled = canAdd, onAdd = addTyped, onPaste = onPaste,
        )
    }

    Scaffold(
        topBar = {
            AppTopBar(
                stringResource(if (empty) R.string.add_a_device else R.string.computers_title),
                onBack = onBack,
                actions = { onOpenSettings?.let { SettingsAction(it) } },
            )
        },
        snackbarHost = { SnackbarHost(snackbar) },
        containerColor = MaterialTheme.colorScheme.background,
    ) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding).imePadding(),
        ) {
            val scroll = rememberScrollState()
            val notFound = state.computers.filter { it.state == ComputerState.NOT_FOUND }
            // The help takes the place of the approval steps when a computer is not found. Someone who has
            // scrolled down by then is reading: nothing above that place moves, and the card stands below the rows.
            val helpFirst = remember(notFound.isNotEmpty()) { notFound.isNotEmpty() && Snapshot.withoutReadObservation { scroll.value == 0 } }
            val awaiting = state.computers.any { it.state == ComputerState.AWAITING_APPROVAL }
            Column(Modifier.weight(1f).verticalScroll(scroll)) {
                onTurnOffOffline?.let { OfflineBanner(it, R.string.pairing_offline_banner) }
                Column(Modifier.padding(horizontal = 16.dp)) {
                    onRetryStart?.let { PairingStartupFailure(it, onOpenDiscovery) }
                    deviceRequests()
                    state.removeFailed?.let { ErrorText(stringResource(it)) }
                }
                state.asked.forEach { item ->
                    PendingFolderBanner(
                        item, viewModel::accept, viewModel::ignore,
                        onFolderPassword = { folder, device, _ -> onOfferPassword(folder, device) },
                        canAccept = !state.accepting,
                    )
                }
                Column(Modifier.padding(horizontal = 16.dp)) {
                    state.acceptFailed?.let { ErrorText(stringResource(R.string.folder_accept_failed, it.label)) }
                    if (empty) {
                        FirstComputer(canAdd, scan)
                        idField(paste)
                        PasteReport(state.paste)
                        Nearby(state.nearby, canAdd, viewModel::addNearby)
                        if (state.nearby.isNotEmpty()) Hint(stringResource(R.string.nearby_devices_hint))
                        NeedsSyncthing()
                    } else {
                        val checks = @Composable { ComputerChecks(notFound.singleOrNull()?.id, viewModel::lookAgain) }
                        val checksOnTop = helpFirst && awaiting
                        if (checksOnTop) checks()
                        ApprovalSteps(state, needed = awaiting || !helpFirst && state.computers.any {
                            !state.keptId && it.state != ComputerState.READY && it.state != ComputerState.CONNECTED
                        })
                        Computers(state, viewModel, checks.takeIf { notFound.isNotEmpty() && !checksOnTop }, notFound.isNotEmpty())
                        Folders(state, viewModel)
                        SectionTitle(stringResource(R.string.add_more))
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 4.dp)) {
                            FilledTonalButton(onClick = scan, enabled = canAdd, modifier = Modifier.heightIn(min = 48.dp)) {
                                AppIcon(R.drawable.ic_qr, Modifier.size(20.dp), tint = LocalContentColor.current)
                                Spacer(Modifier.width(8.dp))
                                Text(stringResource(R.string.scan_another), fontSize = 16.sp)
                            }
                            FilledTonalButton(onClick = paste, enabled = canAdd, modifier = Modifier.heightIn(min = 48.dp)) {
                                Text(stringResource(R.string.paste_ids), fontSize = 16.sp)
                            }
                        }
                        PasteReport(state.paste)
                        var byHand by rememberSaveable { mutableStateOf(false) }
                        Expander(stringResource(R.string.enter_id_by_hand), byHand) { byHand = !byHand }
                        if (byHand) idField(null)
                        Nearby(state.nearby, canAdd, viewModel::addNearby)
                        Spacer(Modifier.heightIn(min = 16.dp))
                    }
                }
            }
            if (empty) {
                FlowRow(horizontalArrangement = Arrangement.SpaceEvenly, modifier = Modifier.fillMaxWidth().padding(16.dp)) {
                    onRestoreBackup?.let { TextButton(onClick = it) { Text(stringResource(R.string.restore_backup), fontSize = 16.sp) } }
                    ShowDeviceId(onShowDeviceId)
                }
            } else {
                Button(
                    onClick = onOpenFiles,
                    enabled = state.hasFolder,
                    modifier = Modifier.fillMaxWidth().padding(16.dp).heightIn(min = 48.dp),
                ) { Text(stringResource(if (state.hasFolder) R.string.open_files else R.string.waiting_for_computers), fontSize = 16.sp) }
            }
        }
    }
}

@Composable
private fun WatchNearby(viewModel: SetupViewModel, active: Boolean) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(viewModel, lifecycle, context, active) {
        if (active) lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            val wifi = context.applicationContext.getSystemService(WifiManager::class.java)
            val lock = wifi?.createMulticastLock("Avoska nearby devices")
            lock?.acquire()
            try {
                viewModel.watchNearby()
            } finally {
                lock?.release()
            }
        }
    }
}

@Composable
private fun FirstComputer(canAdd: Boolean, onScan: () -> Unit) {
    Text(
        stringResource(R.string.add_device_intro),
        fontSize = 13.sp,
        lineHeight = 18.sp,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(top = 8.dp, bottom = 24.dp),
    )
    Button(onClick = onScan, enabled = canAdd, modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp)) {
        AppIcon(R.drawable.ic_qr, modifier = Modifier.size(20.dp), tint = LocalContentColor.current)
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
}

/** The field for one ID, with Advanced and Add device. [onPaste] adds every ID of the clipboard. */
@Composable
private fun IdField(
    input: String,
    onInput: (String) -> Unit,
    error: Int?,
    untrusted: Boolean,
    onUntrusted: (Boolean) -> Unit,
    enabled: Boolean,
    onAdd: () -> Unit,
    onPaste: (() -> Unit)?,
) {
    // A field that opens with the switch on shows it.
    var advanced by rememberSaveable { mutableStateOf(untrusted) }
    Text(
        stringResource(R.string.device_id),
        fontSize = 13.sp,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(bottom = 6.dp),
    )
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedTextField(
            value = input,
            onValueChange = onInput,
            placeholder = { Text(stringResource(R.string.device_id_placeholder)) },
            isError = error != null,
            enabled = enabled,
            singleLine = true,
            keyboardOptions = KeyboardOptions(
                capitalization = KeyboardCapitalization.Characters,
                autoCorrectEnabled = false,
                imeAction = ImeAction.Done,
            ),
            // Done on the keyboard adds the device, like the button below.
            keyboardActions = KeyboardActions(onDone = { onAdd() }),
            modifier = Modifier.weight(1f),
        )
        if (onPaste != null) {
            TextButton(onClick = onPaste, enabled = enabled) { Text(stringResource(R.string.paste), fontSize = 16.sp) }
        }
    }
    if (error != null) ErrorText(stringResource(error))
    Expander(stringResource(R.string.pairing_advanced), advanced) { advanced = !advanced }
    if (advanced) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .fillMaxWidth()
                .toggleable(value = untrusted, enabled = enabled, role = Role.Switch, onValueChange = onUntrusted),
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
            Switch(checked = untrusted, enabled = enabled, onCheckedChange = null)
        }
    }
    AccentOutlinedButton(
        onClick = onAdd,
        enabled = enabled && input.isNotBlank(),
        modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
    ) { Text(stringResource(R.string.add_device), fontSize = 16.sp) }
}

/** What the last Paste left out; nothing when it added every ID. */
@Composable
private fun PasteReport(paste: Paste?) {
    if (paste == null) return
    val skipped = listOfNotNull(
        paste.duplicates.takeIf { it > 0 }?.let { pluralStringResource(R.plurals.paste_duplicates, it, it) },
        paste.alreadyAdded.takeIf { it > 0 }?.let { pluralStringResource(R.plurals.paste_already_added, it, it) },
        stringResource(R.string.paste_own_id).takeIf { paste.ownId },
    ).joinToString(", ").replaceFirstChar { it.titlecase() }
    val errors = listOfNotNull(
        paste.tooMany?.let { stringResource(R.string.paste_too_many, it, PASTE_LIMIT) },
        paste.typos.takeIf { it.isNotEmpty() }?.let { typos ->
            pluralStringResource(R.plurals.paste_typos, typos.size, typos.size, typos.joinToString(", ") { "$it…" })
        },
        stringResource(R.string.paste_nothing).takeIf { paste.foundNothing },
    )
    Column(Modifier.semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite }) {
        errors.forEach { ErrorText(it) }
        if (skipped.isNotEmpty()) {
            Text(
                skipped,
                fontSize = 13.sp,
                lineHeight = 18.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 4.dp),
            )
        }
    }
}

@Composable
private fun Nearby(ids: List<String>, enabled: Boolean, onAdd: (String) -> Unit) {
    if (ids.isEmpty()) return
    SectionTitle(stringResource(R.string.nearby_devices))
    ids.forEach { id ->
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            modifier = Modifier.heightIn(min = 48.dp),
        ) {
            DeviceIdenticon(id)
            Text(
                buildAnnotatedString {
                    withStyle(SpanStyle(fontWeight = FontWeight.Bold)) { append(DeviceIds.short(id)) }
                    append(id.removePrefix(DeviceIds.short(id)))
                },
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.weight(1f),
            )
            val label = stringResource(R.string.add_named, DeviceIds.short(id))
            TextButton(onClick = { onAdd(id) }, enabled = enabled, modifier = Modifier.semantics { contentDescription = label }) {
                Text(stringResource(R.string.add), Modifier.clearAndSetSemantics {}, fontSize = 16.sp)
            }
        }
    }
}

/** What to do on each computer; open while [needed], unless the user chose. */
@Composable
private fun ApprovalSteps(state: SetupUiState, needed: Boolean) {
    if (state.phoneId.isEmpty()) return
    var chosen by rememberSaveable { mutableStateOf<Boolean?>(null) }
    val open = chosen ?: needed
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
    ) {
        Column(Modifier.padding(horizontal = 16.dp)) {
            Expander(stringResource(R.string.approve_phone_title), open) { chosen = !open }
            if (open) {
                Column(Modifier.padding(bottom = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(R.string.pairing_confirm_step, state.phoneName))
                    Text(state.phoneId, style = MaterialTheme.typography.bodyMedium)
                    Text(stringResource(R.string.pairing_share_step))
                    Text(stringResource(R.string.pairing_save_step))
                }
            }
        }
    }
}

@Composable
private fun Computers(state: SetupUiState, viewModel: SetupViewModel, checks: (@Composable () -> Unit)?, notFound: Boolean) {
    SectionTitle(
        stringResource(R.string.computers_section),
        stringResource(R.string.computers_ready, state.ready, state.computers.size),
        // A change is announced once here, and the rows stay quiet.
        Modifier.semantics { liveRegion = LiveRegionMode.Polite },
    )
    state.computers.forEach { ComputerItem(it, onSaveAgain = { viewModel.saveAgain(it.id) }, onRemove = { viewModel.remove(setOf(it.id)) }) }
    val waiting = listOf(ComputerState.CONNECTING, ComputerState.LOOKING, ComputerState.AWAITING_APPROVAL)
    when {
        notFound -> checks?.invoke()
        state.computers.any { it.state in waiting } -> Hint(stringResource(R.string.pairing_keep_open))
        state.computers.any { it.state == ComputerState.CONNECTED } -> Hint(stringResource(R.string.computers_share_folder))
    }
}

/** What to check on a computer nobody found: [id] is it, or null when there are several. */
@Composable
private fun ComputerChecks(id: String?, onLookAgain: () -> Unit) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
    ) {
        Column(Modifier.padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 4.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                stringResource(R.string.checks_title),
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            )
            Text(stringResource(R.string.checks_online))
            Text(id?.let { stringResource(R.string.checks_id, DeviceIds.short(it)) } ?: stringResource(R.string.checks_ids))
            Text(stringResource(R.string.checks_paused))
            Text(
                stringResource(R.string.checks_keeps_looking),
                fontSize = 13.sp,
                lineHeight = 18.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            TextButton(onClick = onLookAgain, contentPadding = PaddingValues(0.dp), modifier = Modifier.heightIn(min = 48.dp)) {
                Text(stringResource(R.string.look_again), fontSize = 16.sp)
            }
        }
    }
}

@Composable
private fun ComputerItem(row: ComputerRow, onSaveAgain: () -> Unit, onRemove: () -> Unit) {
    val name = row.name ?: "${DeviceIds.short(row.id)}…"
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.heightIn(min = 56.dp)) {
        if (row.name == null) DeviceIdenticon(row.id) else AppIcon(R.drawable.ic_pc)
        Column(Modifier.weight(1f).padding(horizontal = 16.dp, vertical = 6.dp).semantics(mergeDescendants = true) {}) {
            Text(name, fontSize = 16.sp, lineHeight = 22.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                when (row.state) {
                    ComputerState.ADDING -> stringResource(R.string.computer_adding)
                    ComputerState.NOT_SAVED -> stringResource(R.string.computer_not_saved)
                    ComputerState.CONNECTING -> stringResource(R.string.status_connecting)
                    ComputerState.NOT_CONNECTED -> stringResource(R.string.computer_never_connected)
                    ComputerState.LOOKING -> stringResource(R.string.computer_looking)
                    ComputerState.NOT_FOUND -> stringResource(R.string.computer_not_found)
                    ComputerState.NO_NETWORK -> stringResource(R.string.status_no_network)
                    ComputerState.AWAITING_APPROVAL -> stringResource(R.string.computer_awaiting_approval)
                    ComputerState.CONNECTED -> stringResource(R.string.connected)
                    ComputerState.READY -> pluralStringResource(R.plurals.computer_ready, row.folders, row.folders)
                },
                fontSize = 13.sp,
                lineHeight = 18.sp,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                color = when (row.state) {
                    ComputerState.CONNECTED, ComputerState.READY -> LocalStatusColors.current.ok
                    ComputerState.NOT_SAVED -> MaterialTheme.colorScheme.error
                    ComputerState.NOT_FOUND, ComputerState.NO_NETWORK -> LocalStatusColors.current.warn
                    else -> MaterialTheme.colorScheme.onSurfaceVariant
                },
            )
        }
        when (row.state) {
            ComputerState.ADDING, ComputerState.CONNECTING, ComputerState.LOOKING -> Spinner()
            ComputerState.READY -> AppIcon(R.drawable.ic_check, tint = LocalStatusColors.current.ok)
            ComputerState.NOT_SAVED -> TextButton(onClick = onSaveAgain) { Text(stringResource(R.string.try_again)) }
            else -> Unit
        }
        if (row.canRemove) Cross(row.name ?: DeviceIds.short(row.id), onRemove)
    }
}

@Composable
private fun Folders(state: SetupUiState, viewModel: SetupViewModel) {
    if (state.folders.isEmpty()) return
    SectionTitle(stringResource(R.string.folders_section), stringResource(R.string.folders_section_note))
    state.folders.forEach { FolderItem(it, viewModel::acceptAgain) { viewModel.removeFolder(it.id) } }
    Hint(stringResource(R.string.folder_offer_hint))
}

@Composable
private fun FolderItem(row: FolderRow, onAcceptAgain: (FolderOffer) -> Unit, onRemove: () -> Unit) {
    val computers = row.computers.joinToString(", ")
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.heightIn(min = 56.dp)) {
        AppIcon(R.drawable.ic_folder, tint = MaterialTheme.colorScheme.primary)
        Column(Modifier.weight(1f).padding(horizontal = 16.dp, vertical = 6.dp).semantics(mergeDescendants = true) {}) {
            Text(row.label, fontSize = 16.sp, lineHeight = 22.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            val details = when {
                row.failed != null -> stringResource(R.string.folder_accept_failed, row.label)
                row.adding -> stringResource(R.string.folder_adding, computers)
                else -> computers
            }
            if (details.isNotEmpty()) {
                Text(
                    details,
                    fontSize = 13.sp,
                    lineHeight = 18.sp,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    color = if (row.failed != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        when {
            row.failed != null -> TextButton(onClick = { onAcceptAgain(row.failed) }) { Text(stringResource(R.string.try_again)) }
            row.adding -> Spinner()
            else -> AppIcon(R.drawable.ic_check, tint = LocalStatusColors.current.ok)
        }
        if (row.canRemove) Cross(row.label, onRemove)
    }
}

/** The state next to it is in words, so it has no semantics of its own. */
@Composable
private fun Spinner() = CircularProgressIndicator(Modifier.size(24.dp).clearAndSetSemantics {}, strokeWidth = 3.dp)

@Composable
private fun Cross(name: String, onClick: () -> Unit) {
    IconButton(onClick = onClick, modifier = Modifier.size(48.dp)) {
        Icon(painterResource(R.drawable.ic_close), stringResource(R.string.remove_named, name), tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun SectionTitle(title: String, note: String? = null, noteModifier: Modifier = Modifier) {
    FlowRow(
        horizontalArrangement = Arrangement.SpaceBetween,
        modifier = Modifier.fillMaxWidth().padding(top = 20.dp, bottom = 4.dp),
    ) {
        Text(title, fontSize = 13.sp, color = MaterialTheme.colorScheme.primary, modifier = Modifier.semantics { heading() })
        if (note != null) Text(note, noteModifier, fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun Expander(title: String, open: Boolean, onToggle: () -> Unit) {
    val description = stringResource(if (open) R.string.pairing_advanced_expanded else R.string.pairing_advanced_collapsed)
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
            .clickable(role = Role.Button, onClick = onToggle)
            .semantics { stateDescription = description },
    ) {
        Text(title, color = MaterialTheme.colorScheme.primary, fontSize = 14.sp, modifier = Modifier.weight(1f))
        AppIcon(
            R.drawable.ic_next,
            modifier = Modifier.size(20.dp).rotate(if (open) 90f else 0f),
            tint = MaterialTheme.colorScheme.primary,
        )
    }
}

@Composable
private fun ShowDeviceId(onClick: () -> Unit) {
    TextButton(onClick = onClick) { Text(stringResource(R.string.show_my_device_id), fontSize = 16.sp) }
}

@Composable
private fun NeedsSyncthing() {
    val context = LocalContext.current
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

@Composable
private fun ErrorText(text: String) {
    Text(
        text,
        color = MaterialTheme.colorScheme.error,
        fontSize = 13.sp,
        lineHeight = 18.sp,
        modifier = Modifier.padding(top = 4.dp),
    )
}

@Composable
private fun Hint(text: String) {
    Text(
        text,
        fontSize = 13.sp,
        lineHeight = 18.sp,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(vertical = 8.dp),
    )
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

@Composable
internal fun KeepScreenOnWhileWaiting(waiting: Boolean, elapsedRealtime: () -> Long = SystemClock::elapsedRealtime) {
    val view = LocalView.current
    var started by rememberSaveable { mutableLongStateOf(elapsedRealtime()) }
    if (waiting) LifecycleStartEffect(view) {
        val clear = Runnable { view.keepScreenOn = false }
        val now = elapsedRealtime()
        if (now < started) started = now
        val remaining = 600_000L - (now - started)
        if (remaining > 0) {
            view.keepScreenOn = true
            view.postDelayed(clear, remaining)
        }
        onStopOrDispose {
            view.removeCallbacks(clear)
            if (remaining > 0) clear.run()
        }
    }
}

@Composable
internal fun PairingStartupFailure(onRetry: () -> Unit, onOpenDiscovery: (() -> Unit)?) {
    Text(stringResource(R.string.status_engine_failed), color = MaterialTheme.colorScheme.error)
    TextButton(onClick = onRetry) { Text(stringResource(R.string.retry)) }
    if (onOpenDiscovery != null) {
        TextButton(onClick = onOpenDiscovery) { Text(stringResource(R.string.network_servers)) }
    }
}
