package app.avoska.ui.pairing

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import app.avoska.R
import app.avoska.engine.AddDeviceResult
import app.avoska.engine.PendingDevice
import app.avoska.engine.SyncEngine
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

internal data class DeviceRequestAction(
    val busy: Boolean = false,
    val failures: Map<String, PendingDevice> = emptyMap(),
    val addedId: String? = null,
    val addedFrom: String? = null,
)

internal class DeviceRequestsViewModel(private val engine: SyncEngine) : ViewModel() {
    val status = engine.status
    private val action = MutableStateFlow(DeviceRequestAction())
    val actions = action.asStateFlow()

    fun respond(device: PendingDevice, from: String, add: Boolean, untrusted: Boolean = false) {
        if (action.value.busy || action.value.addedId != null) return
        action.value = action.value.copy(busy = true)
        viewModelScope.launch {
            val saved = if (add) engine.addDevice(device.id, untrusted) == AddDeviceResult.Added else engine.ignoreDevice(device.id)
            val added = saved && add
            action.value = DeviceRequestAction(
                failures = if (saved) action.value.failures - device.id else action.value.failures + (device.id to device),
                addedId = device.id.takeIf { added },
                addedFrom = from.takeIf { added },
            )
        }
    }

    fun consumeAdded() { action.value = action.value.copy(addedId = null, addedFrom = null) }

    fun clearFailure(deviceId: String) {
        action.value = action.value.copy(failures = action.value.failures - deviceId)
    }
}

@Composable
internal fun DeviceRequests(
    model: DeviceRequestsViewModel,
    active: Boolean,
    from: String,
    untrusted: Boolean = false,
) {
    val status by model.status.collectAsStateWithLifecycle()
    val action by model.actions.collectAsStateWithLifecycle()
    val requests = (status.pendingDevices + action.failures.values).distinctBy { it.id }
    requests.forEach { device ->
        Column(Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
            Text(stringResource(R.string.device_connect_request, device.name, device.id.substringBefore('-')))
            if (device.id in action.failures) {
                Text(stringResource(R.string.pairing_save_failed), color = MaterialTheme.colorScheme.error)
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) {
                TextButton(enabled = active && !action.busy, onClick = { model.respond(device, from, add = false) }) {
                    Text(stringResource(R.string.ignore))
                }
                TextButton(enabled = active && !action.busy, onClick = { model.respond(device, from, add = true, untrusted = untrusted) }) {
                    Text(stringResource(R.string.add))
                }
            }
        }
    }
}
