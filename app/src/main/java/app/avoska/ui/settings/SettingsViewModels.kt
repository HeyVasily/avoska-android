package app.avoska.ui.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.avoska.AppSettings
import app.avoska.Preferences
import app.avoska.SyncNetwork
import app.avoska.engine.Device
import app.avoska.engine.EngineStatus
import app.avoska.engine.NetworkMode
import app.avoska.engine.SharedFolder
import app.avoska.engine.SyncEngine
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn

private const val STOP_TIMEOUT_MILLIS = 5_000L

private fun build(status: EngineStatus, prefs: Preferences) = SettingsUiState(
    devices = status.devices,
    folders = status.folders,
    syncNetwork = prefs.syncNetwork,
    networkMode = prefs.networkServers.mode.takeUnless { prefs.networkUnreadable },
    offlineMode = prefs.offlineMode,
    usedBytes = status.onDeviceBytes,
    failedDeviceRemovals = status.failedDeviceRemovals,
    freeBytes = status.freeBytes,
)

data class SettingsUiState(
    val devices: List<Device>,
    val folders: List<SharedFolder>,
    val syncNetwork: SyncNetwork,
    /** Null when the saved choice could not be read. */
    val networkMode: NetworkMode?,
    val offlineMode: Boolean,
    val usedBytes: Long,
    val freeBytes: Long,
    val failedDeviceRemovals: Set<String> = emptySet(),
)

sealed interface SettingsItem {
    val id: String
    data class Device(override val id: String) : SettingsItem
    data class Folder(override val id: String) : SettingsItem
}

data class ItemSheet(
    val item: SettingsItem,
    val confirming: Boolean = false,
    val busy: Boolean = false,
    val error: Int? = null,
)

class SettingsViewModel(private val engine: SyncEngine, private val settings: AppSettings) : ViewModel() {
    val uiState: StateFlow<SettingsUiState> = combine(engine.status, settings.preferences, ::build)
        .stateIn(
            viewModelScope,
            SharingStarted.WhileSubscribed(STOP_TIMEOUT_MILLIS),
            build(engine.status.value, settings.preferences.value),
        )

    private val itemSheet = MutableStateFlow<ItemSheet?>(null)
    val sheet = itemSheet.asStateFlow()

    fun openItem(item: SettingsItem) { itemSheet.value = ItemSheet(item) }
    fun closeItem() { itemSheet.value = null }
    fun askRemove() { itemSheet.value = itemSheet.value?.copy(confirming = true, error = null) }
    fun cancelRemove() { itemSheet.value = itemSheet.value?.copy(confirming = false) }

    fun confirmRemove() {
        val current = itemSheet.value?.takeIf { it.confirming } ?: return
        remove(current)
    }

    fun retryDeviceRemoval() {
        val current = itemSheet.value ?: return
        if (current.item is SettingsItem.Device &&
            (current.error != null || current.item.id in engine.status.value.failedDeviceRemovals)
        ) remove(current)
    }

    private fun remove(current: ItemSheet) {
        if (current.busy) return
        val removing = current.copy(confirming = false, busy = true, error = null)
        itemSheet.value = removing
        when (val item = current.item) {
            is SettingsItem.Folder -> {
                itemSheet.value = if (engine.removeFolder(item.id)) null
                    else current.copy(confirming = false, error = app.avoska.R.string.remove_folder_not_saved)
            }
            is SettingsItem.Device -> viewModelScope.launch {
                val removed = engine.removeDevice(item.id)
                if (itemSheet.value === removing) {
                    itemSheet.value = if (removed) null
                        else current.copy(confirming = false, error = app.avoska.R.string.remove_device_failed)
                }
            }
        }
    }

    fun setOfflineMode(enabled: Boolean) = settings.setOfflineMode(enabled)
}

class SyncNetworkViewModel(private val settings: AppSettings) : ViewModel() {
    val selected: StateFlow<SyncNetwork> = settings.preferences.map { it.syncNetwork }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MILLIS), settings.preferences.value.syncNetwork)

    fun select(network: SyncNetwork) = settings.setSyncNetwork(network)
}

class DeviceIdViewModel(engine: SyncEngine) : ViewModel() {
    val deviceId: StateFlow<String> = engine.status.map { it.thisDeviceId }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MILLIS), engine.status.value.thisDeviceId)
}
