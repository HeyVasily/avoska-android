package app.avoska.ui

import app.avoska.engine.DemoSyncEngine
import app.avoska.engine.Device
import app.avoska.engine.FolderOffer
import app.avoska.engine.ListSource
import app.avoska.engine.SharedFolder
import kotlinx.coroutines.CoroutineScope
import kotlin.coroutines.EmptyCoroutineContext
import org.junit.Assert.assertEquals
import org.junit.Test

class StartStackTest {
    private val one = SharedFolder("one", "One", 0)
    private val two = SharedFolder("two", "Two", 0)
    private val files = Screen.Files(one.id)
    private val firstRun = Screen.AddDevice
    private val waiting = Screen.ConnectFolder("peer")
    private val noFolders = DemoSyncEngine(CoroutineScope(EmptyCoroutineContext), autoAdvance = false)
        .status.value.copy(folders = emptyList(), devices = emptyList())
    private val peer = Device("peer", null, false)
    private val single = noFolders.copy(folders = listOf(one), listSource = ListSource.LIVE, devices = listOf(peer))
    private val several = noFolders.copy(folders = listOf(one, two), devices = listOf(peer))

    @Test
    fun startsAtPairingFilesOrTheFolderList() {
        assertEquals(listOf(firstRun), startStack(noFolders))
        assertEquals(listOf(firstRun, waiting), startStack(noFolders.copy(devices = listOf(Device("peer", null, false)))))
        assertEquals(listOf(files), startStack(single))
        assertEquals(listOf(Screen.Folders), startStack(several))
    }

    @Test
    fun storageOpensOnDeviceDirectlyOrThroughTheFolderList() {
        val onDevice = files.copy(fromStorage = true)
        val stack = listOf(files, Screen.Settings, onDevice)
        assertEquals(null, storageScreen(noFolders))
        assertEquals(onDevice, storageScreen(single))
        assertEquals(Screen.StorageFolders, storageScreen(several))
        assertEquals(stack, reconcileStack(stack, single))
        for (screen in listOf(onDevice.copy(dir = "a\nb"), Screen.StorageFolders, Screen.DataUsed)) {
            assertEquals(screen, Screen.fromRoute(screen.route))
        }
    }

    @Test
    fun bringsTheFolderListUnderOpenFilesAndKeepsSettings() {
        val settings = listOf(files, files.copy(dir = "sub"), Screen.Settings)
        val stack = reconcileStack(settings, several)
        assertEquals(listOf(Screen.Folders) + settings, stack)
        assertEquals(stack, reconcileStack(stack, several))
        assertEquals(settings, reconcileStack(stack, single))
        val password = Screen.FolderPassword(one.id, "peer", forOffer = false)
        val other = Screen.Files(two.id)
        assertEquals(listOf(other, Screen.Settings), reconcileStack(stack + password, single.copy(folders = listOf(two))))
        assertEquals(listOf(firstRun, waiting), reconcileStack(stack, noFolders.copy(devices = listOf(Device("peer", null, false)))))
    }

    @Test
    fun restoredMoviesPasswordRouteKeepsItsPendingBooksEdit() {
        val movies = Screen.Files("movies")
        val password = Screen.fromRoute(Screen.FolderPassword(movies.folderId, "peer", forOffer = false).route)
        val books = SharedFolder("books", "Books", 1, listOf("peer"))
        val onlyBooks = single.copy(folders = listOf(books))
        val restored = reconcileStack(listOf(movies, password), onlyBooks) { screen ->
            "books".takeIf { screen.route == password.route }
        }
        assertEquals(listOf(Screen.Files("books"), password), restored)
    }

    @Test
    fun keepsAnExistingPairingStackWhenNoFoldersAreConfigured() {
        val password = Screen.FolderPassword(one.id, "peer", forOffer = true)
        val configured = noFolders.copy(devices = listOf(Device("peer", null, false), Device("other", null, false)))
        assertEquals(listOf(firstRun, waiting), startStack(configured))
        for (stack in listOf(listOf(firstRun), listOf(firstRun, Screen.DeviceId), listOf(firstRun, waiting, password))) {
            assertEquals(stack, reconcileStack(stack, configured))
        }
    }

    @Test
    fun configuredFoldersReplaceTheWaitButKeepTheOfferPasswordUntilItsResult() {
        val waitStack = listOf(firstRun, waiting)
        val password = Screen.FolderPassword(one.id, "peer", forOffer = true)
        assertEquals(listOf(files), reconcileStack(waitStack, single))
        assertEquals(listOf(Screen.Folders), reconcileStack(waitStack, several))
        assertEquals(waitStack + password, reconcileStack(waitStack + password, single))
        assertEquals(waitStack + password, reconcileStack(waitStack + password, several))
    }

