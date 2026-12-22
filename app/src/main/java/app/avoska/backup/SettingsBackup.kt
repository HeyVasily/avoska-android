package app.avoska.backup

import app.avoska.AppSettings
import app.avoska.Preferences
import app.avoska.engine.EngineStatus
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

/**
 * A checked file to restore: the computers it adds, by name, and how many folders. [asksId]: the file
 * holds an identity the phone can take over, so the user chooses which device ID it has.
 */
data class RestorePreview(val file: BackupFile, val computers: List<String>, val folders: Int, val asksId: Boolean = false)

sealed interface BackupCheck {
    data class Valid(val preview: RestorePreview) : BackupCheck
    data object NeedsPassword : BackupCheck

    /** The password is wrong or the file is damaged. */
    data object Locked : BackupCheck
    data object NotABackup : BackupCheck
}

sealed interface SavedBackup {
    class Ready(val bytes: ByteArray) : SavedBackup

    /** The identity or the folder passwords are there only once Syncthing has started. */
    data class NeedsSyncthing(val offlineMode: Boolean) : SavedBackup
    data object Failed : SavedBackup
}

/**
 * Backup files and the Google backup state for the screens. [selection], [pending], [identity] and
 * [record] are null in demo scenes, where a restore replaces the settings only.
 */
class SettingsBackup(
    private val settings: AppSettings,
    private val engine: SyncEngine,
    private val selection: SelectionStore? = null,
    private val pending: PendingRestore? = null,
    private val record: BackupRecord? = null,
    private val deviceSecure: () -> Boolean = { true },
    private val identity: IdentityStore? = null,
    /** The device ID of a pair Syncthing can load, null of any other. */
    private val identityId: (DeviceIdentity) -> String? = { null },
    /** Asks the engine for the rest of a pending restore: the identity, the computers and the folders. */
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

    /** Changes from the phone that no computer has: a backup does not hold them. */
    fun hasUnsentChanges(): Boolean = engine.phoneChanges.value.isNotEmpty() || !engine.changeQueueReadable.value

    /**
     * The backup file of the phone's current state, encrypted unless [password] is empty;
     * [withSecrets] adds the identity and the folder passwords. Takes a moment: call it off the main thread.
     */
    suspend fun save(password: String, withSecrets: Boolean): SavedBackup {
        val prefs = settings.preferences.value
        val status = engine.status.value
        val document = BackupDocument.of(
            prefs, status.thisDeviceId, status.devices, status.folders,
            { selection?.snapshot(it).orEmpty() }, selection?.folderRemovals().orEmpty(),
        ) ?: return SavedBackup.Failed
        val secrets = if (withSecrets) secrets(document, status) ?: return SavedBackup.NeedsSyncthing(prefs.offlineMode) else null
        return BackupFile(document, secrets).encode(password)?.let(SavedBackup::Ready) ?: SavedBackup.Failed
    }

    private suspend fun secrets(document: BackupDocument, status: EngineStatus): BackupSecrets? {
        val own = identity?.read()?.takeIf { identityId(it) == status.thisDeviceId } ?: return null
        val removing = selection?.folderRemovals().orEmpty()
        val folders = status.folders.filter { it.passwordDeviceIds.isNotEmpty() && it.id !in removing }
        if (folders.isEmpty()) return BackupSecrets(own)
        val passwords = engine.folderPasswords() ?: return null
        val computers = document.computers.map { it.id }.toSet()
        val open = document.folders.associate { it.id to it.computers }
        return BackupSecrets(own, folders.mapNotNull { folder ->
            val shares = passwords[folder.id].orEmpty()
                .filterKeys { it in computers && it !in open[folder.id].orEmpty() }
                .map { (computer, password) -> PasswordShare(computer, password) }
            if (shares.isEmpty()) null else PasswordFolder(folder.id, folder.label, selection?.snapshot(folder.id).orEmpty(), shares)
        })
    }

    /** Checks the whole file in [bytes] and says what it adds; changes nothing. Call it off the main thread. */
    fun check(bytes: ByteArray, password: String?): BackupCheck = when (val opened = BackupFile.open(bytes, password)) {
        is BackupFile.Opened.Valid -> BackupCheck.Valid(preview(opened.file))
        BackupFile.Opened.NeedsPassword -> BackupCheck.NeedsPassword
        BackupFile.Opened.Locked -> BackupCheck.Locked
        BackupFile.Opened.NotABackup -> BackupCheck.NotABackup
    }

    private fun preview(file: BackupFile): RestorePreview {
        val status = engine.status.value
        val (document, secrets) = file
        val added = document.computers.filter { c -> c.id != status.thisDeviceId && status.devices.none { it.id == c.id } }
        val folders = document.folders.map { it.id } + secrets?.passwordFolders.orEmpty().map { it.id }
        // The phone's own ID needs no question, and it cannot take that of a computer it syncs with.
        val id = secrets?.identity?.let(identityId)
        val asksId = id != null && id != status.thisDeviceId && status.devices.none { it.id == id }
        return RestorePreview(
            file, added.map { it.name.ifBlank { it.id.substringBefore('-') } },
            folders.distinct().count { f -> status.folders.none { it.id == f } }, asksId,
        )
    }

    /**
     * Replaces the settings, restores the selection of folders the phone does not have and hands
     * the rest to the engine: the identity if the user chose it ([keepId]), the computers and the
     * folders with their passwords. False, with nothing changed, when the pending restore cannot be
     * saved. Once the settings are replaced it returns true: if the last write fails, the next start
     * applies the same document again. Disk work: call it off the main thread.
     */
    fun restore(preview: RestorePreview, keepId: Boolean): Boolean {
        val status = engine.status.value
        val document = preview.file.document
        val selection = selection
        val pending = pending
        if (selection == null || pending == null) {
            settings.restore(document.settings)
            return true
        }
        val secrets = preview.file.secrets
            ?.let { if (keepId && preview.asksId) it else it.copy(identity = null) }
            ?.takeIf { it.identity != null || it.passwordFolders.isNotEmpty() }
        if (runCatching { pending.write(document, localApplied = false, secrets) }.isFailure) return false
        applyLocalRestore(
            document, settings, selection,
            hasFolder = { id -> status.folders.any { it.id == id } },
            hasComputer = { id -> id == status.thisDeviceId || status.devices.any { it.id == id } },
            secrets = secrets,
            hadComputers = status.devices.isNotEmpty(),
        )
        runCatching { pending.localApplied(document) }
            .onSuccess { restorePending() }
            .onFailure { android.util.Log.w("AvoskaBackup", "restore: the engine part waits for the next start: ${it.javaClass.simpleName}") }
        return true
    }
}
