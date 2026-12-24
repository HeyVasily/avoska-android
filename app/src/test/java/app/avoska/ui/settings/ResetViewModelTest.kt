package app.avoska.ui.settings

import app.avoska.AppSettings
import app.avoska.R
import app.avoska.ResetOutcome
import app.avoska.backup.BackupRecord
import app.avoska.backup.SettingsBackup
import app.avoska.engine.DemoData
import app.avoska.engine.DemoSyncEngine
import app.avoska.engine.SyncEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** The two dialogs of Reset Avoska…. */
@OptIn(ExperimentalCoroutinesApi::class)
class ResetViewModelTest {
    @get:Rule val tmp = TemporaryFolder()

    private class Unreadable(engine: SyncEngine) : SyncEngine by engine {
        override val changeQueueReadable = MutableStateFlow(false)
    }

    private fun test(body: suspend TestScope.() -> Unit) = runTest {
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        try {
            body()
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun theFirstDialogSaysOnlyWhatApplies() = test {
        val settings = AppSettings(File(tmp.root, "settings.properties"))
        val record = BackupRecord(File(tmp.root, "record"))
        var secure = true
        val engine = DemoSyncEngine(backgroundScope, autoAdvance = false)
        fun explain(shown: SyncEngine = engine): ResetDialog? {
            val model = ResetViewModel(shown, SettingsBackup(settings, shown, record = record, deviceSecure = { secure }), { ResetOutcome.UNCHANGED })
            model.start()
            return model.dialog.value
        }
        val nothing = ResetDialog.Explain(unsent = 0, googleCopy = true, computers = true)
        assertEquals("no run since the install", nothing, explain())
        engine.deleteEverywhere(DemoData.FOLDER_ID, "Notes.pdf")
        assertEquals(nothing.copy(unsent = 1), explain())
        assertEquals(nothing.copy(unsent = null), explain(Unreadable(engine)))
        engine.status.value.devices.forEach { engine.removeDevice(it.id) }
        assertEquals(false, (explain() as ResetDialog.Explain).computers)

        fun copy() = (explain() as ResetDialog.Explain).googleCopy
        secure = false
        assertEquals("no screen lock", false, copy())
        secure = true
        record.record(BackupRecord.State(null, unencrypted = true))
        assertEquals("never encrypted", false, copy())
        settings.setBackupToGoogle(false)
        assertEquals("off", false, copy())
        // The copy of an earlier run stays until the next one.
        record.record(BackupRecord.State(1, unencrypted = false))
        assertEquals(true, copy())
    }

    @Test
    fun onlyTheSecondDialogResetsAndOnce() = test {
        val io = StandardTestDispatcher(testScheduler)
        val engine = DemoSyncEngine(backgroundScope, autoAdvance = false)
        var resets = 0
        var outcome = ResetOutcome.UNCHANGED
        val model = ResetViewModel(engine, SettingsBackup(AppSettings(), engine), { resets++; outcome }, io)
        model.confirm()
        model.proceed()
        assertNull(model.dialog.value)
        model.start()
        model.confirm()
        assertEquals(0, resets)
        model.proceed()
        assertEquals(ResetDialog.Confirm(), model.dialog.value)
        model.confirm()
        model.confirm()
        model.dismiss()
        assertEquals(ResetDialog.Confirm(busy = true), model.dialog.value)
        runCurrent()
        assertEquals(1, resets)
        assertEquals(ResetDialog.Confirm(error = R.string.reset_failed), model.dialog.value)
        outcome = ResetOutcome.AT_NEXT_START
        model.confirm()
        runCurrent()
        assertEquals(ResetDialog.Confirm(error = R.string.reset_at_next_start), model.dialog.value)
        model.dismiss()
        assertNull(model.dialog.value)
    }
}