    @Test
    fun restoredPasswordOfferKeepsItsOriginAndRecoveryPageUntilItCanReadConfig() {
        val password = Screen.FolderPassword(two.id, "peer", forOffer = true)
        val fromSettings = listOf(files, Screen.Settings, waiting, password)
        assertEquals(fromSettings, reconcileStack(fromSettings, noFolders.copy(listSource = ListSource.STARTING)))
        val repairing = listOf(firstRun, waiting, password, Screen.NetworkServers)
        assertEquals(repairing, reconcileStack(repairing, single))
    }

    @Test
    fun configuredFoldersBecomeTheHomeBeneathTheFormAndDeviceId() {
        for (stack in listOf(listOf(firstRun), listOf(firstRun, Screen.DeviceId))) {
            for ((status, home) in listOf(single to files, several to Screen.Folders)) {
                val reconciled = listOf(home) + stack
                assertEquals(reconciled, reconcileStack(stack, status))
                assertEquals(reconciled, reconcileStack(reconciled, status))
                assertEquals(listOf(firstRun), reconcileStack(reconciled, noFolders))
            }
        }
    }

    @Test
    fun settingsPairingStaysOpenAndItsKeysRoundTrip() {
        val stack = listOf(files, Screen.Settings, firstRun, waiting)
        assertEquals(stack, reconcileStack(stack, single))
        assertEquals("add-device", firstRun.route)
        assertEquals("connect-folder\npeer", waiting.route)
        for (screen in stack + Screen.Folders + files.copy(dir = "a\nb")) {
            assertEquals(screen, Screen.fromRoute(screen.route))
        }
        assertEquals(firstRun, Screen.fromRoute("add-device\ntrue"))
        assertEquals(waiting, Screen.fromRoute("connect-folder\npeer\nfalse"))
    }

    private val pc = Device("PCPCPCP-AAAAAAA", "PC", connected = false)
    private val laptop = Device("LAPTOPX-BBBBBBB", "Laptop", connected = false)
    private val pcWait = Screen.ConnectFolder(pc.id)
    private val pcOffer = FolderOffer("media", "Media", pc.id)
    private val pairing = noFolders.copy(listSource = ListSource.LIVE, devices = listOf(laptop, pc))

    @Test
    fun anOfferAfterLeavingTheWaitScreenBringsItBack() {
        val offered = pairing.copy(pendingOffers = listOf(pcOffer), offerRefresh = 1)
        for (stack in listOf(listOf(firstRun), listOf(firstRun, Screen.DeviceId))) {
            assertEquals(stack, reconcileStack(stack, offered))
            assertEquals(pc.id, returningWait(stack, pairing, offered))
        }
        // Only a change brings it back, so Back from the wait screen stays on the form.
        assertEquals(null, returningWait(listOf(firstRun), offered, offered.copy(offerRefresh = 2)))
        for (stack in listOf(listOf(firstRun, pcWait), listOf(firstRun, Screen.Settings), listOf(firstRun, Screen.NetworkServers))) {
            assertEquals(null, returningWait(stack, pairing, offered))
        }
        assertEquals(null, returningWait(listOf(firstRun), pairing, offered.copy(folders = listOf(one))))
    }

    @Test
    fun aComputerConnectingWhilePairingBringsItsWaitScreenBack() {
        val connected = pairing.copy(devices = listOf(laptop, pc.copy(connected = true)))
        assertEquals(pc.id, returningWait(listOf(firstRun), pairing, connected))
        assertEquals(null, returningWait(listOf(firstRun), connected, connected))
        // A computer added just now opens its wait screen through Add.
        val added = Device("ADDEDXX-CCCCCCC", null, connected = true)
        assertEquals(null, returningWait(listOf(firstRun), pairing, pairing.copy(devices = pairing.devices + added)))
    }

    @Test
    fun restartWithAPendingOfferOpensTheOfferingComputersWaitScreen() {
        assertEquals(listOf(firstRun, Screen.ConnectFolder(laptop.id)), startStack(pairing))
        assertEquals(listOf(firstRun, pcWait), startStack(pairing.copy(pendingOffers = listOf(pcOffer))))
        assertEquals(listOf(firstRun, pcWait), startStack(pairing.copy(devices = listOf(laptop, pc.copy(connected = true)))))
        val bothConnected = listOf(laptop.copy(connected = true), pc.copy(connected = true))
        assertEquals(listOf(firstRun, pcWait), startStack(pairing.copy(devices = bothConnected, pendingOffers = listOf(pcOffer))))
    }

