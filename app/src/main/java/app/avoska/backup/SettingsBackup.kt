package app.avoska.backup

import app.avoska.AppSettings
import app.avoska.Preferences
import app.avoska.engine.SelectionStore
import app.avoska.engine.SyncEngine

/** What Settings says under Back up to Google. */
sealed interface GoogleBackupState {
    data object Off : GoogleBackupState
    data object NoScreenLock : GoogleBackupState
    data object NotEncrypted : GoogleBackupState
    data object NoneYet : GoogleBackupState
    data class Last(val millis: Long) : GoogleBackupState
}

/** A checked file to import: the computers it adds, by name, and how many folders. */
data class ImportPreview(val document: BackupDocument, val computers: List<String>, val folders: Int)

/**
 * Export, import and the Google backup state for Settings. [selection], [pending] and [record]
 * are null in demo scenes, where an import replaces the settings only.
 */
class SettingsBackup(
    private val settings: AppSettings,
    private val engine: SyncEngine,
    private val selection: SelectionStore? = null,
    private val pending: PendingRestore? = null,
    private val record: BackupRecord? = null,
    private val deviceSecure: () -> Boolean = { true },
    /** Asks the engine to add the computers and folders of a pending restore. */
    private val restorePending: () -> Unit = {},
) {
    fun googleState(prefs: Preferences): GoogleBackupState {
        if (!prefs.backupToGoogle) return GoogleBackupState.Off
        if (!deviceSecure()) return GoogleBackupState.NoScreenLock
        val last = record?.read() ?: BackupRecord.State(null, false)
        return when {
            last.unencrypted -> GoogleBackupState.NotEncrypted
            last.lastMillis != null -> GoogleBackupState.Last(last.lastMillis)
            else -> GoogleBackupState.NoneYet
        }
    }

    /** The document of the phone's current state; null while the settings cannot be read. */
    fun export(): ByteArray? {
        val status = engine.status.value
        return BackupDocument.of(
            settings.preferences.value, status.thisDeviceId, status.devices, status.folders,
            { selection?.snapshot(it).orEmpty() }, selection?.folderRemovals().orEmpty(),
        )?.encode()
    }

    /** The checked document in [bytes] and what it adds; null when it is not a valid settings file. */
    fun preview(bytes: ByteArray): ImportPreview? {
        val document = BackupDocument.decode(bytes) ?: return null
        val status = engine.status.value
        val added = document.computers.filter { c -> c.id != status.thisDeviceId && status.devices.none { it.id == c.id } }
        val folders = document.folders.count { f -> status.folders.none { it.id == f.id } }
        return ImportPreview(document, added.map { it.name.ifBlank { it.id.substringBefore('-') } }, folders)
    }

    /**
     * Replaces the settings, restores the selection of folders the phone does not have and hands
     * the computers and folders to the engine. False, with nothing changed, when the pending restore
     * cannot be saved. Once the settings are replaced it returns true: if the last write fails, the
     * next start applies the same document again and the engine adds its computers then. Disk work:
     * call it off the main thread.
     */
    fun import(document: BackupDocument): Boolean {
        val status = engine.status.value
        val selection = selection
        val pending = pending
        if (selection == null || pending == null) {
            settings.restore(document.settings)
            return true
        }
        if (runCatching { pending.write(document, localApplied = false) }.isFailure) return false
        applyLocalRestore(
            document, settings, selection,
            hasFolder = { id -> status.folders.any { it.id == id } },
            hasComputer = { id -> id == status.thisDeviceId || status.devices.any { it.id == id } },
        )
        runCatching { pending.write(document, localApplied = true) }
            .onSuccess { restorePending() }
            .onFailure { android.util.Log.w("AvoskaBackup", "import: the engine part waits for the next start", it) }
        return true
    }
}
