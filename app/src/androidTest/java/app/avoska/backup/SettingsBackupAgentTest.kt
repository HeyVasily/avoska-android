package app.avoska.backup

import android.os.ParcelFileDescriptor
import android.provider.Settings
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.avoska.AppSettings
import app.avoska.engine.CachedStatus
import app.avoska.engine.Device
import app.avoska.engine.SharedFolder
import app.avoska.engine.StatusCache
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.Base64
import java.util.zip.GZIPInputStream

/**
 * The backup agent through Android's backup manager, on its local transport: an encrypted run
 * stores the document with the computers and without the phone's own ID, and the identity apart
 * from it; a run without encryption or after a reset removes the identity, and with the switch off nothing stays. Reading the transport's files takes
 * a root shell (`su 0`), which the CI emulators have. Runs in its own instrumentation, so no
 * engine of this process writes the stores meanwhile (dev/instrumented-tests.sh).
 */
@RunWith(AndroidJUnit4::class)
class SettingsBackupAgentTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
    private val files = context.filesDir
    private val stores = listOf("settings.properties", "status.json", "selection.json", BackupSource.RESTORE_FILE, RECORD_FILE, "syncthing/cert.pem", "syncthing/key.pem")
    private val saved = mutableMapOf<String, ByteArray?>()
    private var transport = ""
    private var enabled = false

    @Before
    fun useTheLocalTransport() {
        assertTrue("needs a root shell", shell("su 0 id").contains("uid=0"))
        stores.forEach { name -> saved[name] = File(files, name).takeIf { it.exists() }?.readBytes() }
        enabled = shell("bmgr enabled").contains("enabled") && !shell("bmgr enabled").contains("disabled")
        transport = shell("bmgr list transports").lines().firstOrNull { it.trim().startsWith("*") }
            ?.trim()?.removePrefix("*")?.trim().orEmpty()
        shell("bmgr enable true")
        assertTrue(shell("bmgr list transports").contains(LOCAL))
        shell("bmgr transport $LOCAL")
        shell("bmgr wipe $LOCAL ${context.packageName}")
    }

    @After
    fun restore() {
        shell("bmgr wipe $LOCAL ${context.packageName}")
        shell("settings delete secure backup_local_transport_parameters")
        if (transport.isNotEmpty()) shell("bmgr transport $transport")
        shell("bmgr enable $enabled")
        ResetRecord.set(context, false)
        saved.forEach { (name, bytes) -> File(files, name).let { if (bytes == null) it.delete() else it.writeBytes(bytes) } }
    }

    @Test
    fun onlyAnEncryptedBackupWithTheSwitchOnStoresTheDocument() {
        File(files, BackupSource.RESTORE_FILE).delete()
        File(files, RECORD_FILE).delete()
        File(files, "selection.json").delete()
        AppSettings(File(files, "settings.properties")).setBackupToGoogle(true)
        StatusCache(File(files, "status.json")).save(CachedStatus(
            thisDeviceId = OWN,
            devices = listOf(Device(LAPTOP, "Laptop", connected = false)),
            folders = listOf(SharedFolder("movies", "Movies", 1, deviceIds = listOf(LAPTOP))),
        ))
        File(files, "syncthing").mkdirs()
        File(files, "syncthing/cert.pem").writeText(CERTIFICATE)
        File(files, "syncthing/key.pem").writeText("test key")
        val record = BackupRecord(File(files, RECORD_FILE))

        encryption(false)
        backUpUntil("the agent saw no encryption") { record.read().unencrypted }
        assertNull("stored without encryption", document())
        assertNull("the identity was stored without encryption", identity())

        encryption(true)
        backUpUntil("the agent made an encrypted backup") { record.read().let { !it.unencrypted && it.lastMillis != null } }
        val document = checkNotNull(document()) { "nothing stored with encryption" }
        assertTrue(document.contains(LAPTOP))
        for (own in listOf(OWN, "test key", "CERTIFICATE")) assertFalse("the settings hold $own", document.contains(own))
        assertEquals(listOf(LAPTOP), BackupDocument.decode(document.toByteArray())?.computers?.map { it.id })

        val androidId = Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID)
        val entity = checkNotNull(identity()) { "no identity stored with encryption" }
        assertEquals(DeviceIdentity(CERTIFICATE, "test key"), IdentityEntity.decode(entity, androidId))

        encryption(false)
        backUpUntil("the agent saw no encryption again") { record.read().unencrypted }
        assertNull("the identity stayed without encryption", identity())
        encryption(true)
        backUpUntil("the agent made another encrypted backup") { !record.read().unencrypted }
        checkNotNull(identity()) { "the identity did not come back" }

        // Without an identity on the phone the stored one goes only after a reset: a reinstall whose
        // restore failed looks the same.
        val status = StatusCache(File(files, "status.json"))
        val kept = checkNotNull(status.load())
        fun backUpAChange(name: String) {
            status.save(kept.copy(devices = listOf(Device(LAPTOP, name, connected = false))))
            backUpUntil("the backup holds $name") { document()?.contains(name) == true }
        }
        File(files, "syncthing/cert.pem").delete()
        File(files, "syncthing/key.pem").delete()
        backUpAChange("Desk")
        checkNotNull(identity()) { "a phone that was not reset lost its stored identity" }
        ResetRecord.set(context, true)
        backUpAChange("Shelf")
        assertNull("the identity stayed after a reset", identity())

        // Once the new identity is in the backup the reset is over: clearing the storage keeps the copy.
        File(files, "syncthing/cert.pem").writeText(CERTIFICATE)
        File(files, "syncthing/key.pem").writeText("test key")
        backUpAChange("Table")
        checkNotNull(identity()) { "the new identity is not in the backup" }
        assertFalse("the reset is not over", ResetRecord.isSet(context))
        File(files, "syncthing/cert.pem").delete()
        File(files, "syncthing/key.pem").delete()
        backUpAChange("Lamp")
        checkNotNull(identity()) { "clearing the storage after a finished reset lost the identity" }

        AppSettings(File(files, "settings.properties")).setBackupToGoogle(false)
        backUpUntil("the agent ran with the switch off") { record.read().lastMillis == null }
        assertNull("the copy stayed with the switch off", document())
        assertNull("the identity stayed with the switch off", identity())
    }

    private fun encryption(on: Boolean) = shell("settings put secure backup_local_transport_parameters fake_encryption_flag=$on")

    /**
     * Runs backups until [done] holds: the transport reads its parameters asynchronously after a
     * change, so a run can still see the previous ones. Bounded; each run is checked.
     */
    private fun backUpUntil(what: String, done: () -> Boolean) {
        repeat(ATTEMPTS) {
            val output = shell("bmgr backupnow ${context.packageName}")
            assertTrue(output, output.contains("Success"))
            if (done()) return
        }
        throw AssertionError("$what: not after $ATTEMPTS backup runs")
    }

    /** The settings document the local transport holds for the app, or null. */
    private fun document(): String? =
        stored("settings")?.let { GZIPInputStream(it.inputStream()).use { input -> input.readBytes() }.toString(Charsets.UTF_8) }

    private fun identity(): ByteArray? = stored("identity")

    /** An entity in the local transport, which names its files by the Base64 of the key. */
    private fun stored(key: String): ByteArray? {
        val dir = "/data/data/com.android.localtransport/files/1/_delta/${context.packageName}"
        val name = Base64.getEncoder().encodeToString(key.toByteArray())
        val names = shell("su 0 ls $dir").lines().map { it.trim() }.filter { it.isNotEmpty() && !it.contains("No such file") }
        return if (name in names) bytes("su 0 cat $dir/$name") else null
    }

    private fun bytes(command: String): ByteArray =
        ParcelFileDescriptor.AutoCloseInputStream(automation.executeShellCommand(command)).use { it.readBytes() }

    private fun shell(command: String): String = bytes(command).toString(Charsets.UTF_8)

    private companion object {
        const val LOCAL = "com.android.localtransport/.LocalTransport"
        const val OWN = "RGQ5EWL-HQUESEI-3X5I7MW-4SAFQSZ-XD2UNGT-RJLECAK-DMO4UUH-FGQDGA2"

        /** A throwaway certificate with the ID [OWN]. */
        val CERTIFICATE = """
            -----BEGIN CERTIFICATE-----
            MIIBoDCCAVKgAwIBAgIJAKkscCKvftr1MAUGAytlcDBKMRIwEAYDVQQKEwlTeW5j
            dGhpbmcxIDAeBgNVBAsTF0F1dG9tYXRpY2FsbHkgR2VuZXJhdGVkMRIwEAYDVQQD
            EwlzeW5jdGhpbmcwHhcNMjYxMjIyMDAwMDAwWhcNNDYxMjE3MDAwMDAwWjBKMRIw
            EAYDVQQKEwlTeW5jdGhpbmcxIDAeBgNVBAsTF0F1dG9tYXRpY2FsbHkgR2VuZXJh
            dGVkMRIwEAYDVQQDEwlzeW5jdGhpbmcwKjAFBgMrZXADIQBy3KwPu3hUkxTQ8VZO
            e7/ZVPL+u+oXPVfP4K+aIIo01aNVMFMwDgYDVR0PAQH/BAQDAgWgMB0GA1UdJQQW
            MBQGCCsGAQUFBwMBBggrBgEFBQcDAjAMBgNVHRMBAf8EAjAAMBQGA1UdEQQNMAuC
            CXN5bmN0aGluZzAFBgMrZXADQQAFGOGrsZb0RTAFe86ESLhTChfCEhMawki69Y1G
            taUew/+VfxehOLYjZ1jUFbbwZptvbO8ik0gdTGC0qySKlBkP
            -----END CERTIFICATE-----
        """.trimIndent() + "\n"
        const val LAPTOP = "L3WA3RA-ZVKBTPX-P3SL4BG-7WU4PDT-A4WHDEF-3VP7HLR-OCEJPG5-4D5FBAC"
        const val ATTEMPTS = 10
    }
}