    @Test
    fun twoComputersPreferTheOneWithAnOffer() {
        val laptopOffer = pcOffer.copy(folderId = "notes", deviceId = laptop.id)
        val both = pairing.copy(
            devices = listOf(laptop.copy(connected = true), pc.copy(connected = true)),
            pendingOffers = listOf(pcOffer),
        )
        assertEquals(pc.id, returningWait(listOf(firstRun), pairing, both))
        assertEquals(laptop.id, returningWait(listOf(firstRun), both, both.copy(pendingOffers = listOf(pcOffer, laptopOffer))))
        // The wait screen for one computer stays when another one offers.
        val laptopWait = listOf(firstRun, Screen.ConnectFolder(laptop.id))
        assertEquals(laptopWait, reconcileStack(laptopWait, both))
        assertEquals(null, returningWait(laptopWait, pairing, both))
    }

    @Test
    fun removingTheAwaitedComputerDropsItsWaitScreen() {
        val password = Screen.FolderPassword(pcOffer.folderId, pc.id, forOffer = true)
        val removed = pairing.copy(devices = listOf(laptop))
        assertEquals(listOf(firstRun), reconcileStack(listOf(firstRun, pcWait), removed))
        assertEquals(listOf(firstRun), reconcileStack(listOf(firstRun, pcWait, password), removed))
        assertEquals(listOf(firstRun, Screen.Settings), reconcileStack(listOf(firstRun, pcWait, Screen.Settings), removed))
        assertEquals(listOf(firstRun), reconcileStack(listOf(firstRun, Screen.DeviceId, pcWait), removed))
        assertEquals(
            listOf(firstRun, Screen.Settings),
            reconcileStack(listOf(firstRun, Screen.DeviceId, pcWait, Screen.Settings), removed),
        )
        assertEquals(listOf(firstRun, Screen.DeviceId), reconcileStack(listOf(firstRun, Screen.DeviceId), removed))
        assertEquals(listOf(firstRun, pcWait), reconcileStack(listOf(firstRun, pcWait), pairing))
        // Until the configuration is read, the wait screen stays.
        val starting = removed.copy(listSource = ListSource.STARTING)
        assertEquals(listOf(firstRun, pcWait), reconcileStack(listOf(firstRun, pcWait), starting))
        // The last computer removed outside pairing leaves the form.
        assertEquals(listOf(firstRun), reconcileStack(listOf(files, Screen.Settings), pairing.copy(devices = emptyList())))
    }

    @Test
    fun settingsOpenedWhilePairingStaysOpenAboveFilesOnceAFolderArrives() {
        val withFolder = pairing.copy(folders = listOf(one))
        assertEquals(listOf(firstRun, pcWait), pairingScreens(listOf(firstRun, pcWait, Screen.Settings, Screen.DeviceId)))
        assertEquals(emptyList<Screen>(), pairingScreens(listOf(files, Screen.Settings, firstRun)))
        for (stack in listOf(listOf(firstRun, Screen.Settings), listOf(firstRun, pcWait, Screen.Settings))) {
            assertEquals(stack, reconcileStack(stack, pairing))
            assertEquals(listOf(files, Screen.Settings), reconcileStack(stack, withFolder))
        }
        val deviceId = listOf(firstRun, Screen.DeviceId, Screen.Settings, Screen.NetworkServers)
        assertEquals(listOf(files, Screen.Settings, Screen.NetworkServers), reconcileStack(deviceId, withFolder))
        val fromSettings = listOf(firstRun, Screen.Settings, pcWait)
        assertEquals(listOf(files, Screen.Settings, pcWait), reconcileStack(fromSettings, withFolder))
    }

    @Test
    fun peerChangesNameComputersByShortIds() {
        val after = pairing.copy(devices = listOf(laptop, pc.copy(connected = true)), pendingOffers = listOf(pcOffer))
        assertEquals(
            listOf("computer PCPCPCP connected", "offer of media from PCPCPCP appeared"),
            peerChanges(pairing, after),
        )
        assertEquals(
            listOf("computer PCPCPCP removed", "computer PCPCPCP disconnected", "offer of media from PCPCPCP disappeared"),
            peerChanges(after, pairing.copy(devices = listOf(laptop))),
        )
        assertEquals("add-device > connect-folder(PCPCPCP) > settings", UiLog.stack(listOf(firstRun, pcWait, Screen.Settings)))
    }
}
