package app.avoska.backup

import app.avoska.AppSettings
import app.avoska.engine.DeviceIds
import app.avoska.engine.SelectionStore
import app.avoska.engine.StatusCache
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.File
import java.security.MessageDigest
import java.util.Properties

/**
 * Reads the backup document from the app's stores in [files], field by field: the settings,
 * the address-free status copy and the selection; and, apart from it, the phone's identity. Nothing
 * else in Syncthing's home (files/syncthing/) is read.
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

    /**
     * The identity entity of this phone ([androidId]), or null when there is no identity to keep: none
     * yet, one that a restore replaces, or one Syncthing has not started with.
     */
    fun identity(androidId: String?): ByteArray? {
        if (androidId.isNullOrBlank()) return null
        val identity = IdentityStore(File(files, "syncthing"), pending).read() ?: return null
        val id = DeviceIds.ofCertificate(identity.cert) ?: return null
        if (id != StatusCache(File(files, "status.json")).load()?.thisDeviceId) return null
        return IdentityEntity.encode(identity, androidId)
    }

    /**
     * Saves the entities Android hands back as a pending restore. Without valid settings nothing is
     * restored; an identity that is not valid, or of another phone, is left out. Returns whether a
     * restore was saved.
     */
    fun restore(settings: ByteArray?, identity: ByteArray?, androidId: String?): Boolean {
        val document = settings?.let(BackupDocument::decode) ?: return false
        val own = identity?.let { IdentityEntity.decode(it, androidId) }
        pending.write(document, localApplied = false, secrets = own?.let { BackupSecrets(it) })
        return true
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
    val hash = sha256(bytes)
    return if (hash == oldState) BackupStep.Keep(hash, current = true) else BackupStep.Write(bytes, hash)
}

private fun sha256(bytes: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

/**
 * The identity as its own entity in Google's backup. It names the phone by a hash of ANDROID_ID, which
 * stays the same when the app is installed again and differs on another phone and after a factory
 * reset: there it is not restored, so two phones never get one ID.
 */
internal object IdentityEntity {
    const val MAX_BYTES = 32 * 1024
    private const val VERSION = 1

    fun encode(identity: DeviceIdentity, androidId: String): ByteArray =
        JsonObject(mapOf("version" to JsonPrimitive(VERSION), "androidId" to JsonPrimitive(phone(androidId))) + identity.toJson())
            .toString().toByteArray(Charsets.UTF_8)

    fun decode(bytes: ByteArray, androidId: String?): DeviceIdentity? = runCatching {
        require(bytes.size <= MAX_BYTES && !androidId.isNullOrBlank())
        val root = Json.parseToJsonElement(bytes.toString(Charsets.UTF_8)) as JsonObject
        require((root["version"] as JsonPrimitive).content == VERSION.toString() && root.text("androidId") == phone(androidId))
        DeviceIdentity.parse(root)
    }.getOrNull()

    private fun phone(androidId: String) = sha256("avoska-identity-$VERSION:$androidId".toByteArray(Charsets.UTF_8))
}

/** What one backup run does with the identity entity. */
internal sealed interface IdentityStep {
    val state: String

    data object Delete : IdentityStep { override val state = NO_IDENTITY }
    data class Keep(override val state: String) : IdentityStep
    class Write(val entity: ByteArray, override val state: String) : IdentityStep
}

private const val NO_IDENTITY = "none"

/**
 * One backup run for the identity, which leaves the phone only encrypted on it, for the backup: never
 * in a [transfer], where the new phone would share it. With the switch off or without encryption
 * the copy in the backup goes, unless [oldState] says there is none.
 */
internal fun identityStep(enabled: Boolean, encrypted: Boolean, transfer: Boolean, oldState: String, entity: () -> ByteArray?): IdentityStep {
    val keep = IdentityStep.Keep(oldState)
    if (!enabled) return if (oldState == NO_IDENTITY) keep else IdentityStep.Delete
    if (transfer) return keep
    if (!encrypted) return if (oldState == NO_IDENTITY) keep else IdentityStep.Delete
    val bytes = entity() ?: return keep
    val hash = sha256(bytes)
    return if (hash == oldState) keep else IdentityStep.Write(bytes, hash)
}

/** What Android keeps from one backup run for the next: the state of each entity, empty when unknown. */
internal data class BackupState(val settings: String = "", val identity: String = "") {
    fun encode() = "settings=$settings\nidentity=$identity"

    companion object {
        /** Also of the version that kept the settings' state alone. */
        fun decode(text: String): BackupState {
            if ('=' !in text) return BackupState(text)
            val lines = text.lines().associate { it.substringBefore('=') to it.substringAfter('=', "") }
            return BackupState(lines["settings"].orEmpty(), lines["identity"].orEmpty())
        }
    }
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
