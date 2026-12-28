package app.avoska.ui.settings

import androidx.lifecycle.viewModelScope
import app.avoska.AppSettings
import app.avoska.R
import app.avoska.engine.DemoData
import app.avoska.engine.DemoSyncEngine
import app.avoska.engine.FolderOffer
import app.avoska.engine.SyncEngine
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SettingsViewModelTest {
    @Test
    fun theRenameDialogStaysWithItsErrorUntilTheNameIsSaved() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val demo = DemoSyncEngine(backgroundScope, autoAdvance = false)
        val engine = object : SyncEngine by demo {
            var saves = false
            override suspend fun renameDevice(deviceId: String, name: String) = saves && demo.renameDevice(deviceId, name)
        }
        val model = SettingsViewModel(engine, AppSettings())
        fun name() = demo.status.value.devices.single { it.id == DemoData.HOME_PC_ID }.name
        val own = name()
        try {
            model.openItem(SettingsItem.Device(DemoData.HOME_PC_ID))
            model.rename("Attic")
            runCurrent()
            assertEquals("no dialog, no rename", ItemSheet(SettingsItem.Device(DemoData.HOME_PC_ID)), model.sheet.value)
            model.askRename()
            model.rename("Attic")
            runCurrent()
            assertEquals(true to R.string.rename_device_failed, model.sheet.value?.let { it.renaming to it.error })
            assertEquals(own, name())
            engine.saves = true
            model.rename("Attic")
            runCurrent()
            assertEquals(ItemSheet(SettingsItem.Device(DemoData.HOME_PC_ID)), model.sheet.value)
            assertEquals("Attic", name())
            model.askRename()
            model.rename("")
            runCurrent()
            assertEquals(own, name())
        } finally {
            model.viewModelScope.cancel()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun anIgnoredFolderComesBackAsAnOfferFromTheSheetOfItsComputer() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val demo = DemoSyncEngine(backgroundScope, autoAdvance = false)
        val offer = FolderOffer("videos", "Videos", DemoData.HOME_PC_ID)
        demo.ignoreFolder(offer)
        val engine = object : SyncEngine by demo {
            var saves = false
            override suspend fun stopIgnoringFolder(deviceId: String, folderId: String) = saves && demo.stopIgnoringFolder(deviceId, folderId)
        }
        val model = SettingsViewModel(engine, AppSettings())
        fun ignored() = demo.status.value.devices.single { it.id == DemoData.HOME_PC_ID }.ignoredFolders.map { it.label }
        try {
            model.openItem(SettingsItem.Device(DemoData.HOME_PC_ID))
            model.stopIgnoring("videos")
            runCurrent()
            assertEquals(R.string.stop_ignoring_failed, model.sheet.value?.error)
            assertEquals(listOf("Videos"), ignored())
            engine.saves = true
            model.stopIgnoring("videos")
            runCurrent()
            assertEquals(ItemSheet(SettingsItem.Device(DemoData.HOME_PC_ID)), model.sheet.value)
            assertEquals(emptyList<String>(), ignored())
            assertTrue(offer in demo.status.value.pendingOffers)
        } finally {
            model.viewModelScope.cancel()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun introducerSwitchRetriesTheRequestedValueAndKeepsTheSheetOpen() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val demo = DemoSyncEngine(backgroundScope, autoAdvance = false)
        val calls = mutableListOf<Pair<String, Boolean>>()
        val engine = object : SyncEngine by demo {
            override suspend fun setIntroducer(deviceId: String, enabled: Boolean): Boolean {
                calls += deviceId to enabled
                return calls.size > 1 && demo.setIntroducer(deviceId, enabled)
            }
        }
        val model = SettingsViewModel(engine, AppSettings())
        val peer = SettingsItem.Device(DemoData.HOME_PC_ID)
        try {
            model.openItem(peer)
            model.setIntroducer(true)
            runCurrent()
            assertEquals(true, model.sheet.value?.retryIntroducer)
            model.setIntroducer(checkNotNull(model.sheet.value?.retryIntroducer))
            runCurrent()
            assertEquals(listOf(peer.id to true, peer.id to true), calls)
            assertEquals(peer, model.sheet.value?.item)
            assertNull(model.sheet.value?.retryIntroducer)
            assertTrue(demo.status.value.devices.single { it.id == peer.id }.introducer)
        } finally {
            model.viewModelScope.cancel()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun failedFolderJournalWriteKeepsTheFolderAndExplainsThatNothingWasRemoved() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val demo = DemoSyncEngine(backgroundScope, autoAdvance = false)
        val engine = object : SyncEngine by demo {
            override fun removeFolder(folderId: String) = false
        }
        val model = SettingsViewModel(engine, AppSettings())
        try {
            val item = SettingsItem.Folder(DemoData.FOLDER_ID)
            model.openItem(item)
            model.askRemove()
            runCurrent()
            model.confirmRemove(model.sheet.value?.removalBytes)
            runCurrent()
            assertEquals(item, model.sheet.value!!.item)
            assertEquals(R.string.remove_folder_not_saved, model.sheet.value!!.error)
            assertTrue(engine.status.value.folders.any { it.id == item.id })
        } finally {
            model.viewModelScope.cancel()
            runCurrent()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun confirmationWithAChangedAmountMustBeConfirmedAgain() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val demo = DemoSyncEngine(backgroundScope, autoAdvance = false)
        val engine = object : SyncEngine by demo {
            var bytes = 0L
            var removals = 0
            override fun folderRemovalBytes(folderId: String) = flow { emit(bytes) }
            override fun removeFolder(folderId: String): Boolean {
                removals++
                return true
            }
        }
        val model = SettingsViewModel(engine, AppSettings())
        try {
            model.openItem(SettingsItem.Folder(DemoData.FOLDER_ID))
            runCurrent()
            model.askRemove()
            val displayed = model.sheet.value!!.removalBytes
            assertEquals(0L, displayed)
            engine.bytes = 1024L
            model.confirmRemove(displayed)
            runCurrent()
            assertEquals(0, engine.removals)
            assertTrue(model.sheet.value!!.confirming)
            assertEquals(1024L, model.sheet.value!!.removalBytes)

            model.confirmRemove(1024L)
            runCurrent()
            assertEquals(1, engine.removals)
            assertNull(model.sheet.value)
        } finally {
            model.viewModelScope.cancel()
            runCurrent()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun cancellingAPendingCheckKeepsTheLiveSizeWhenRemovalReopens() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val demo = DemoSyncEngine(backgroundScope, autoAdvance = false)
        val liveBytes = MutableStateFlow(0L)
        val cancelledSample = CompletableDeferred<Long>()
        val engine = object : SyncEngine by demo {
            var samples = 0
            var removals = 0
            override fun folderRemovalBytes(folderId: String) =
                if (samples++ == 1) flow { emit(cancelledSample.await()) } else liveBytes

            override fun removeFolder(folderId: String): Boolean {
                removals++
                return true
            }
        }
        val model = SettingsViewModel(engine, AppSettings())
        try {
            model.openItem(SettingsItem.Folder(DemoData.FOLDER_ID))
            runCurrent()
            model.askRemove()
            model.confirmRemove(0L)
            runCurrent()
            assertTrue(model.sheet.value!!.busy)
            assertEquals(2, engine.samples)

            val publishedBytes = 1_048_576L
            liveBytes.value = publishedBytes
            runCurrent()
            model.cancelRemove()
            assertFalse(model.sheet.value!!.busy)
            assertFalse(model.sheet.value!!.confirming)
            assertEquals(publishedBytes, model.sheet.value!!.removalBytes)

            model.askRemove()
            cancelledSample.complete(0L)
            runCurrent()
            assertEquals(0, engine.removals)
            assertTrue(model.sheet.value!!.confirming)
            assertEquals(publishedBytes, model.sheet.value!!.removalBytes)

            model.confirmRemove(publishedBytes)
            runCurrent()
            assertEquals(1, engine.removals)
            assertNull(model.sheet.value)
        } finally {
            model.viewModelScope.cancel()
            runCurrent()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun failedRemovalEmitsAMessageAndRequiresAnotherConfirmation() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val demo = DemoSyncEngine(backgroundScope, autoAdvance = false)
        val device = SettingsItem.Device(DemoData.HOME_PC_ID)
        val engine = object : SyncEngine by demo {
            var attempts = 0

            override suspend fun removeDevice(deviceId: String): Boolean {
                attempts++
                return attempts == 2
            }
        }
        val model = SettingsViewModel(engine, AppSettings())
        try {
            model.openItem(device)
            model.confirmRemove(model.sheet.value?.removalBytes)
            runCurrent()
            assertEquals(0, engine.attempts)
            model.askRemove()
            model.cancelRemove()
            assertFalse(model.sheet.value!!.confirming)
            model.askRemove()
            model.confirmRemove(model.sheet.value?.removalBytes)
            runCurrent()
            assertEquals(device, model.sheet.value!!.item)
            assertEquals(R.string.remove_device_failed, model.removalMessages.first())
            assertFalse(model.sheet.value!!.confirming)
            model.confirmRemove(model.sheet.value?.removalBytes)
            runCurrent()
            assertEquals(1, engine.attempts)
            model.askRemove()
            assertTrue(model.sheet.value!!.confirming)
            model.confirmRemove(model.sheet.value?.removalBytes)
            runCurrent()
            assertEquals(2, engine.attempts)
            assertNull(model.sheet.value)
        } finally {
            model.viewModelScope.cancel()
            runCurrent()
            Dispatchers.resetMain()
        }
    }
}
