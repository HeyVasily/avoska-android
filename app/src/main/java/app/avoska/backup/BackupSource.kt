package app.avoska.backup

import app.avoska.AppSettings
import app.avoska.engine.SelectionStore
import app.avoska.engine.StatusCache
import java.io.File
import java.security.MessageDigest
import java.util.Properties

/**
 * Reads the backup document from the app's stores in [files], field by field: the settings,
 * the address-free status copy and the selection. Never reads Syncthing's home (files/syncthing/).
 */
internal class BackupSource(private val files: File) {
    val settingsFile = File(files, "settings.properties")
    val pending = PendingRestore(File(files, RESTORE_FILE))

    /** Whether the user lets Avoska back up to Google; unreadable settings keep the default. */
    fun enabled(): Boolean = AppSettings(settingsFile).preferences.value.backupToGoogle

    /**
     * The current document, or null when a store is unreadable. While a restore is pending, the
     * computers and folders it still adds are in it, and its settings until they are applied, so
     * a backup in between never loses them.
     */
    fun read(): BackupDocument? {
        val prefs = AppSettings(settingsFile).preferences.value
        val statusFile = File(files, "status.json")
        val status = StatusCache(statusFile).load()
        if (status == null && statusFile.exists()) return null
        val selectionFile = File(files, "selection.json")
        val selection = SelectionStore(selectionFile)
        if (!selection.intact && selectionFile.exists()) return null
        val current = BackupDocument.of(
            prefs, status?.thisDeviceId.orEmpty(), status?.devices.orEmpty(), status?.folders.orEmpty(),
            selection::snapshot, selection.folderRemovals(),
        ) ?: return null
        val waiting = if (pending.exists()) pending.read() else null
        return waiting?.let { current.with(it, status?.thisDeviceId.orEmpty()) } ?: current
    }

    private fun BackupDocument.with(restore: PendingRestore.Pending, ownId: String): BackupDocument {
        val known = computers.map { it.id }.toSet() + ownId
        val all = computers + restore.document.computers.filter { it.id !in known }
        val ids = all.map { it.id }.toSet()
        val added = restore.document.folders.filter { f -> folders.none { it.id == f.id } }
            .map { it.copy(computers = it.computers.filter(ids::contains)) }.filter { it.computers.isNotEmpty() }
        return copy(
            settings = if (restore.localApplied) settings else restore.document.settings,
            computers = all,
            folders = folders + added,
        )
    }

    companion object {
        const val RESTORE_FILE = "restore.json"
    }
}

/** What one backup run does, decided from the switch, the transport and the stores. */
internal sealed interface BackupStep {
    /** The state Android keeps for the next run. */
    val state: String

    /** The switch is off: the copy in the backup goes. */
    data object Delete : BackupStep { override val state = OFF_STATE }

    /** Nothing goes to the backup; [current]: the backup holds the current state. */
    data class Keep(override val state: String, val current: Boolean) : BackupStep

    class Write(val document: ByteArray, override val state: String) : BackupStep
}

private const val OFF_STATE = "off"

/** Android's transport encrypts the backup on the device, or moves it straight to another phone. */
internal fun transportProtected(encrypted: Boolean, deviceTransfer: Boolean) = encrypted || deviceTransfer

/**
 * One backup run: off deletes the copy once; an unprotected transport, unreadable stores or an
 * unchanged document write nothing; otherwise the document goes in with its hash as the new state.
 */
internal fun backupStep(enabled: Boolean, protected: Boolean, oldState: String, document: () -> BackupDocument?): BackupStep {
    if (!enabled) return if (oldState == OFF_STATE) BackupStep.Keep(OFF_STATE, current = true) else BackupStep.Delete
    if (!protected) return BackupStep.Keep(oldState, current = false)
    val bytes = document()?.encode() ?: return BackupStep.Keep(oldState, current = false)
    val hash = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    return if (hash == oldState) BackupStep.Keep(hash, current = true) else BackupStep.Write(bytes, hash)
}

/**
 * The record after a run of [step], or null to keep [last]. Only Google's backup counts, not a
 * transfer to a new phone. With the switch off Google holds no copy, so no date is shown later.
 */
internal fun nextRecord(
    last: BackupRecord.State,
    enabled: Boolean,
    step: BackupStep,
    encrypted: Boolean,
    transfer: Boolean,
    now: Long,
): BackupRecord.State? = when {
    transfer -> null
    !enabled -> BackupRecord.State(null, unencrypted = false)
    !encrypted -> last.copy(unencrypted = true)
    step is BackupStep.Write || step is BackupStep.Keep && step.current -> BackupRecord.State(now, unencrypted = false)
    else -> last.copy(unencrypted = false)
}

/**
 * The outcome of the last backup run, for Settings: when the backup last held the current state,
 * and whether the last run found no encrypted transport. Kept apart from the settings, since
 * the backup agent writes it.
 */
class BackupRecord(private val file: File) {
    data class State(val lastMillis: Long?, val unencrypted: Boolean)

    fun read(): State = runCatching {
        val props = Properties().apply { file.inputStream().use(::load) }
        State(props.getProperty(KEY_LAST)?.toLongOrNull(), props.getProperty(KEY_UNENCRYPTED).toBoolean())
    }.getOrDefault(State(null, false))

    fun record(state: State) {
        runCatching {
            val tmp = File(file.path + ".tmp")
            tmp.outputStream().use { out ->
                Properties().apply {
                    state.lastMillis?.let { setProperty(KEY_LAST, it.toString()) }
                    setProperty(KEY_UNENCRYPTED, state.unencrypted.toString())
                }.store(out, null)
            }
            tmp.renameTo(file)
        }
    }

    private companion object {
        const val KEY_LAST = "lastBackup"
        const val KEY_UNENCRYPTED = "unencrypted"
    }
}
