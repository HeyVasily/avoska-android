package app.avoska.ui.settings

import app.avoska.AppSettings
import app.avoska.R
import app.avoska.Setup
import app.avoska.backup.BackupDocument
import app.avoska.backup.BackupFile
import app.avoska.backup.BackupSecrets
import app.avoska.backup.BackupSettings
import app.avoska.backup.DeviceIdentity
import app.avoska.backup.IdentityStore
import app.avoska.backup.PasswordShare
import app.avoska.backup.PendingRestore
import app.avoska.backup.SettingsBackup
import app.avoska.engine.Connection
import app.avoska.engine.DemoData
import app.avoska.engine.DemoSyncEngine
import app.avoska.engine.EngineStatus
import app.avoska.engine.SelectionStore
import app.avoska.engine.SyncEngine
import app.avoska.engine.SyncKind
import app.avoska.engine.SyncStatus
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** Save backup… and Restore from backup… over the demo phone and real stores. */
@OptIn(ExperimentalCoroutinesApi::class)
class BackupFlowViewModelTest {
    @get:Rule val tmp = TemporaryFolder()

    private val password = "correct horse"

    /** A phone whose key pair "cert of <id>" has the ID <id>, with everything a backup touches. */
    private inner class Phone(
        scope: TestScope,
        id: String = DemoData.THIS_DEVICE_ID,
        io: CoroutineDispatcher = UnconfinedTestDispatcher(scope.testScheduler),
        status: ((EngineStatus) -> EngineStatus)? = null,
        startsSetup: Boolean = false,
    ) {
        val files: File = tmp.newFolder()
        val engine = DemoSyncEngine(scope.backgroundScope, autoAdvance = false)
        val settings = AppSettings(File(files, "settings.properties"))
        val pending = PendingRestore(File(files, "restore.json"))
        val selection = SelectionStore(File(files, "selection.json"))
        var asked = 0
        val model = BackupFlowViewModel(
            SettingsBackup(
                settings, if (status == null) engine else Showing(engine, status(engine.status.value)), selection, pending,
                identity = IdentityStore(File(files, "syncthing"), pending),
                identityId = { it.cert.removePrefix("cert of ").takeIf { _ -> it.key == "key" } },
                restorePending = { asked++ },
            ),
            startsSetup,
            io,
        )

        init {
            File(files, "syncthing").mkdirs()
            File(files, "syncthing/cert.pem").writeText("cert of $id")
            File(files, "syncthing/key.pem").writeText("key")
        }

        suspend fun save(password: String, withSecrets: Boolean): ByteArray {
            model.startSave()
            model.setWithSecrets(withSecrets)
            model.setPassword(password)
            model.confirmSave()
            assertEquals(if (password.isEmpty()) BackupPick.CREATE_PLAIN else BackupPick.CREATE_ENCRYPTED, model.picks.first())
            var saved: ByteArray? = null
            model.saveTo { saved = it; true }
            assertEquals(R.string.save_backup_done, model.messages.first())
            return checkNotNull(saved)
        }

        fun open(bytes: ByteArray, password: String): BackupDialog? {
            model.open { bytes }
            model.setPassword(password)
            model.confirmPassword()
            return model.dialog.value
        }

        val dialog get() = model.dialog.value
        val untouched get() = !pending.exists() && asked == 0
    }

    private class Showing(engine: SyncEngine, status: EngineStatus) : SyncEngine by engine {
        override val status = MutableStateFlow(status)
    }

    private fun test(body: suspend TestScope.() -> Unit) = runTest {
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        try {
            body()
        } finally {
            Dispatchers.resetMain()
        }
    }

    private fun decoded(bytes: ByteArray, password: String? = null) = (BackupFile.open(bytes, password) as BackupFile.Opened.Valid).file

    /** The file with another identity in it. */
    private fun ByteArray.withIdentity(identity: DeviceIdentity): ByteArray = decoded(this, password)
        .let { it.copy(secrets = checkNotNull(it.secrets).copy(identity = identity)) }.encode(password)!!

