package app.avoska.ui.pairing

import android.text.format.DateUtils
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.avoska.R
import app.avoska.engine.Connection
import app.avoska.engine.Device
import app.avoska.engine.EngineStatus
import app.avoska.ui.common.AccentOutlinedButton
import app.avoska.ui.common.AppTopBar
import app.avoska.ui.common.SettingsAction
import app.avoska.ui.files.OfflineBanner
import java.time.Instant

/** A configured computer as pairing shows it. */
enum class PeerState { CONNECTED, CONNECTING, OFFLINE }

/** Connecting while Syncthing starts or its first connections come up; offline after that. */
internal fun peerState(device: Device, connection: Connection): PeerState = when {
    device.connected -> PeerState.CONNECTED
    connection == Connection.Connecting -> PeerState.CONNECTING
    else -> PeerState.OFFLINE
}

/**
 * Flow 1 with computers configured, no folder and no pending offer: every computer with its
 * connection state, what to do next, Add another computer and Settings. The home screen of
 * pairing, so it has no back arrow.
 */
@Composable
internal fun ComputersScreen(
    status: EngineStatus,
    active: Boolean,
    onAddComputer: () -> Unit,
    onOpenSettings: () -> Unit,
    deviceRequests: @Composable () -> Unit = {},
    onTurnOffOffline: (() -> Unit)? = null,
    onRetryStart: (() -> Unit)? = null,
    onOpenDiscovery: (() -> Unit)? = null,
    now: () -> Instant = Instant::now,
) {
    KeepScreenOnWhileWaiting(active && onTurnOffOffline == null)
    Scaffold(
        topBar = {
            AppTopBar(stringResource(R.string.computers_title), onBack = null, actions = { SettingsAction(onOpenSettings) })
        },
        containerColor = MaterialTheme.colorScheme.background,
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).padding(horizontal = 16.dp)) {
            Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
                onTurnOffOffline?.let { OfflineBanner(it, R.string.pairing_offline_banner) }
                onRetryStart?.let { PairingStartupFailure(it, onOpenDiscovery) }
                val anyConnected = status.devices.any { it.connected }
                Hint(stringResource(if (anyConnected) R.string.computers_share_folder else R.string.computers_none_connected))
                status.devices.forEach { device ->
                    val state = peerState(device, status.connection)
                    DeviceLine(
                        name = device.name ?: device.id.substringBefore('-'),
                        status = when (state) {
                            PeerState.CONNECTED -> stringResource(R.string.connected)
                            PeerState.CONNECTING -> stringResource(R.string.status_connecting)
                            PeerState.OFFLINE -> device.lastSeen?.let {
                                val seen = DateUtils.getRelativeTimeSpanString(
                                    it.toEpochMilli(), now().toEpochMilli(), DateUtils.MINUTE_IN_MILLIS,
                                ).toString()
                                stringResource(R.string.computer_offline_seen, seen)
                            } ?: stringResource(R.string.computer_never_connected)
                        },
                        connected = state == PeerState.CONNECTED,
                        progress = state == PeerState.CONNECTING,
                    )
                }
                if (status.thisDeviceId.isNotEmpty()) PairingInstructions(status.thisDeviceName, status.thisDeviceId)
                deviceRequests()
            }
            AccentOutlinedButton(
                onClick = onAddComputer,
                modifier = Modifier.fillMaxWidth().padding(vertical = 16.dp).heightIn(min = 48.dp),
            ) { Text(stringResource(R.string.add_another_computer), fontSize = 16.sp) }
        }
    }
}
