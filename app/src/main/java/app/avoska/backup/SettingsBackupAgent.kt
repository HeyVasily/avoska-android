package app.avoska.backup

import android.annotation.SuppressLint
import android.app.backup.BackupAgent
import android.app.backup.BackupDataInput
import android.app.backup.BackupDataOutput
import android.os.ParcelFileDescriptor
import android.provider.Settings
import android.util.Log
import app.avoska.DebugHooks
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/**
 * Android's key-value backup: the settings document as one gzipped entity, and the phone's identity as
 * another ([IdentityEntity]). The settings go only where Android encrypts the backup on the device or
 * moves it straight to a new phone, the identity only where it encrypts. Restore only saves them as a
 * pending restore; the app applies it at its next start. Nothing of either reaches the log.
 */
class SettingsBackupAgent : BackupAgent() {
    override fun onBackup(oldState: ParcelFileDescriptor?, data: BackupDataOutput, newState: ParcelFileDescriptor) {
        val source = BackupSource(filesDir)
        val flags = data.transportFlags
        val encrypted = flags and FLAG_CLIENT_SIDE_ENCRYPTION_ENABLED != 0 ||
            DebugHooks.fakeBackupEncryption && flags and FAKE_ENCRYPTION != 0
        val transfer = flags and FLAG_DEVICE_TO_DEVICE_TRANSFER != 0
        val old = oldState
            ?.let { runCatching { FileInputStream(it.fileDescriptor).readBytes().toString(Charsets.UTF_8) }.getOrNull() }
            .orEmpty().let(BackupState::decode)
        val enabled = source.enabled()
        // A transfer to a new phone always carries the whole document, whatever the last state says.
        val step = backupStep(enabled, transportProtected(encrypted, transfer), if (transfer) "" else old.settings, source::read)
        when (step) {
            BackupStep.Delete -> data.writeEntityHeader(KEY, -1)
            is BackupStep.Write -> data.entity(KEY, gzip(step.document))
            is BackupStep.Keep -> Unit
        }
        val anyTransfer = flags and (FLAG_DEVICE_TO_DEVICE_TRANSFER or IOS_TRANSFER) != 0
        val identity = identityStep(enabled, encrypted, anyTransfer, old.identity) { source.identity(androidId(), ResetRecord.isSet(this)) }
        when (identity) {
            IdentityStep.Delete -> data.writeEntityHeader(IDENTITY_KEY, -1)
            is IdentityStep.Write -> data.entity(IDENTITY_KEY, identity.entity)
            is IdentityStep.Keep -> Unit
        }
        FileOutputStream(newState.fileDescriptor).use {
            it.write(BackupState(step.state, identity.state).encode().toByteArray(Charsets.UTF_8))
        }
        if (endsReset(identity)) runCatching { if (ResetRecord.isSet(this)) ResetRecord.set(this, false) }
        Log.i(TAG, "backup: settings ${step::class.simpleName}, identity ${identity::class.simpleName}, flags $flags")
        val record = BackupRecord(File(filesDir, RECORD_FILE))
        nextRecord(record.read(), enabled, step, encrypted, transfer, System.currentTimeMillis())?.let(record::record)
    }

    /** Never throws: Android would then clear the app's data. */
    override fun onRestore(data: BackupDataInput, appVersionCode: Int, newState: ParcelFileDescriptor) {
        val entities = mutableMapOf<String, ByteArray>()
        runCatching {
            while (data.readNextHeader()) {
                val limit = when (data.key) {
                    KEY -> BackupDocument.MAX_BYTES
                    IDENTITY_KEY -> IdentityEntity.MAX_BYTES
                    else -> 0
                }
                if (data.dataSize !in 1..limit) data.skipEntityData()
                else entities[data.key] = ByteArray(data.dataSize).also { data.readEntityData(it, 0, it.size) }
            }
        }.onFailure { Log.w(TAG, "restore: not read whole: ${it.javaClass.simpleName}") }
        runCatching {
            val settings = entities[KEY]?.let { runCatching { gunzip(it) }.getOrNull() }
            BackupSource(filesDir).restore(settings, entities[IDENTITY_KEY], androidId())
        }.onSuccess { saved -> if (!saved) Log.w(TAG, "restore: the backup is not valid") }
            .onFailure { Log.w(TAG, "restore: not saved: ${it.javaClass.simpleName}") }
    }

    private fun BackupDataOutput.entity(key: String, bytes: ByteArray) {
        writeEntityHeader(key, bytes.size)
        writeEntityData(bytes, bytes.size)
    }

    /** Only its hash leaves the app, in the backup that this phone's own identity is in. */
    @SuppressLint("HardwareIds")
    private fun androidId(): String? = Settings.Secure.getString(contentResolver, Settings.Secure.ANDROID_ID)

    private companion object {
        const val TAG = "AvoskaBackup"
        const val KEY = "settings"
        const val IDENTITY_KEY = "identity"

        /** BackupAgent.FLAG_CROSS_PLATFORM_DATA_TRANSFER_IOS, which Android has from version 36.1. */
        const val IOS_TRANSFER = 1 shl 3

        /**
         * BackupAgent.FLAG_FAKE_CLIENT_SIDE_ENCRYPTION_ENABLED (hidden): Android's local test
         * transport sets it in place of the real flag when told to fake encryption.
         */
        const val FAKE_ENCRYPTION = 1 shl 31

        fun gzip(bytes: ByteArray): ByteArray =
            ByteArrayOutputStream().also { out -> GZIPOutputStream(out).use { it.write(bytes) } }.toByteArray()

        /** At most [BackupDocument.MAX_BYTES] unpacked; a larger document is not valid anyway. */
        fun gunzip(bytes: ByteArray): ByteArray = GZIPInputStream(bytes.inputStream()).use { input ->
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                out.write(buffer, 0, n)
                if (out.size() > BackupDocument.MAX_BYTES) break
            }
            out.toByteArray()
        }
    }
}

/** Where the outcome of backup runs is kept, beside the settings. */
internal const val RECORD_FILE = "backup-record.properties"