    @Test
    fun aPlainFileHoldsNoSecretsAndTheSwitchNeedsAPassword() = test {
        val phone = Phone(this)
        phone.engine.setFolderPassword(DemoData.FOLDER_ID, DemoData.HOME_PC_ID, "demo").await()
        val plain = phone.save("", withSecrets = false)
        assertNull(decoded(plain).secrets)
        assertFalse(plain.toString(Charsets.UTF_8).contains("cert of"))
        assertNull(decoded(phone.save("x", withSecrets = false), "x").secrets)

        phone.model.startSave()
        phone.model.setWithSecrets(true)
        for (short in listOf("", "1234567")) {
            phone.model.setPassword(short)
            assertFalse((phone.dialog as BackupDialog.Save).canSave)
            phone.model.confirmSave()
            assertFalse(phone.dialog!!.busy)
        }
        phone.model.setPassword("12345678")
        assertTrue((phone.dialog as BackupDialog.Save).canSave)
    }

    @Test
    fun theIdAndFolderPasswordsAreSavedAndNeedSyncthingOnlyForPasswords() = test {
        val phone = Phone(this)
        phone.engine.setOffline(true)
        phone.settings.setOfflineMode(true)
        val identity = DeviceIdentity("cert of ${DemoData.THIS_DEVICE_ID}", "key")
        assertEquals("the ID needs no session", identity, decoded(phone.save(password, withSecrets = true), password).secrets?.identity)

        phone.engine.setFolderPassword(DemoData.FOLDER_ID, DemoData.HOME_PC_ID, "demo").await()
        phone.model.startSave()
        phone.model.setWithSecrets(true)
        phone.model.setPassword(password)
        phone.model.confirmSave()
        assertEquals(R.string.save_backup_offline, (phone.dialog as BackupDialog.Save).error)
        phone.model.dismiss()

        phone.engine.setOffline(false)
        val secrets = checkNotNull(decoded(phone.save(password, withSecrets = true), password).secrets)
        assertEquals(DemoData.FOLDER_ID, secrets.passwordFolders.single().id)
        assertEquals(listOf(PasswordShare(DemoData.HOME_PC_ID, "demo")), secrets.passwordFolders.single().shares)
    }

    @Test
    fun anIdentityOtherThanTheOneInUseIsNotSaved() = test {
        val phone = Phone(this, id = DemoData.SCANNED_DEVICE_ID)
        phone.model.startSave()
        phone.model.setWithSecrets(true)
        phone.model.setPassword(password)
        phone.model.confirmSave()
        assertEquals(R.string.save_backup_starting, (phone.dialog as BackupDialog.Save).error)
    }

    @Test
    fun aBackupWithoutTheIdSaysWhatItWaitsFor() = test {
        val sync = SyncStatus(SyncKind.SYNC, 0, 10, 1, 1, paused = false, id = 1)
        fun error(pending: Boolean, status: (EngineStatus) -> EngineStatus): Int? {
            val phone = Phone(this, id = DemoData.SCANNED_DEVICE_ID, status = status)
            if (pending) {
                val document = BackupDocument(BackupSettings.of(phone.settings.preferences.value), emptyList(), emptyList())
                phone.pending.write(document, localApplied = true, secrets = BackupSecrets(DeviceIdentity("certificate", "key")))
            }
            phone.model.startSave()
            phone.model.setWithSecrets(true)
            phone.model.setPassword(password)
            phone.model.confirmSave()
            return (phone.dialog as BackupDialog.Save).error
        }
        val failed = Connection.Failed("test")
        assertEquals(R.string.save_backup_starting, error(pending = false) { it.copy(connection = Connection.Connecting) })
        assertEquals(R.string.save_backup_not_started, error(pending = false) { it.copy(connection = failed) })
        assertEquals("it runs", R.string.save_backup_failed, error(pending = false) { it.copy(connection = Connection.Online(1, 1)) })
        assertEquals("a sync holds the restored ID back", R.string.save_backup_restoring, error(pending = true) { it.copy(sync = sync) })
        assertEquals("the install is under way", R.string.save_backup_starting, error(pending = true) { it.copy(sync = null) })
        assertEquals("the install failed", R.string.save_backup_not_started, error(pending = true) { it.copy(sync = null, connection = failed) })
    }

