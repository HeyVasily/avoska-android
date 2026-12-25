package app.avoska.ui.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.avoska.AppSettings
import app.avoska.R
import app.avoska.Preferences
import app.avoska.backup.GoogleBackupState
import app.avoska.backup.SettingsBackup
import app.avoska.engine.NetworkLevel
import app.avoska.engine.SyncLevels
import app.avoska.engine.DataUsed
import app.avoska.engine.Device
import app.avoska.engine.EngineStatus
import app.avoska.engine.ListSource
import app.avoska.engine.NetworkMode
import app.avoska.engine.SharedFolder
import app.avoska.engine.SyncEngine
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.delay
import java.time.YearMonth

private const val STOP_TIMEOUT_MILLIS = 5_000L

private fun build(status: EngineStatus, prefs: Preferences) = SettingsUiState(
    devices = status.devices,
    folders = status.folders,
    levels = prefs.levels,
    networkMode = prefs.networkServers.mode.takeUnless { prefs.networkUnreadable },
    offlineMode = prefs.offlineMode,
    playWithScreenOff = prefs.playWithScreenOff,
    backgroundSync = prefs.backgroundSync,
    usedBytes = status.onDeviceBytes.takeIf { status.libraryRead },
    freeBytes = status.freeBytes,
    canEditDevices = status.listSource == ListSource.LIVE,
    backupToGoogle = prefs.backupToGoogle,
)

data class SettingsUiState(
    val devices: List<Device>,
    val folders: List<SharedFolder>,
    val levels: SyncLevels,
    /** Null when the saved choice could not be read. */
    val networkMode: NetworkMode?,
    val offlineMode: Boolean,
    val backgroundSync: Boolean = true,
    /** Null until the copies on the phone are counted. */
    val usedBytes: Long?,
    val freeBytes: Long,
    val canEditDevices: Boolean = false,
    val playWithScreenOff: Boolean = true,
    val backupToGoogle: Boolean = true,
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
    val removalBytes: Long? = null,
    val retryIntroducer: Boolean? = null,
    /** The rename dialog of a computer is open. */
    val renaming: Boolean = false,
)

class SettingsViewModel(
    private val engine: SyncEngine,
    private val settings: AppSettings,
    private val backup: SettingsBackup = SettingsBackup(settings, engine),
) : ViewModel() {
    val uiState: StateFlow<SettingsUiState> = combine(engine.status, settings.preferences, ::build)
        .stateIn(
            viewModelScope,
            SharingStarted.WhileSubscribed(STOP_TIMEOUT_MILLIS),
            build(engine.status.value, settings.preferences.value),
        )

    private val itemSheet = MutableStateFlow<ItemSheet?>(null)
    val sheet = itemSheet.asStateFlow()
    private val removalErrors = Channel<Int>(Channel.BUFFERED)
    val removalMessages = removalErrors.receiveAsFlow()

    private class RemovalCheck(var liveSizeChanged: Boolean = false)

    private var measurement: Job? = null
    private var removalCheck: RemovalCheck? = null

    fun openItem(item: SettingsItem) {
        removalCheck = null
        measurement?.cancel()
        itemSheet.value = ItemSheet(item)
        measurement = if (item is SettingsItem.Folder) {
            viewModelScope.launch {
                engine.folderRemovalBytes(item.id).collect { bytes ->
                    val current = itemSheet.value
                    if (current?.item == item && current.removalBytes != bytes) {
                        removalCheck?.liveSizeChanged = true
                        itemSheet.value = current.copy(removalBytes = bytes)
                    }
                }
            }
        } else null
    }

    fun closeItem() {
        removalCheck = null
        measurement?.cancel()
        measurement = null
        itemSheet.value = null
    }

    fun setIntroducer(enabled: Boolean) {
        val current = itemSheet.value?.takeUnless { it.busy || it.confirming || it.renaming } ?: return
        val device = current.item as? SettingsItem.Device ?: return
        val saving = current.copy(busy = true, error = null, retryIntroducer = null)
        itemSheet.value = saving
        viewModelScope.launch {
            val saved = engine.setIntroducer(device.id, enabled)
            if (itemSheet.value === saving) {
                itemSheet.value = saving.copy(
                    busy = false,
                    retryIntroducer = enabled.takeUnless { saved },
                )
            }
        }
    }

    /** The computer then offers [folderId] again. */
    fun stopIgnoring(folderId: String) {
        val current = itemSheet.value?.takeUnless { it.busy || it.confirming || it.renaming } ?: return
        val device = current.item as? SettingsItem.Device ?: return
        val saving = current.copy(busy = true, error = null)
        itemSheet.value = saving
        viewModelScope.launch {
            val saved = engine.stopIgnoringFolder(device.id, folderId)
            itemSheet.update { if (it !== saving) it else saving.copy(busy = false, error = R.string.stop_ignoring_failed.takeUnless { saved }) }
        }
    }

    fun askRename() {
        itemSheet.update { current ->
            if (current?.item is SettingsItem.Device && !current.busy) current.copy(renaming = true, error = null) else current
        }
    }

    fun cancelRename() = itemSheet.update { if (it?.busy == false) it.copy(renaming = false, error = null) else it }

    /** The dialog stays, with the typed name, when it could not be saved. */
    fun rename(name: String) {
        val current = itemSheet.value?.takeIf { it.renaming && !it.busy } ?: return
        val saving = current.copy(busy = true, error = null)
        itemSheet.value = saving
        viewModelScope.launch {
            val saved = engine.renameDevice(current.item.id, name)
            itemSheet.update {
                if (it !== saving) it
                else saving.copy(busy = false, renaming = !saved, error = R.string.rename_device_failed.takeUnless { saved })
            }
        }
    }

    fun askRemove() {
        itemSheet.update { current ->
            if (current != null && !current.busy) current.copy(confirming = true, error = null) else current
        }
    }

    fun cancelRemove() {
        val current = itemSheet.value?.takeIf { it.confirming } ?: return
        removalCheck = null
        itemSheet.value = current.copy(confirming = false, busy = false)
    }

    fun confirmRemove(displayedBytes: Long?) {
        val current = itemSheet.value?.takeIf { it.confirming && !it.busy } ?: return
        val folder = current.item as? SettingsItem.Folder
        if (folder == null) {
            remove(current)
            return
        }
        val check = RemovalCheck()
        removalCheck = check
        itemSheet.value = current.copy(busy = true)
        viewModelScope.launch {
            val bytes = engine.folderRemovalBytes(folder.id).first()
            if (removalCheck !== check) return@launch
            removalCheck = null
            val latest = checkNotNull(itemSheet.value)
            val checked = latest.copy(
                busy = false,
                removalBytes = if (check.liveSizeChanged) latest.removalBytes else bytes,
            )
            if (bytes == displayedBytes && checked.removalBytes == displayedBytes) remove(checked)
            else itemSheet.value = checked
        }
    }

    private fun remove(current: ItemSheet) {
        if (current.busy) return
        val removing = current.copy(confirming = false, busy = true, error = null)
        itemSheet.value = removing
        when (val item = current.item) {
            is SettingsItem.Folder -> {
                if (engine.removeFolder(item.id)) closeItem()
                else itemSheet.value = current.copy(confirming = false, error = R.string.remove_folder_not_saved)
            }
            is SettingsItem.Device -> viewModelScope.launch {
                val removed = engine.removeDevice(item.id)
                if (itemSheet.value === removing) {
                    itemSheet.value = if (removed) null else current.copy(confirming = false)
                }
                if (!removed) removalErrors.send(R.string.remove_device_failed)
            }
        }
    }

    fun setOfflineMode(enabled: Boolean) = settings.setOfflineMode(enabled)
    fun setPlayWithScreenOff(enabled: Boolean) = settings.setPlayWithScreenOff(enabled)

    fun setBackgroundSync(enabled: Boolean) = settings.setBackgroundSync(enabled)

    private val backupChecks = MutableStateFlow(0)

    /** Read again on each [checkBackup], since the screen lock and the backup agent change it outside the app. */
    val googleBackup: StateFlow<GoogleBackupState> = combine(settings.preferences, backupChecks) { prefs, _ -> backup.googleState(prefs) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MILLIS), backup.googleState(settings.preferences.value))

    fun checkBackup() = backupChecks.update { it + 1 }

    /** Scrolls the Backup section into view once; for screenshot scenes. */
    internal var revealBackup = false

    /** Scrolls to the last row once; for screenshot scenes. */
    internal var revealEnd = false

    fun setBackupToGoogle(enabled: Boolean) = settings.setBackupToGoogle(enabled)
}

