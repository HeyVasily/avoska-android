package app.avoska.ui.pairing

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import app.avoska.R
import app.avoska.engine.AddDeviceResult
import app.avoska.engine.DeviceIds
import app.avoska.engine.EngineStatus
import app.avoska.engine.PendingDevice
import app.avoska.engine.SyncEngine
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

internal data class DeviceRequestAction(
    val busy: Boolean = false,
    val failures: Map<String, PendingDevice> = emptyMap(),
    val addedId: String? = null,
)

/** Answers the computers that ask to connect. Add adds a trusted computer; an untrusted one is added by its ID. */
internal class DeviceRequestsViewModel(private val engine: SyncEngine) : ViewModel() {
    val status = engine.status
    private val action = MutableStateFlow(DeviceRequestAction())
    val actions = action.asStateFlow()

    fun respond(device: PendingDevice, add: Boolean) {
        if (action.value.busy || action.value.addedId != null) return
        action.value = action.value.copy(busy = true)
        viewModelScope.launch {
            val saved = if (add) engine.addDevice(device.id) == AddDeviceResult.Added else engine.ignoreDevice(device.id)
            val added = saved && add
            action.value = DeviceRequestAction(
                failures = if (saved) action.value.failures - device.id else action.value.failures + (device.id to device),
                addedId = device.id.takeIf { added },
            )
        }
    }

    fun consumeAdded() { action.value = action.value.copy(addedId = null) }
}

@Composable
internal fun DeviceRequests(
    model: DeviceRequestsViewModel,
    active: Boolean,
) {
    val status by model.status.collectAsStateWithLifecycle()
    val action by model.actions.collectAsStateWithLifecycle()
    shownRequests(status, action).forEach { DeviceRequest(it, failed = it.id in action.failures, active && !action.busy, model::respond) }
}

/**
 * The computers whose question is shown: the ones that ask now and the ones whose answer was not saved.
 * Syncthing may no longer list the latter, when it saved the answer and its reply was lost: the order by ID, that
 * of the list, keeps the question and its error where the user tapped.
 */
internal fun shownRequests(status: EngineStatus, action: DeviceRequestAction): List<PendingDevice> =
    (status.pendingDevices + action.failures.values).distinctBy { it.id }
        .filter { request -> status.devices.none { it.id == request.id } }.sortedBy { it.id }

/** The name is what a computer the phone does not know calls itself, so it is quoted, with the start of its ID below. */
@Composable
private fun DeviceRequest(device: PendingDevice, failed: Boolean, enabled: Boolean, onAnswer: (PendingDevice, Boolean) -> Unit) {
    Surface(
        color = MaterialTheme.colorScheme.primaryContainer,
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
    ) {
        Column(Modifier.padding(start = 16.dp, end = 8.dp, top = 12.dp, bottom = 4.dp)) {
            Text(
                stringResource(R.string.device_request, device.name),
                fontSize = 16.sp,
                lineHeight = 22.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.padding(end = 8.dp),
            )
            Text(
                stringResource(R.string.device_request_id, DeviceIds.short(device.id)),
                fontSize = 13.sp,
                lineHeight = 18.sp,
                modifier = Modifier.padding(top = 2.dp, end = 8.dp),
            )
            if (failed) Text(stringResource(R.string.pairing_save_failed), color = MaterialTheme.colorScheme.error)
            FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) {
                TextButton(enabled = enabled, onClick = { onAnswer(device, false) }) {
                    Text(stringResource(R.string.ignore), fontSize = 15.sp)
                }
                Button(enabled = enabled, onClick = { onAnswer(device, true) }) {
                    Text(stringResource(R.string.add), fontSize = 15.sp)
                }
            }
        }
    }
}