    @Test
    fun cancelDropsAPasswordAtWorkButNotARestore() = test {
        val file = Phone(this).save(password, withSecrets = true).withIdentity(DeviceIdentity("cert of ${DemoData.SCANNED_DEVICE_ID}", "key"))
        val phone = Phone(this, io = StandardTestDispatcher(testScheduler))
        phone.model.startSave()
        phone.model.setPassword(password)
        phone.model.confirmSave()
        assertTrue(phone.dialog!!.busy)
        phone.model.dismiss()
        assertNull(phone.dialog)
        testScheduler.advanceUntilIdle()
        assertNull("no file is asked for", withTimeoutOrNull(1) { phone.model.picks.first() })
        assertNull(phone.dialog)

        phone.model.open { file }
        testScheduler.advanceUntilIdle()
        phone.model.setPassword(password)
        phone.model.confirmPassword()
        phone.model.dismiss()
        testScheduler.advanceUntilIdle()
        assertNull(phone.dialog)

        phone.model.open { file }
        testScheduler.advanceUntilIdle()
        phone.model.setPassword(password)
        phone.model.confirmPassword()
        testScheduler.advanceUntilIdle()
        phone.model.choose(true)
        phone.model.confirmRestore()
        phone.model.dismiss()
        assertTrue("a restore goes on to its end", phone.dialog!!.busy)
        testScheduler.advanceUntilIdle()
        assertEquals(R.string.restore_done, phone.model.messages.first())
    }

    @Test
    fun savingWarnsOfChangesNotSentYet() = test {
        val phone = Phone(this)
        phone.model.startSave()
        assertFalse((phone.dialog as BackupDialog.Save).unsentChanges)
        phone.model.dismiss()
        phone.engine.deleteEverywhere(DemoData.FOLDER_ID, "Series")
        phone.model.startSave()
        assertTrue((phone.dialog as BackupDialog.Save).unsentChanges)
    }

    @Test
    fun aWrongPasswordOrADamagedFileChangesNothing() = test {
        val phone = Phone(this)
        val file = Phone(this).save(password, withSecrets = true)
        assertTrue((phone.open(file, "wrong horse") as BackupDialog.Password).wrong)
        val damaged = file.copyOf().also { it[file.size / 2] = (it[file.size / 2] + 1).toByte() }
        assertTrue((phone.open(damaged, password) as BackupDialog.Password).wrong)
        phone.model.dismiss()
        assertNull(phone.dialog)
        for (bad in listOf(ByteArray(0), "{}".toByteArray(), file.copyOf(20))) {
            phone.model.open { bad }
            assertEquals(R.string.restore_invalid, phone.model.messages.first())
            assertNull(phone.dialog)
        }
        phone.model.open { null }
        assertEquals(R.string.restore_invalid, phone.model.messages.first())
        assertTrue(phone.untouched)
    }

    @Test
    fun theChosenIdDecidesWhetherTheIdentityIsRestored() = test {
        val previous = DeviceIdentity("cert of ${DemoData.SCANNED_DEVICE_ID}", "key")
        val file = Phone(this).save(password, withSecrets = true).withIdentity(previous)
        for (keep in listOf(true, false)) {
            val phone = Phone(this)
            phone.open(file, password)
            assertFalse("nothing is chosen for the user", (phone.dialog as BackupDialog.Restore).canRestore)
            assertTrue("the phone's computers know its own ID", (phone.dialog as BackupDialog.Restore).preview.replacesId)
            phone.model.confirmRestore()
            assertTrue(phone.untouched)

            phone.model.choose(keep)
            phone.model.confirmRestore()
            assertEquals(R.string.restore_done, phone.model.messages.first())
            assertNull(phone.dialog)
            assertEquals(1, phone.asked)
            val restore = checkNotNull(phone.pending.read())
            assertTrue(restore.localApplied)
            assertEquals(previous.takeIf { keep }, restore.secrets?.identity)
            // Its computers knew the phone by the ID it gives up.
            assertEquals(keep, phone.settings.preferences.value.restoreNotice)
        }
    }

    /** On Your computers the rows say what the restore notice says elsewhere. */
    @Test
    fun aRestoreOnYourComputersStartsTheSetupOfTheComputersItAdds() = test {
        val previous = DeviceIdentity("cert of ${DemoData.SCANNED_DEVICE_ID}", "key")
        val saved = Phone(this)
        val file = saved.save(password, withSecrets = true).withIdentity(previous)
        val computers = saved.engine.status.value.devices.map { it.id }.toSet()
        for (keep in listOf(true, false)) for (startsSetup in listOf(true, false)) {
            val phone = Phone(this, status = { it.copy(devices = emptyList(), folders = emptyList()) }, startsSetup = startsSetup)
            phone.open(file, password)
            phone.model.choose(keep)
            phone.model.confirmRestore()
            assertEquals(R.string.restore_done, phone.model.messages.first())
            val preferences = phone.settings.preferences.value
            assertEquals(Setup(computers, unseen = computers, keptId = keep).takeIf { startsSetup }, preferences.setup)
            assertEquals(!startsSetup && !keep, preferences.restoreNotice)
        }
    }

