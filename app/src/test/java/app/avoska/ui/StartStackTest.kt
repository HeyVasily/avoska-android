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
        assertEquals(listOf(waiting), startStack(noFolders.copy(devices = listOf(Device("peer", null, false)))))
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
        // The last folder removed from Settings leaves Settings open above pairing.
        assertEquals(listOf(waiting, Screen.Settings), reconcileStack(stack, noFolders.copy(devices = listOf(Device("peer", null, false)))))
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
    fun restoredPasswordOfferOutsidePairingKeepsItsOriginUntilItCanReadConfig() {
        val password = Screen.FolderPassword(two.id, "peer", forOffer = true)
        val fromSettings = listOf(files, Screen.Settings, waiting, password)
        assertEquals(fromSettings, reconcileStack(fromSettings, noFolders.copy(listSource = ListSource.STARTING)))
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
    private val laptopWait = Screen.ConnectFolder(laptop.id)
    private val media = FolderOffer("media", "Media", pc.id)
    private val notes = FolderOffer("notes", "Notes", laptop.id)
    private val secret = FolderOffer("secret", "Secret", pc.id, remoteEncrypted = true)
    private val secretPassword = Screen.FolderPassword(secret.folderId, pc.id, forOffer = true)
    private val nothing = NavState(devices = emptyList(), offers = emptyList(), folders = emptyList())
    private val onePc = nothing.copy(devices = listOf(pc))
    private val twoPcs = nothing.copy(devices = listOf(laptop, pc))

    private data class Row(val name: String, val stack: List<Screen>, val state: NavState, val expected: List<Screen>)

    /** The reducer over a table of states: every row also holds when applied again to its result. */
    @Test
    fun firstRunNavigationFollowsTheState() {
        val rows = listOf(
            Row("nothing configured", emptyList(), nothing, listOf(firstRun)),
            Row("nothing configured, My device ID open", listOf(firstRun, Screen.DeviceId), nothing, listOf(firstRun, Screen.DeviceId)),
            Row("nothing configured, Settings open", listOf(firstRun, Screen.Settings), nothing, listOf(firstRun, Screen.Settings)),
            Row("computer configured", emptyList(), onePc, listOf(pcWait)),
            Row("computer added on the form", listOf(firstRun, pcWait), onePc, listOf(pcWait)),
            Row("left the wait screen, restored on the form", listOf(firstRun), onePc, listOf(pcWait)),
            Row("left the wait screen, restored on My device ID", listOf(firstRun, Screen.DeviceId), onePc, listOf(pcWait)),
            Row(
                "left the wait screen, then an offer arrives",
                listOf(firstRun),
                onePc.copy(devices = listOf(pc.copy(connected = true)), offers = listOf(media)),
                listOf(pcWait),
            ),
            Row("offer arrives while Settings is open", listOf(pcWait, Screen.Settings), onePc.copy(offers = listOf(media)), listOf(pcWait, Screen.Settings)),
            Row("restart with an offer pending", emptyList(), twoPcs.copy(offers = listOf(media)), listOf(pcWait)),
            Row("restart with one computer connected", emptyList(), twoPcs.copy(devices = listOf(laptop, pc.copy(connected = true))), listOf(pcWait)),
            Row("restart with no computer connected", emptyList(), twoPcs, listOf(laptopWait)),
            Row("two computers, the other one connects", listOf(laptopWait), twoPcs.copy(devices = listOf(laptop, pc.copy(connected = true))), listOf(laptopWait)),
            Row("two computers, the other one offers", listOf(laptopWait), twoPcs.copy(offers = listOf(media)), listOf(pcWait)),
            Row("two computers, both offer", listOf(laptopWait), twoPcs.copy(offers = listOf(media, notes)), listOf(laptopWait)),
            Row("removed computer", listOf(pcWait), nothing, listOf(firstRun)),
            Row("removed computer from Settings", listOf(pcWait, Screen.Settings), nothing, listOf(firstRun, Screen.Settings)),
            Row("removed computer, another one stays", listOf(pcWait), nothing.copy(devices = listOf(laptop)), listOf(laptopWait)),
            Row("removed computer with its offer password open", listOf(pcWait, secretPassword), nothing, listOf(firstRun)),
            Row("offer needing a password", listOf(pcWait, secretPassword), onePc.copy(offers = listOf(secret)), listOf(pcWait, secretPassword)),
            Row("offer needing a password, offers not read yet", listOf(pcWait, secretPassword), onePc.copy(offersKnown = false), listOf(pcWait, secretPassword)),
            Row("offer needing a password, offer gone", listOf(pcWait, secretPassword), onePc, listOf(pcWait)),
            Row("offer needing a password, folder configured", listOf(pcWait, secretPassword), onePc.copy(folders = listOf(one)), listOf(files)),
            Row("folder shared by the computer directly", listOf(pcWait), onePc.copy(folders = listOf(one)), listOf(files)),
            Row("folders shared directly", listOf(pcWait), onePc.copy(folders = listOf(one, two)), listOf(Screen.Folders)),
            Row("folder shared directly while Settings is open", listOf(pcWait, Screen.Settings), onePc.copy(folders = listOf(one)), listOf(files, Screen.Settings)),
            Row("folder shared directly while My device ID is open", listOf(firstRun, Screen.DeviceId), nothing.copy(folders = listOf(one)), listOf(files)),
            Row("discovery repair stays open", listOf(pcWait, Screen.NetworkServers), onePc, listOf(pcWait, Screen.NetworkServers)),
        )
        for (row in rows) {
            assertEquals(row.name, row.expected, reduceStack(row.stack, row.state))
            assertEquals("${row.name}, again", row.expected, reduceStack(row.expected, row.state))
        }
    }

    @Test
    fun pairingScreensEndWhereSettingsOpens() {
        assertEquals(listOf(pcWait, secretPassword), pairingScreens(listOf(pcWait, secretPassword, Screen.Settings, Screen.AddDevice)))
        assertEquals(listOf(firstRun, Screen.DeviceId), pairingScreens(listOf(firstRun, Screen.DeviceId)))
        assertEquals(emptyList<Screen>(), pairingScreens(listOf(files, Screen.Settings, firstRun, waiting)))
    }

    @Test
    fun peerChangesNameComputersByShortIds() {
        val before = noFolders.copy(devices = listOf(pc))
        val after = before.copy(devices = listOf(pc.copy(connected = true)), pendingOffers = listOf(media))
        assertEquals(listOf("computer PCPCPCP connected", "offer of media from PCPCPCP appeared"), peerChanges(before, after))
        assertEquals(
            listOf("computer PCPCPCP removed", "computer PCPCPCP disconnected", "offer of media from PCPCPCP disappeared"),
            peerChanges(after, before.copy(devices = emptyList())),
        )
        assertEquals("connect-folder(PCPCPCP) > settings", UiLog.stack(listOf(pcWait, Screen.Settings)))
    }
}
