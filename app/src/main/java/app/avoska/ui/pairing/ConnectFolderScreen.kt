package app.avoska.ui.pairing

import android.os.SystemClock
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import app.avoska.R
import app.avoska.engine.FolderOffer
import app.avoska.ui.common.AppIcon
import app.avoska.ui.common.AppTopBar
import app.avoska.ui.common.SettingsAction
import app.avoska.ui.files.OfflineBanner
import app.avoska.ui.theme.LocalStatusColors

/**
 * Flow 1, steps 2 and 3. Waits for the computer and shows its folder offers.
 */
@Composable
fun ConnectFolderScreen(
    viewModel: ConnectFolderViewModel,
    firstLaunch: Boolean,
    onBack: (() -> Unit)?,
    onUseAnotherId: () -> Unit,
    active: Boolean = true,
    onDone: () -> Unit,
    /** Opens the Folder password screen to accept an offer that needs the folder password. */
    onFolderPassword: (folderId: String) -> Unit = {},
    onOfferPassword: (FolderOffer) -> Unit = { onFolderPassword(it.folderId) },
    onTurnOffOffline: (() -> Unit)? = null,
    onRetryStart: (() -> Unit)? = null,
    onOpenDiscovery: (() -> Unit)? = null,
    /** Opens Settings from the top bar during pairing. */
    onOpenSettings: (() -> Unit)? = null,
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(viewModel, lifecycle, firstLaunch, active) {
        if (firstLaunch && active) {
            lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) { viewModel.autoAcceptWhileWaiting() }
        }
    }
    LaunchedEffect(state.removal.removed, active) {
        if (state.removal.removed && active) onUseAnotherId()
    }
    val removing = state.removal.running || state.removal.removed
    val device = state.device
    val connected = device?.connected == true
    val waiting = state.offers.isEmpty() && (firstLaunch || !connected)
    KeepScreenOnWhileWaiting(waiting && onTurnOffOffline == null)
    Scaffold(
        topBar = {
            AppTopBar(
                stringResource(R.string.confirm_on_computer),
                onBack = onBack,
                actions = { onOpenSettings?.let { SettingsAction(it) } },
            )
        },
        containerColor = MaterialTheme.colorScheme.background,
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).padding(horizontal = 16.dp)) {
            Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
                onTurnOffOffline?.let { OfflineBanner(it, R.string.pairing_offline_banner) }
                onRetryStart?.let { PairingStartupFailure(it, onOpenDiscovery) }
                if (device != null) {
                    DeviceLine(
                        name = device.name ?: device.id.substringBefore('-'),
                        status = stringResource(if (connected) R.string.connected else R.string.waiting_for_device),
                        connected = connected,
                    )
                }
                state.acceptance.failed?.let { offer ->
                    Hint(stringResource(R.string.folder_accept_failed, offer.label))
                    TextButton(onClick = { viewModel.retryAcceptance() }, enabled = !removing) { Text(stringResource(R.string.retry)) }
                }
                if (state.acceptance.accepting) Hint(stringResource(R.string.folder_accepting))
                when {
                    waiting -> {
                        if (state.phoneId.isNotEmpty()) {
                            PairingInstructions(state.phoneName, state.phoneId)
                        }
                        if (firstLaunch) Hint(stringResource(R.string.no_offer_hint))
                    }
                    state.offers.isNotEmpty() -> {
                        state.offers.forEach { offer ->
                            val peer = state.devices.firstOrNull { it.id == offer.deviceId }
                            OfferCard(
                                folder = offer.label,
                                deviceName = peer?.name ?: offer.deviceId.substringBefore('-'),
                                onAccept = when {
                                    // The device would store this phone's copy encrypted: nothing to show.
                                    offer.receiveEncrypted -> null
                                    offer.remoteEncrypted || peer?.untrusted == true -> {
                                        { onOfferPassword(offer) }
                                    }
                                    else -> { { viewModel.accept(offer) } }
                                },
                                onIgnore = { viewModel.ignore(offer) },
                                accepting = state.acceptance.accepting || removing,
                            )
                        }
                    }
                    else -> Hint(stringResource(R.string.device_connected_hint))
                }
            }
            if (firstLaunch) {
                if (state.removal.failed) Hint(stringResource(R.string.remove_device_failed))
                TextButton(
                    onClick = viewModel::useAnotherId,
                    enabled = state.canUseAnotherId,
                    modifier = Modifier.align(Alignment.CenterHorizontally).padding(vertical = 16.dp),
                ) { Text(stringResource(R.string.use_another_id), fontSize = 16.sp) }
            } else {
                Button(
                    onClick = onDone,
                    enabled = connected && !state.acceptance.accepting,
                    modifier = Modifier.fillMaxWidth().padding(vertical = 16.dp).heightIn(min = 48.dp),
                ) { Text(stringResource(R.string.done), fontSize = 16.sp) }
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
internal fun PairingInstructions(phoneName: String, phoneId: String) {
    Column(Modifier.padding(top = 8.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(stringResource(R.string.pairing_confirm_step, phoneName))
        Text(phoneId, style = MaterialTheme.typography.bodyMedium)
        Text(stringResource(R.string.pairing_share_step))
        Text(stringResource(R.string.pairing_save_step))
    }
    Hint(stringResource(R.string.pairing_keep_open))
}

@Composable
internal fun DeviceLine(name: String, status: String, connected: Boolean, progress: Boolean = !connected) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(vertical = 12.dp)) {
        AppIcon(R.drawable.ic_pc)
        Spacer(Modifier.width(16.dp))
        Column(Modifier.weight(1f)) {
            Text(name, fontSize = 16.sp, lineHeight = 22.sp)
            Text(
                status,
                fontSize = 13.sp,
                lineHeight = 18.sp,
                color = if (connected) LocalStatusColors.current.ok else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (progress) CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 3.dp)
    }
}

@Composable
private fun OfferCard(folder: String, deviceName: String, onAccept: (() -> Unit)?, onIgnore: () -> Unit, accepting: Boolean) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        shape = RoundedCornerShape(16.dp),
        modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
    ) {
        Column(Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                AppIcon(R.drawable.ic_folder, tint = MaterialTheme.colorScheme.primary)
                Spacer(Modifier.width(16.dp))
                Column {
                    Text(folder, fontSize = 16.sp, lineHeight = 22.sp)
                    Text(
                        stringResource(R.string.folder_offer, deviceName),
                        fontSize = 13.sp,
                        lineHeight = 18.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Text(
                if (onAccept != null) {
                    stringResource(R.string.folder_offer_hint)
                } else {
                    stringResource(R.string.offer_banner_untrusted_phone, deviceName, folder)
                },
                fontSize = 13.sp,
                lineHeight = 18.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 16.dp, bottom = 8.dp),
            )
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth(),
            ) {
                TextButton(onClick = onIgnore, enabled = !accepting) { Text(stringResource(R.string.ignore), fontSize = 16.sp) }
                if (onAccept != null) {
                    Button(onClick = onAccept, enabled = !accepting, modifier = Modifier.heightIn(min = 48.dp)) {
                        Text(stringResource(R.string.accept), fontSize = 16.sp)
                    }
                }
            }
        }
    }
}

@Composable
internal fun Hint(text: String) {
    Text(
        text,
        fontSize = 13.sp,
        lineHeight = 18.sp,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(vertical = 16.dp),
    )
}


@Composable
internal fun PairingStartupFailure(onRetry: () -> Unit, onOpenDiscovery: (() -> Unit)?) {
    Text(stringResource(R.string.status_engine_failed), color = MaterialTheme.colorScheme.error)
    TextButton(onClick = onRetry) { Text(stringResource(R.string.retry)) }
    if (onOpenDiscovery != null) {
        TextButton(onClick = onOpenDiscovery) { Text(stringResource(R.string.network_servers)) }
    }
}
