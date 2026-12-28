package app.avoska.ui.files

import app.avoska.R
import app.avoska.Sort
import app.avoska.SortOrder
import app.avoska.engine.CopyProgress
import app.avoska.engine.DemoData
import app.avoska.engine.DemoSyncEngine
import app.avoska.engine.EntryState
import app.avoska.engine.FileRef
import app.avoska.engine.MB
import app.avoska.engine.NetworkLevel
import app.avoska.engine.NetworkWait
import app.avoska.engine.PhoneChange
import app.avoska.engine.RunStage
import app.avoska.engine.SyncFailure
import app.avoska.engine.SyncKind
import app.avoska.engine.SyncStatus
import app.avoska.engine.TransferClass
import app.avoska.engine.TransferPause
import app.avoska.ui.Screen
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FilesModelTest {
    private val engine = DemoSyncEngine(CoroutineScope(Dispatchers.Unconfined), autoAdvance = false).apply {
        connectPendingDevices()
    }
    private fun rootRows() = runBlocking { engine.fileList(DemoData.FOLDER_ID, "").first().entries }.map { FileRow(it) }

    @Test
    fun sortKeepsFoldersFirst() {
        val rows = rootRows()
        assertEquals(
            listOf(
                "Courses", "Series", "Altai trip 2024.mp4", "Conference talk.mp4", "Drone footage raw.mov",
                "Family archive 1998.mkv", "Notes.pdf",
            ),
            sortRows(rows, Sort()).map { it.entry.name },
        )
        assertEquals(listOf("Series", "Courses", "Drone footage raw.mov"), sortRows(rows, Sort(SortOrder.SIZE)).take(3).map { it.entry.name })
        assertEquals("Conference talk.mp4", sortRows(rows, Sort(SortOrder.DATE))[2].entry.name)

        fun reversed(order: SortOrder) = sortRows(rows, Sort(order, reversed = true)).map { it.entry.name }
        assertEquals(
            listOf(
                "Series", "Courses", "Notes.pdf", "Family archive 1998.mkv", "Drone footage raw.mov",
                "Conference talk.mp4", "Altai trip 2024.mp4",
            ),
            reversed(SortOrder.NAME),
        )
        assertEquals(listOf("Courses", "Series", "Notes.pdf", "Conference talk.mp4"), reversed(SortOrder.SIZE).take(4))
        assertEquals(listOf("Altai trip 2024.mp4", "Drone footage raw.mov"), reversed(SortOrder.DATE).drop(2).take(2))
    }

    @Test
    fun menuOffersOnlyApplicableActions() {
        val rows = rootRows().associateBy { it.entry.name }
        assertEquals(
            listOf(MenuAction.OPEN, MenuAction.OPEN_WITH, MenuAction.SHARE, MenuAction.SAVE_TO_DOWNLOADS, MenuAction.DOWNLOAD_NOW, MenuAction.DETAILS),
            rows.getValue("Conference talk.mp4").menuActions,
        )
        assertEquals(listOf(MenuAction.DOWNLOAD_NOW, MenuAction.DETAILS), rows.getValue("Drone footage raw.mov").menuActions)
        assertEquals(listOf(MenuAction.OPEN, MenuAction.OPEN_WITH, MenuAction.SHARE, MenuAction.SAVE_TO_DOWNLOADS, MenuAction.DETAILS), rows.getValue("Notes.pdf").menuActions)
        // Changes from the phone: only for a file on the phone, in a folder that takes them, with no
        // unconfirmed change, and with a name an ignore line can hold.
        val notes = rows.getValue("Notes.pdf")
        val changes = listOf(MenuAction.RENAME, MenuAction.MOVE, MenuAction.DELETE)
        assertEquals(changes, notes.copy(changes = true).menuActions.filter { it in changes })
        assertEquals(emptyList<MenuAction>(), notes.copy(changes = true, pending = true).menuActions.filter { it in changes })
        assertEquals(emptyList<MenuAction>(), rows.getValue("Drone footage raw.mov").copy(changes = true).menuActions.filter { it in changes })
        // An outdated copy: the computers would refuse the change.
        assertEquals(emptyList<MenuAction>(), rows.getValue("Conference talk.mp4").copy(changes = true).menuActions.filter { it in changes })
        val spaced = notes.entry.copy(ref = notes.entry.ref.copy(path = "Notes.pdf "))
        assertEquals(emptyList<MenuAction>(), FileRow(spaced, changes = true).menuActions.filter { it in changes })
        // A folder whose every file is on the phone takes them too; one with a file only on a computer does not.
        assertEquals(changes, rows.getValue("Series").copy(changes = true).menuActions.filter { it in changes })
        assertFalse("a folder is not shared", MenuAction.SHARE in rows.getValue("Series").menuActions)
        assertEquals(emptyList<MenuAction>(), rows.getValue("Courses").copy(changes = true).menuActions.filter { it in changes })
        val series = rows.getValue("Series")
        assertEquals(emptyList<MenuAction>(), series.copy(entry = series.entry.copy(namesSafe = false), changes = true).menuActions.filter { it in changes })

        engine.startSync()
        val downloading = rootRows().single { it.entry.name == "Family archive 1998.mkv" }
        assertEquals(listOf(MenuAction.DETAILS), downloading.menuActions)
    }

    @Test
    fun menuCanOpenAnEmptyCopyDuringAnUpdate() {
        val file = rootRows().single { it.entry.name == "Conference talk.mp4" }.entry
        val updating = file.copy(localBytes = 0, state = EntryState.Downloading(10, file.sizeBytes))
        assertEquals(listOf(MenuAction.OPEN, MenuAction.OPEN_WITH, MenuAction.SHARE, MenuAction.SAVE_TO_DOWNLOADS, MenuAction.DETAILS), FileRow(updating).menuActions)
    }

    @Test
    fun folderRowsShowFullSizeAndPartialSelection() {
        fun label(name: String) = sizeLabel(rootRows().single { it.entry.name == name }.entry)
        assertEquals(SizeLabel.Size(14_200 * MB), label("Series"))
        assertEquals(SizeLabel.Size(8_400 * MB), label("Courses"))
        // Files show their own size whether selected or not.
        assertEquals(SizeLabel.Size(12_800 * MB), label("Drone footage raw.mov"))

        engine.setKeep(FileRef(DemoData.FOLDER_ID, "Courses/Kotlin basics.mp4"), true)
        assertEquals(SizeLabel.Selected(2_900 * MB, 8_400 * MB), label("Courses"))

        // Fully selected but not downloaded yet: the selected size with "Waiting for sync".
        engine.setKeep(FileRef(DemoData.FOLDER_ID, "Courses"), true)
        assertEquals(SizeLabel.Size(8_400 * MB), label("Courses"))
        assertEquals(EntryState.Waiting(queued = false), rootRows().single { it.entry.name == "Courses" }.entry.state)
    }

    @Test
    fun onDeviceIsGroupedByParentFolderInTheChosenOrder() {
        val onDevice = runBlocking { engine.fileList(DemoData.FOLDER_ID, "").first().onDevice }.map { FileRow(it, onDeviceTab = true) }
        val byName = groupOnDevice(sortRows(onDevice, Sort()), Sort())
        assertEquals(listOf("", "Series"), byName.map { it.path })
        assertEquals(listOf("Altai trip 2024.mp4", "Conference talk.mp4", "Notes.pdf"), byName[0].rows.map { it.entry.name })
        assertEquals(14_200 * MB, byName[1].localBytes)
        // Sizes: the season first, its largest episodes first; dates: the newest file's group first.
        val bySize = groupOnDevice(sortRows(onDevice, Sort(SortOrder.SIZE)), Sort(SortOrder.SIZE))
        assertEquals(listOf("Series", ""), bySize.map { it.path })
        assertEquals(1_900 * MB, bySize[0].rows.first().entry.sizeBytes)
        assertEquals(listOf("", "Series"), groupOnDevice(sortRows(onDevice, Sort(SortOrder.DATE)), Sort(SortOrder.DATE)).map { it.path })

        fun reversed(order: SortOrder) = Sort(order, reversed = true).let { groupOnDevice(sortRows(onDevice, it), it) }
        assertEquals(listOf("Series", ""), reversed(SortOrder.NAME).map { it.path })
        assertEquals(listOf("", "Series"), reversed(SortOrder.SIZE).map { it.path })
        assertEquals(
            "equal sizes stay A to Z",
            listOf("07", "02", "05", "01", "04", "06", "03", "08").map { "Episode $it.mkv" },
            reversed(SortOrder.SIZE)[1].rows.map { it.entry.name },
        )
        assertEquals(listOf("Series", ""), reversed(SortOrder.DATE).map { it.path })

        assertEquals("Movies", groupTitle("", "Movies"))
        assertEquals("Series / Season 1", groupTitle("Series/Season 1", "Movies"))
    }

    @Test
    fun barExplainsWhySyncAndResumeAreBlocked() {
        val idle = syncBar(engine.status.value) as SyncBar.Idle
        assertEquals(Triple(null, BarAction.DOWNLOAD_NOW, null), Triple(idle.block, idle.action, idle.confirm))
        // No network: nothing to ask for, the bar says why.
        val wifiOnly = engine.status.value.copy(networkWaits = mapOf(TransferClass.CHANGES to NetworkWait.WIFI))
        val blocked = syncBar(wifiOnly) as SyncBar.Idle
        assertEquals(SyncBlock.NETWORK_NOT_ALLOWED, blocked.block)
        // On mobile data Download now asks once for what waits, then runs on this network.
        val mobile = wifiOnly.copy(network = NetworkLevel.WIFI_MOBILE, waitingBytes = 3_500 * MB)
        val asks = syncBar(mobile) as SyncBar.Idle
        assertEquals(null, asks.block)
        assertEquals(OnceConfirm(OnceTarget.Sync, setOf(TransferClass.CHANGES), 3_500 * MB, 0, NetworkLevel.WIFI_MOBILE), asks.confirm)
        // Large files waiting do not block a Sync: the changes go, and the bar says what waits.
        val largeWait = engine.status.value.copy(
            networkWaits = mapOf(TransferClass.LARGE to NetworkWait.WIFI), network = NetworkLevel.WIFI_MOBILE, waitingBytes = 2_000 * MB,
        )
        with(syncBar(largeWait) as SyncBar.Idle) {
            assertEquals(null, block)
            assertEquals(NetworkWait.WIFI, this.largeWait)
            assertEquals(setOf(TransferClass.LARGE), confirm?.classes)
        }
        // Without work there is no button, and so no bar; changes alone are sent, a failure tried again.
        val none = engine.status.value.copy(pendingBytes = 0, hasPendingFiles = false)
        assertEquals(null, (syncBar(none) as SyncBar.Idle).action)
        assertEquals(BarAction.SEND_NOW, (syncBar(none.copy(queuedChanges = 2)) as SyncBar.Idle).action)
        // A large file from the phone alone: Send now asks to send it once, and the bar says why it waits.
        val largeSend = none.copy(
            networkWaits = mapOf(TransferClass.LARGE to NetworkWait.WIFI), network = NetworkLevel.WIFI_MOBILE,
            queuedChanges = 1, waitingChanges = 1, waitingSendBytes = 50 * MB,
        )
        with(syncBar(largeSend) as SyncBar.Idle) {
            assertEquals(BarAction.SEND_NOW, action)
            assertEquals(OnceConfirm(OnceTarget.Sync, setOf(TransferClass.LARGE), 0, 1, NetworkLevel.WIFI_MOBILE, 50 * MB), confirm)
            assertEquals(NetworkWait.WIFI, this.largeWait)
            assertEquals(R.string.once_send_size_mobile to listOf(50 * MB), onceTitle(confirm!!))
        }
        // Files to download and a file from the phone: the question names both sizes.
        val both = OnceConfirm(OnceTarget.Sync, TransferClass.entries.toSet(), 3 * MB, 1, NetworkLevel.WIFI_MOBILE, 50 * MB)
        assertEquals(R.string.once_both_mobile to listOf(3 * MB, 50 * MB), onceTitle(both))
        assertEquals(R.string.once_download_roaming to listOf(3 * MB), onceTitle(both.copy(network = NetworkLevel.EVERYWHERE, sendBytes = 0)))
        assertEquals(BarAction.TRY_AGAIN, (syncBar(engine.status.value.copy(failure = SyncFailure.OTHER)) as SyncBar.Idle).action)

        engine.startSync()
        engine.setOffline(true)
        val paused = syncBar(engine.status.value) as SyncBar.Running
        assertTrue(paused.paused)
        assertEquals(SyncBlock.OFFLINE_MODE, paused.resumeBlock)

        // A single-file download ignores the network levels.
        engine.stopSync()
        engine.setOffline(false)
        engine.connectPendingDevices()
        engine.downloadNow(FileRef(DemoData.FOLDER_ID, "Drone footage raw.mov"))
        engine.pauseSync()
        val single = syncBar(wifiOnly.copy(sync = engine.status.value.sync)) as SyncBar.Running
        assertEquals(null, single.resumeBlock)
    }

    @Test
    fun syncIsAvailableWhileWorkManagerWaitsToStartOrRetry() {
        engine.startSync()
        val status = engine.status.value
        val update = requireNotNull(status.sync).copy(kind = SyncKind.UPDATE)
        val starting = syncBar(status.copy(sync = update.copy(starting = true))) as SyncBar.Idle
        assertEquals(null, starting.block)

        val paused = update.copy(paused = true, pauseReason = TransferPause.NETWORK)
        val recovered = syncBar(status.copy(sync = paused)) as SyncBar.Idle
        assertEquals(null, recovered.block)
        val waits = mapOf(TransferClass.CHANGES to NetworkWait.NOT_ROAMING)
        val blocked = syncBar(status.copy(sync = paused, networkWaits = waits)) as SyncBar.Running
        assertEquals(SyncBlock.NETWORK_NOT_ALLOWED, blocked.resumeBlock)
    }

    @Test
    fun barNamesTheSendingOfChangesAndCountsNoFilesBeforeThePlan() {
        engine.startSync()
        val sync = requireNotNull(engine.status.value.sync)
        val nothingPlanned = sync.copy(doneBytes = 0, totalBytes = 0, fileNumber = 0, fileCount = 0)
        fun stage(run: SyncStatus) = (syncBar(engine.status.value.copy(sync = run)) as SyncBar.Running).stage

        val sending = syncBar(engine.status.value.copy(sync = nothingPlanned.copy(changesLeft = 2))) as SyncBar.Running
        assertEquals(RunStage.SENDING_CHANGES, sending.stage)
        assertEquals(2, sending.changesLeft)
        assertEquals(RunStage.PREPARING, stage(nothingPlanned))
        assertEquals(RunStage.STARTING, stage(nothingPlanned.copy(starting = true)))
        assertEquals(RunStage.DOWNLOADING, stage(sync))
    }

    @Test
    fun foldedChangesCountEachState() {
        fun row(state: PhoneChange.State = PhoneChange.State.QUEUED, copy: CopyProgress? = null) =
            PendingChangeRow(PhoneChange("id", DemoData.FOLDER_ID, PhoneChange.Kind.DELETE, from = "a", state = state), copy)
        val waiting = row()
        val sent = row(PhoneChange.State.CONFIRMED)
        val copying = row(PhoneChange.State.COPYING, CopyProgress(1, 2))
        val failed = row(copy = CopyProgress(1, 2, failed = true))

        assertEquals(ChangesSummary(sent = 1, waiting = 1), changesSummary(listOf(waiting, sent)))
        assertEquals(ChangesSummary(failedCopies = 1, copying = 1, waiting = 1), changesSummary(listOf(failed, copying, waiting)))
        assertEquals(3, changesSummary(listOf(failed, copying, waiting)).count)
    }

    @Test
    fun aChangeThatWasNotSentComesFirstAndTheBarOffersToTryAgain() {
        fun change(id: String, state: PhoneChange.State, failures: Int) =
            PhoneChange(id, DemoData.FOLDER_ID, PhoneChange.Kind.DELETE, from = id, state = state, failures = failures)
        val rows = pendingChangeRows(
            listOf(change("waits", PhoneChange.State.QUEUED, 0), change("sent", PhoneChange.State.CONFIRMED, 1), change("failed", PhoneChange.State.QUEUED, 1)),
            emptyMap(),
        )
        assertEquals(listOf("failed", "waits", "sent"), rows.map { it.change.id })
        assertEquals(ChangesSummary(sent = 1, waiting = 1, notSent = 1), changesSummary(rows))
        assertEquals(BarAction.TRY_AGAIN, barAction(engine.status.value.copy(queuedChanges = 2, failedChanges = 1)))
    }
}
