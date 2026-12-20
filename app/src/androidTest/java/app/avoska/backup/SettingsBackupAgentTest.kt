package app.avoska.backup

import android.os.ParcelFileDescriptor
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
import java.util.zip.GZIPInputStream

/**
 * The backup agent through Android's backup manager, on its local transport: an encrypted run
 * stores the document with the computers and without the phone's own ID; a run without
 * encryption, or with the switch off, leaves nothing stored. Reading the transport's files takes
 * a root shell (`su 0`), which the CI emulators have. Runs in its own instrumentation, so no
 * engine of this process writes the stores meanwhile (dev/instrumented-tests.sh).
 */
@RunWith(AndroidJUnit4::class)
class SettingsBackupAgentTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
    private val files = context.filesDir
    private val stores = listOf("settings.properties", "status.json", "selection.json", BackupSource.RESTORE_FILE, RECORD_FILE)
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
        val record = BackupRecord(File(files, RECORD_FILE))

        encryption(false)
        backUpUntil("the agent saw no encryption") { record.read().unencrypted }
        assertNull("stored without encryption", stored())

        encryption(true)
        backUpUntil("the agent made an encrypted backup") { record.read().let { !it.unencrypted && it.lastMillis != null } }
        val document = checkNotNull(stored()) { "nothing stored with encryption" }
        assertTrue(document.contains(LAPTOP))
        assertFalse("the phone's own ID was backed up", document.contains(OWN))
        assertEquals(listOf(LAPTOP), BackupDocument.decode(document.toByteArray())?.computers?.map { it.id })

        AppSettings(File(files, "settings.properties")).setBackupToGoogle(false)
        backUpUntil("the agent ran with the switch off") { record.read().lastMillis == null }
        assertNull("the copy stayed with the switch off", stored())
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

    /** The document the local transport holds for the app, or null. */
    private fun stored(): String? {
        val dir = "/data/data/com.android.localtransport/files/1/_delta/${context.packageName}"
        val names = shell("su 0 ls $dir").lines().map { it.trim() }.filter { it.isNotEmpty() && !it.contains("No such file") }
        if (names.isEmpty()) return null
        val packed = bytes("su 0 cat $dir/${names.single()}")
        return GZIPInputStream(packed.inputStream()).use { it.readBytes() }.toString(Charsets.UTF_8)
    }

    private fun bytes(command: String): ByteArray =
        ParcelFileDescriptor.AutoCloseInputStream(automation.executeShellCommand(command)).use { it.readBytes() }

    private fun shell(command: String): String = bytes(command).toString(Charsets.UTF_8)

    private companion object {
        const val LOCAL = "com.android.localtransport/.LocalTransport"
        const val OWN = "2MRPVKT-ROAOMLB-MCSDFLB-IBUNWO2-FBKTC7L-CQYW6DB-7RGE6V5-GZIJUAD"
        const val LAPTOP = "L3WA3RA-ZVKBTPX-P3SL4BG-7WU4PDT-A4WHDEF-3VP7HLR-OCEJPG5-4D5FBAC"
        const val ATTEMPTS = 10
    }
}
