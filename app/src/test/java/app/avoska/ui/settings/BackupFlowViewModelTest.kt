package app.avoska.ui.settings

import app.avoska.AppSettings
import app.avoska.R
import app.avoska.backup.BackupFile
import app.avoska.backup.DeviceIdentity
import app.avoska.backup.IdentityStore
import app.avoska.backup.PasswordShare
import app.avoska.backup.PendingRestore
import app.avoska.backup.SettingsBackup
import app.avoska.engine.DemoData
import app.avoska.engine.DemoSyncEngine
import app.avoska.engine.SelectionStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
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
    private inner class Phone(scope: TestScope, id: String = DemoData.THIS_DEVICE_ID) {
        val files: File = tmp.newFolder()
        val engine = DemoSyncEngine(scope.backgroundScope, autoAdvance = false)
        val settings = AppSettings(File(files, "settings.properties"))
        val pending = PendingRestore(File(files, "restore.json"))
        val selection = SelectionStore(File(files, "selection.json"))
        var asked = 0
        val model = BackupFlowViewModel(
            SettingsBackup(
                settings, engine, selection, pending,
                identity = IdentityStore(File(files, "syncthing"), pending),
                identityId = { it.cert.removePrefix("cert of ").takeIf { _ -> it.key == "key" } },
                restorePending = { asked++ },
            ),
            UnconfinedTestDispatcher(scope.testScheduler),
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
            assertFalse(name, (phone.dialog as BackupDialog.Restore).preview.asksId)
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
            assertFalse((phone.dialog as BackupDialog.Restore).preview.asksId)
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