/** The "Sync changes on", "Download large files on" and "Large file size" screens. */
class SyncLevelsViewModel(private val settings: AppSettings) : ViewModel() {
    val levels: StateFlow<SyncLevels> = settings.preferences.map { it.levels }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MILLIS), settings.preferences.value.levels)

    fun setChanges(level: NetworkLevel) = settings.setChangesLevel(level)
    fun setLarge(level: NetworkLevel) = settings.setLargeLevel(level)
    fun setLargeBytes(bytes: Long) = settings.setLargeBytes(bytes)
}

/** One month of data used, newest first on the Data used screen. */
data class MonthDataUsed(val month: YearMonth, val used: DataUsed)

/**
 * The current month, even before anything was counted, then earlier months with data, newest
 * first. A stored later month (the clock moved back) stays saved and shows again once current.
 */
fun dataUsedMonths(dataUsed: Map<YearMonth, DataUsed>, current: YearMonth): List<MonthDataUsed> =
    listOf(MonthDataUsed(current, dataUsed[current] ?: DataUsed())) +
        dataUsed.entries.filter { it.key < current }.sortedByDescending { it.key }
            .map { (month, used) -> MonthDataUsed(month, used) }

/** How often a visible Data used screen checks whether a new month began. */
internal const val MONTH_CHECK_MILLIS = 60_000L

class DataUsedViewModel(settings: AppSettings, currentMonth: () -> YearMonth = YearMonth::now) : ViewModel() {
    // Read while the screen is visible, and at once each time it subscribes again.
    private val month = flow {
        while (true) {
            emit(currentMonth())
            delay(MONTH_CHECK_MILLIS)
        }
    }.distinctUntilChanged()

    val months: StateFlow<List<MonthDataUsed>> = combine(settings.preferences, month) { prefs, current ->
        dataUsedMonths(prefs.dataUsed, current)
    }.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(),
        dataUsedMonths(settings.preferences.value.dataUsed, currentMonth()),
    )
}

class DeviceIdViewModel(engine: SyncEngine) : ViewModel() {
    val deviceId: StateFlow<String> = engine.status.map { it.thisDeviceId }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MILLIS), engine.status.value.thisDeviceId)
}
