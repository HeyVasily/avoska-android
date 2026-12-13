package app.avoska.ui

import app.avoska.engine.DemoSyncEngine
import app.avoska.engine.Device
import app.avoska.engine.FolderOffer
import app.avoska.engine.ListSource
import app.avoska.engine.SharedFolder
import kotlinx.coroutines.CoroutineScope
import kotlin.coroutines.EmptyCoroutineContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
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
        assertEquals(listOf(Screen.Computers), startStack(noFolders.copy(devices = listOf(Device("peer", null, false)))))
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
        assertEquals(listOf(Screen.Computers, Screen.Settings), reconcileStack(stack, noFolders.copy(devices = listOf(Device("peer", null, false)))))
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
        val pcOnline = pc.copy(connected = true)
        val rows = listOf(
            Row("nothing configured", emptyList(), nothing, listOf(firstRun)),
            Row("nothing configured, My device ID open", listOf(firstRun, Screen.DeviceId), nothing, listOf(firstRun, Screen.DeviceId)),
            Row("nothing configured, Settings open", listOf(firstRun, Screen.Settings), nothing, listOf(firstRun, Screen.Settings)),
            Row("computer configured", emptyList(), onePc, listOf(Screen.Computers)),
            Row("computer configured, cold start before Syncthing runs", emptyList(), onePc.copy(offersKnown = false), listOf(Screen.Computers)),
            Row("computer added on the form", listOf(firstRun, pcWait), onePc, listOf(Screen.Computers)),
            Row("restored on the form of an older version", listOf(firstRun), twoPcs, listOf(Screen.Computers)),
            Row("restored on My device ID above the form", listOf(firstRun, Screen.DeviceId), onePc, listOf(Screen.Computers)),
            Row("Add another computer open", listOf(Screen.Computers, firstRun, Screen.DeviceId), onePc, listOf(Screen.Computers, firstRun, Screen.DeviceId)),
            Row("Add another computer open, an offer arrives", listOf(Screen.Computers, firstRun), onePc.copy(offers = listOf(media)), listOf(pcWait)),
            Row("left the wait screen, then an offer arrives", listOf(firstRun), onePc.copy(devices = listOf(pcOnline), offers = listOf(media)), listOf(pcWait)),
            Row("offer arrives while Settings is open", listOf(Screen.Computers, Screen.Settings), onePc.copy(offers = listOf(media)), listOf(pcWait, Screen.Settings)),
            Row("offer gone without a folder", listOf(pcWait), onePc, listOf(Screen.Computers)),
            Row("restart with an offer pending", emptyList(), twoPcs.copy(offers = listOf(media)), listOf(pcWait)),
            Row("restart with one computer connected", emptyList(), twoPcs.copy(devices = listOf(laptop, pcOnline)), listOf(Screen.Computers)),
            Row("all computers offline, no offers", emptyList(), twoPcs, listOf(Screen.Computers)),
            Row("first computer offline, second online with an offer", emptyList(), twoPcs.copy(devices = listOf(laptop, pcOnline), offers = listOf(media)), listOf(pcWait)),
            Row("second computer offers while the list shows both", listOf(Screen.Computers), twoPcs.copy(offers = listOf(media)), listOf(pcWait)),
            Row("second computer offers while the first one's offer is shown", listOf(laptopWait), twoPcs.copy(offers = listOf(notes, media)), listOf(laptopWait)),
            Row("first computer's offer gone, the second one offers", listOf(laptopWait), twoPcs.copy(offers = listOf(media)), listOf(pcWait)),
            Row("two offers, the connected computer first", emptyList(), twoPcs.copy(devices = listOf(laptop, pcOnline), offers = listOf(notes, media)), listOf(pcWait)),
            Row("removed computer", listOf(pcWait), nothing, listOf(firstRun)),
            Row("removed computer from Settings", listOf(Screen.Computers, Screen.Settings), nothing, listOf(firstRun, Screen.Settings)),
            Row("removed computer, another one stays", listOf(pcWait), nothing.copy(devices = listOf(laptop)), listOf(Screen.Computers)),
            Row("removed computer with its offer password open", listOf(pcWait, secretPassword), nothing, listOf(firstRun)),
            Row("offer needing a password", listOf(pcWait, secretPassword), onePc.copy(offers = listOf(secret)), listOf(pcWait, secretPassword)),
            Row("offer needing a password, Syncthing restarting", listOf(pcWait, secretPassword), onePc.copy(offersKnown = false), listOf(pcWait, secretPassword)),
            Row("offer needing a password, offer gone", listOf(pcWait, secretPassword), onePc, listOf(Screen.Computers)),
            Row("offer needing a password, folder configured", listOf(pcWait, secretPassword), onePc.copy(folders = listOf(one)), listOf(files)),
            Row("folder shared by the computer directly", listOf(Screen.Computers), onePc.copy(folders = listOf(one)), listOf(files)),
            Row("folder shared directly while waiting on an offer", listOf(pcWait), onePc.copy(folders = listOf(one), offers = listOf(media)), listOf(files)),
            Row("folders shared directly", listOf(Screen.Computers), onePc.copy(folders = listOf(one, two)), listOf(Screen.Folders)),
            Row("folder shared directly while Settings is open", listOf(Screen.Computers, Screen.Settings), onePc.copy(folders = listOf(one)), listOf(files, Screen.Settings)),
            Row("folder shared directly while My device ID is open", listOf(firstRun, Screen.DeviceId), nothing.copy(folders = listOf(one)), listOf(files)),
            Row("discovery repair stays open", listOf(Screen.Computers, Screen.NetworkServers), onePc, listOf(Screen.Computers, Screen.NetworkServers)),
        )
        for (row in rows) {
            assertEquals(row.name, row.expected, reduceStack(row.stack, row.state))
            assertEquals("${row.name}, again", row.expected, reduceStack(row.expected, row.state))
        }
    }

    @Test
    fun pairingScreensEndWhereSettingsOpens() {
        assertEquals(listOf(pcWait, secretPassword), pairingScreens(listOf(pcWait, secretPassword, Screen.Settings, Screen.AddDevice)))
        assertEquals(listOf(Screen.Computers, firstRun), pairingScreens(listOf(Screen.Computers, firstRun, Screen.Settings)))
        assertEquals(listOf(firstRun, Screen.DeviceId), pairingScreens(listOf(firstRun, Screen.DeviceId)))
        assertEquals(emptyList<Screen>(), pairingScreens(listOf(files, Screen.Settings, firstRun, waiting)))
    }

    @Test
    fun theStateSummaryNamesEachComputersConnection() {
        val seen = java.time.Instant.parse("2026-12-13T08:30:00Z")
        val status = noFolders.copy(
            devices = listOf(pc.copy(connected = true), laptop.copy(lastSeen = seen)),
            pendingOffers = listOf(media),
            connection = app.avoska.engine.Connection.Online(1, 2),
            listSource = ListSource.LIVE,
        )
        assertEquals(
            "computers=2 [PCPCPCP connected, LAPTOPX offline last seen 2026-12-13T08:30:00Z], offers=1 [media from PCPCPCP], " +
                "folders=0, config=live, offers read, connection=online",
            UiLog.state(status),
        )
        val starting = status.copy(devices = listOf(pc), pendingOffers = emptyList(), connection = app.avoska.engine.Connection.Connecting)
        assertEquals(app.avoska.ui.pairing.PeerState.CONNECTING, app.avoska.ui.pairing.peerState(pc, starting.connection))
        assertTrue(UiLog.state(starting).startsWith("computers=1 [PCPCPCP connecting], offers=0 []"))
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