    /** Create a new ID on the first screen, Keep this phone's ID in Settings. */
    @Test
    fun anotherIdRestoresEverythingElseInTheFile() = test {
        val saved = Phone(this)
        saved.engine.setFolderPassword(DemoData.FOLDER_ID, DemoData.HOME_PC_ID, "demo").await()
        saved.settings.setPlayWithScreenOff(false)
        saved.selection.set(DemoData.FOLDER_ID, "Series", keep = true)
        val file = saved.save(password, withSecrets = true).withIdentity(DeviceIdentity("cert of ${DemoData.SCANNED_DEVICE_ID}", "key"))
        val content = decoded(file, password)
        val passwords = checkNotNull(content.secrets).passwordFolders
        assertEquals(listOf(PasswordShare(DemoData.HOME_PC_ID, "demo")), passwords.single().shares)

        for (firstScreen in listOf(true, false)) {
            val phone = Phone(this, status = { if (firstScreen) it.copy(devices = emptyList(), folders = emptyList()) else it })
            phone.open(file, password)
            assertEquals(!firstScreen, (phone.dialog as BackupDialog.Restore).preview.replacesId)
            phone.model.choose(false)
            phone.model.confirmRestore()
            assertEquals(R.string.restore_done, phone.model.messages.first())
            assertEquals(1, phone.asked)
            val restore = checkNotNull(phone.pending.read())
            assertEquals(content.document, restore.document)
            assertEquals("everything but the ID", BackupSecrets(null, passwords), restore.secrets)
            assertFalse(phone.settings.preferences.value.playWithScreenOff)
            // A folder the phone has keeps its own selection.
            assertEquals(if (firstScreen) mapOf("Series" to true) else emptyMap(), phone.selection.snapshot(DemoData.FOLDER_ID))
        }
    }

    @Test
    fun anIdThePhoneCannotTakeOverIsNotOffered() = test {
        val file = Phone(this).save(password, withSecrets = true)
        val others = mapOf(
            "its own" to DeviceIdentity("cert of ${DemoData.THIS_DEVICE_ID}", "key"),
            "a computer's" to DeviceIdentity("cert of ${DemoData.HOME_PC_ID}", "key"),
            "a damaged pair" to DeviceIdentity("cert of ${DemoData.SCANNED_DEVICE_ID}", "another key"),
        )
        for ((name, identity) in others) {
            val phone = Phone(this)
            phone.open(file.withIdentity(identity), password)
            val preview = (phone.dialog as BackupDialog.Restore).preview
            assertFalse(name, preview.asksId)
            assertEquals(name, name != "its own", preview.idRefused)
            phone.model.confirmRestore()
            assertNotNull(name, phone.pending.read())
            assertNull(name, phone.pending.read()?.secrets)
        }
    }

    @Test
    fun aFileOfAnEarlierVersionRestoresWithoutAQuestion() = test {
        for (name in listOf("export-v1.json", "export-v2.json")) {
            val phone = Phone(this)
            phone.model.open { checkNotNull(javaClass.getResource("/backup/$name")).readBytes() }
            assertFalse((phone.dialog as BackupDialog.Restore).preview.run { asksId || idRefused })
            phone.model.confirmRestore()
            assertEquals(R.string.restore_done, phone.model.messages.first())
            assertEquals(1, phone.asked)
        }
    }

    @Test
    fun aBackupWithoutAChosenFileIsForgotten() = test {
        val phone = Phone(this)
        phone.model.startSave()
        phone.model.confirmSave()
        phone.model.picks.first()
        phone.model.saveTo(null)
        // As after a process death: the picker returns to a flow that has no backup.
        phone.model.saveTo { throw AssertionError("an old backup was written") }
        assertEquals(R.string.save_backup_failed, phone.model.messages.first())
    }
}
