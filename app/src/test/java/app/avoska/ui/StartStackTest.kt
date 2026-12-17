package app.avoska.ui

import app.avoska.diagnostics.DiagnosticText.plain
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
    private val firstRun = Screen.AddDevice(firstRun = true)
    private val myId = Screen.DeviceId(firstRun = true)
    private val discovery = Screen.NetworkServers(firstRun = true)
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
        for (screen in listOf(onDevice.copy(dir = "a\nb"), Screen.StorageFolders, Screen.DataUsed, Screen.Search(), Screen.Search(onDevice = true))) {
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
        val live = noFolders.copy(devices = listOf(Device("peer", null, false)), listSource = ListSource.LIVE)
        assertEquals(listOf(Screen.Computers, Screen.Settings), reconcileStack(stack, live))
    }

    @Test
    fun restoredMoviesPasswordRouteKeepsItsPendingBooksEdit() {
        val movies = Screen.Files("movies")
        val password = Screen.fromRoute(Screen.FolderPassword(movies.folderId, "peer", forOffer = false).route)
        val books = SharedFolder("books", "Books", 1, listOf("peer"))
        val onlyBooks = single.copy(folders = listOf(books))
        val restored = reconcileStack(listOf(movies, password), onlyBooks, FormInputs(PasswordSelection(password as Screen.FolderPassword, "books")))
        assertEquals(listOf(Screen.Files("books"), password), restored)
        assertEquals(listOf(Screen.Files("books")), reconcileStack(listOf(movies, password), onlyBooks))
    }

    @Test
    fun restoredPasswordOfferFromSettingsStaysUntilTheConfigIsRead() {
        val password = Screen.FolderPassword(two.id, "peer", forOffer = true)
        val fromSettings = listOf(files, Screen.Settings, waiting, password)
        val starting = noFolders.copy(listSource = ListSource.STARTING)
        assertEquals(listOf(firstRun) + fromSettings, reconcileStack(fromSettings, starting))
        // The live configuration brings the folder back under Settings.
        assertEquals(fromSettings, reconcileStack(reconcileStack(fromSettings, starting), single))
    }

    @Test
    fun settingsPairingStaysOpenAndItsKeysRoundTrip() {
        val stack = listOf(files, Screen.Settings, Screen.AddDevice(), waiting)
        assertEquals(stack, reconcileStack(stack, single))
        assertEquals("add-device", Screen.AddDevice().route)
        assertEquals("connect-folder\npeer", waiting.route)
        for (screen in stack + Screen.Folders + files.copy(dir = "a\nb")) {
            assertEquals(screen, Screen.fromRoute(screen.route))
        }
        assertEquals("first-run\nadd-device", firstRun.route)
        val pairing = listOf(firstRun, myId, discovery, Screen.Computers, waiting.copy(firstRun = true),
            Screen.FolderPassword("a\nb", "peer", forOffer = true, firstRun = true))
        for (screen in pairing) assertEquals(screen, Screen.fromRoute(screen.route))
    }

    private val pc = Device("PCPCPCP-AAAAAAA", "PC", connected = false)
    private val laptop = Device("LAPTOPX-BBBBBBB", "Laptop", connected = false)
    private val pcWait = Screen.ConnectFolder(pc.id, firstRun = true)
    private val laptopWait = Screen.ConnectFolder(laptop.id, firstRun = true)
    private val media = FolderOffer("media", "Media", pc.id)
    private val notes = FolderOffer("notes", "Notes", laptop.id)
    private val secret = FolderOffer("secret", "Secret", pc.id, remoteEncrypted = true)
    private val secretPassword = Screen.FolderPassword(secret.folderId, pc.id, forOffer = true, firstRun = true)
    private val onDevice = Screen.Files("one", fromStorage = true)
    private val secretShare = SharedFolder(secret.folderId, "Secret", 1, listOf(pc.id))
    private val settingsSecret = Screen.FolderPassword(secret.folderId, pc.id, forOffer = true)
    private val notesSecret = FolderOffer("diary", "Diary", laptop.id, remoteEncrypted = true)
    private val notesSecretPassword = Screen.FolderPassword(notesSecret.folderId, laptop.id, forOffer = true, firstRun = true)
    private val nothing = NavState(devices = emptyList(), offers = emptyList(), folders = emptyList())
    private val onePc = nothing.copy(devices = listOf(pc))
    private val twoPcs = nothing.copy(devices = listOf(laptop, pc))

    private data class Row(
        val name: String,
        val stack: List<Screen>,
        val state: NavState,
        val expected: List<Screen>,
        val inputs: FormInputs = FormInputs(),
    )

    /** The reducer over a table of states: every row also holds when applied again to its result. */
    @Test
    fun firstRunNavigationFollowsTheState() {
        val pcOnline = pc.copy(connected = true)
        val rows = listOf(
            Row("nothing configured", emptyList(), nothing, listOf(firstRun)),
            Row("nothing configured, My device ID open", listOf(firstRun, myId), nothing, listOf(firstRun, myId)),
            Row("nothing configured, Settings open", listOf(firstRun, Screen.Settings), nothing, listOf(firstRun, Screen.Settings)),
            Row("computer configured", emptyList(), onePc, listOf(Screen.Computers)),
            Row("computer configured, cold start before Syncthing runs", emptyList(), onePc.copy(offersRead = false), listOf(Screen.Computers)),
            Row("computer added on the form", listOf(firstRun, pcWait), onePc, listOf(Screen.Computers)),
            Row("restored on the form of an older version", listOf(firstRun), twoPcs, listOf(Screen.Computers)),
            Row("restored on My device ID above the form", listOf(firstRun, myId), onePc, listOf(Screen.Computers, myId)),
            Row("Add another computer open", listOf(Screen.Computers, firstRun, myId), onePc, listOf(Screen.Computers, firstRun, myId)),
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
            Row("offer needing a password, Syncthing restarting", listOf(pcWait, secretPassword), onePc.copy(offersRead = false), listOf(pcWait, secretPassword)),
            Row("offer needing a password, offer gone", listOf(pcWait, secretPassword), onePc, listOf(Screen.Computers)),
            Row("offer needing a password, folder configured", listOf(pcWait, secretPassword), onePc.copy(folders = listOf(one)), listOf(files)),
            Row("folder shared by the computer directly", listOf(Screen.Computers), onePc.copy(folders = listOf(one)), listOf(files)),
            Row("folder shared directly while waiting on an offer", listOf(pcWait), onePc.copy(folders = listOf(one), offers = listOf(media)), listOf(files)),
            Row("folders shared directly", listOf(Screen.Computers), onePc.copy(folders = listOf(one, two)), listOf(Screen.Folders)),
            Row("folder shared directly while Settings is open", listOf(Screen.Computers, Screen.Settings), onePc.copy(folders = listOf(one)), listOf(files, Screen.Settings)),
            Row("folder shared directly while My device ID is open", listOf(firstRun, myId), nothing.copy(folders = listOf(one)), listOf(files)),
            Row("discovery repair stays open", listOf(Screen.Computers, discovery), onePc, listOf(Screen.Computers, discovery)),
            // Review round 1.
            Row("open password form, the offer turns to encrypted storage", listOf(pcWait, secretPassword),
                onePc.copy(offers = listOf(secret.copy(receiveEncrypted = true))), listOf(pcWait)),
            Row("open password form, the offer no longer needs a password", listOf(pcWait, secretPassword),
                onePc.copy(offers = listOf(secret.copy(remoteEncrypted = false))), listOf(pcWait)),
            Row("open password form, the computer is untrusted", listOf(pcWait, secretPassword),
                onePc.copy(devices = listOf(pc.copy(untrusted = true)), offers = listOf(secret.copy(remoteEncrypted = false))),
                listOf(pcWait, secretPassword)),
            Row("second computer's password offer opened while the first one's is shown", listOf(laptopWait, secretPassword),
                twoPcs.copy(offers = listOf(notesSecret, secret)), listOf(laptopWait, secretPassword)),
            Row("first computer's offer gone under the second one's password form", listOf(laptopWait, secretPassword),
                twoPcs.copy(offers = listOf(secret)), listOf(pcWait, secretPassword)),
            Row("first computer's password form, its offer gone, the second one offers", listOf(laptopWait, notesSecretPassword),
                twoPcs.copy(offers = listOf(secret)), listOf(pcWait)),
            Row("cold start, offers read while every computer is connecting", emptyList(),
                twoPcs.copy(offers = listOf(media)), listOf(pcWait)),
            Row("restored password form, cache lacks the computer, config loading", listOf(pcWait, secretPassword),
                nothing.copy(live = false, offersRead = false), listOf(pcWait, secretPassword)),
            Row("restored password form, config read with the computer and its offer", listOf(pcWait, secretPassword),
                onePc.copy(offers = listOf(secret)), listOf(pcWait, secretPassword)),
            Row("restored password form, config read without the computer", listOf(pcWait, secretPassword),
                nothing, listOf(firstRun)),
            Row("Add device from Settings above the first-run form", listOf(firstRun, Screen.Settings, Screen.AddDevice()),
                nothing, listOf(firstRun, Screen.Settings, Screen.AddDevice())),
            Row("computer added from Settings above the computers", listOf(Screen.Computers, Screen.Settings, Screen.AddDevice(), Screen.ConnectFolder(pc.id)),
                onePc, listOf(Screen.Computers, Screen.Settings, Screen.AddDevice(), Screen.ConnectFolder(pc.id))),
            Row("computer added from Settings offers a folder", listOf(Screen.Computers, Screen.Settings, Screen.AddDevice(), Screen.ConnectFolder(pc.id)),
                onePc.copy(offers = listOf(media)), listOf(pcWait, Screen.Settings, Screen.AddDevice(), Screen.ConnectFolder(pc.id))),
            Row("Settings open above a first-run password form", listOf(pcWait, secretPassword, Screen.Settings),
                onePc.copy(offers = listOf(secret)), listOf(pcWait, secretPassword, Screen.Settings)),
            Row("discovery repair stays open when an offer arrives", listOf(Screen.Computers, discovery),
                onePc.copy(offers = listOf(media)), listOf(pcWait, discovery)),
            Row("discovery repair stays open when the last computer is removed", listOf(pcWait, discovery),
                nothing, listOf(firstRun, discovery)),
            Row("discovery repair stays open when a folder is shared", listOf(Screen.Computers, discovery),
                onePc.copy(folders = listOf(one)), listOf(files, discovery)),
            Row("last folder removed with its storage open from Settings", listOf(files, Screen.Settings, files.copy(fromStorage = true)),
                onePc, listOf(Screen.Computers, Screen.Settings)),
            Row("last folder removed with the storage list open from Settings",
                listOf(Screen.Folders, Screen.Settings, Screen.StorageFolders, files.copy(fromStorage = true)),
                onePc, listOf(Screen.Computers, Screen.Settings)),
            Row("last folder removed under an offer password from Files, offer gone",
                listOf(files, Screen.FolderPassword(secret.folderId, pc.id, forOffer = true)), onePc, listOf(Screen.Computers)),
            Row("last folder removed under an offer password from Files, offer pending",
                listOf(files, Screen.FolderPassword(secret.folderId, pc.id, forOffer = true)), onePc.copy(offers = listOf(secret)),
                listOf(pcWait, Screen.FolderPassword(secret.folderId, pc.id, forOffer = true))),
            Row("Settings password form of a computer that shares no folder any more",
                listOf(files, Screen.Settings, Screen.FolderPassword("", pc.id, forOffer = false)),
                onePc.copy(folders = listOf(one.copy(deviceIds = listOf(laptop.id)))), listOf(files, Screen.Settings)),
            Row("Settings password form of a removed computer",
                listOf(files, Screen.Settings, Screen.FolderPassword("", pc.id, forOffer = false)),
                nothing.copy(devices = listOf(laptop), folders = listOf(one.copy(deviceIds = listOf(laptop.id)))), listOf(files, Screen.Settings)),
            Row("Settings password form of a computer sharing a folder",
                listOf(files, Screen.Settings, Screen.FolderPassword("", pc.id, forOffer = false)),
                onePc.copy(folders = listOf(one.copy(deviceIds = listOf(pc.id)))),
                listOf(files, Screen.Settings, Screen.FolderPassword("", pc.id, forOffer = false))),
            // Review round 2.
            Row("untouched offer form, the folder is shared plainly and the offer goes away",
                listOf(files, settingsSecret), onePc.copy(folders = listOf(one, secretShare)), listOf(Screen.Folders, files)),
            Row("submitted offer form, its folder is configured by its accept",
                listOf(files, settingsSecret), onePc.copy(folders = listOf(one, secretShare)), listOf(Screen.Folders, files, settingsSecret),
                FormInputs(submitted = setOf(settingsSecret))),
            Row("submitted offer form, the offer is gone and no folder came of it",
                listOf(files, settingsSecret), onePc.copy(folders = listOf(one)), listOf(files),
                FormInputs(submitted = setOf(settingsSecret))),
            Row("restored storage screen, the startup cache lacks the folder", listOf(files, Screen.Settings, onDevice),
                nothing.copy(devices = listOf(pc), live = false, offersRead = false), listOf(Screen.Computers, files, Screen.Settings, onDevice)),
            Row("restored storage screen, the live configuration has the folder", listOf(Screen.Computers, files, Screen.Settings, onDevice),
                onePc.copy(folders = listOf(one)), listOf(files, Screen.Settings, onDevice)),
            Row("restored storage screen, the live configuration removed the folder", listOf(Screen.Computers, files, Screen.Settings, onDevice),
                onePc, listOf(Screen.Computers, Screen.Settings)),
            Row("files of a folder removed offline", listOf(files, Screen.Settings, onDevice),
                nothing.copy(devices = listOf(pc), live = false, offersRead = false, removing = setOf("one")),
                listOf(Screen.Computers, Screen.Settings)),
            Row("storage list when its last folder is removed offline", listOf(files, Screen.Settings, Screen.StorageFolders, onDevice),
                nothing.copy(devices = listOf(pc), live = false, offersRead = false, removing = setOf("one")),
                listOf(Screen.Computers, Screen.Settings)),
            Row("restored storage list, the startup cache lacks the folders",
                listOf(Screen.Folders, Screen.Settings, Screen.StorageFolders, onDevice),
                nothing.copy(devices = listOf(pc), live = false, offersRead = false),
                listOf(Screen.Computers, Screen.Settings, Screen.StorageFolders, onDevice)),
            Row("search of every folder when the last folder is removed", listOf(Screen.Folders, Screen.Search()),
                onePc, listOf(Screen.Computers)),
            Row("a subfolder of another folder, opened from a search, when the first folder is removed",
                listOf(Screen.Folders, Screen.Files("two"), Screen.Files("one", "Travel")), onePc.copy(folders = listOf(one)),
                listOf(files, Screen.Files("one", "Travel"))),
            Row("search of every folder above a single folder's files", listOf(Screen.Folders, Screen.Search()),
                onePc.copy(folders = listOf(one)), listOf(files, Screen.Search())),
            Row("restored storage list, the live configuration has the folders",
                listOf(Screen.Computers, Screen.Settings, Screen.StorageFolders, onDevice), onePc.copy(folders = listOf(one, two)),
                listOf(Screen.Folders, Screen.Settings, Screen.StorageFolders, onDevice)),
        )
        for (row in rows) {
            assertEquals(row.name, row.expected, reduceStack(row.stack, row.state, row.inputs))
            assertEquals("${row.name}, again", row.expected, reduceStack(row.expected, row.state, row.inputs))
        }
    }

    @Test
    fun aComputerAddedOnAScreenOpensItsWaitThereOncePublished() {
        val origin = Screen.AddDevice()
        val stack = listOf(files, Screen.Settings, origin)
        val added = listOf(PendingWait(pc.id, origin.route))
        val waiting = null to added
        // The add's own config read failed: the computer is not published yet.
        assertEquals(waiting, nextWait(added, stack, emptyList()))
        assertEquals(added.single() to emptyList<PendingWait>(), nextWait(added, stack, listOf(pc)))
        // My device ID opened above the form: the wait screen opens when the form is back on top.
        assertEquals(waiting, nextWait(added, stack + Screen.DeviceId(), listOf(pc)))
        // The form was left with Back: nothing opens.
        assertEquals(null to emptyList<PendingWait>(), nextWait(added, listOf(files, Screen.Settings), listOf(pc)))
    }

    @Test
    fun aSecondAddKeepsTheFirstOnesConfirmation() {
        val settings = listOf(files, Screen.Settings)
        val first = PendingWait(pc.id, Screen.Settings.route)
        val second = PendingWait(laptop.id, Screen.AddDevice().route)
        val both = listOf(first, second)
        assertEquals(null to both, nextWait(both, settings + Screen.AddDevice(), emptyList()))
        assertEquals(second to listOf(first), nextWait(both, settings + Screen.AddDevice(), listOf(pc, laptop)))
        // Done on the second confirmation returns to Settings.
        assertEquals(first to emptyList<PendingWait>(), nextWait(listOf(first), settings, listOf(pc, laptop)))
        // Two requests accepted on the same screen open one after the other.
        val same = listOf(first, second.copy(origin = first.origin))
        assertEquals(first to same.drop(1), nextWait(same, settings, listOf(pc, laptop)))
    }

    @Test
    fun aFolderAcceptedAgainAfterARemovalKeepsItsRestoredStorageScreen() {
        val stack = listOf(files, Screen.Settings, onDevice)
        val starting = noFolders.copy(
            devices = listOf(pc), listSource = ListSource.STARTING, offersRead = false, removedFolders = setOf("one"),
        )
        assertEquals(listOf(Screen.Computers) + stack, reconcileStack(stack, starting))
        assertEquals(listOf(Screen.Computers, Screen.Settings), reconcileStack(stack, starting.copy(removingFolders = setOf("one"))))
    }

    @Test
    fun offerReadinessComesFromTheEngineNotTheConnection() {
        val connecting = noFolders.copy(
            devices = listOf(pc, laptop),
            pendingOffers = listOf(media),
            connection = app.avoska.engine.Connection.Connecting,
            listSource = ListSource.STARTING,
            offersRead = true,
        )
        assertEquals(listOf(pcWait), startStack(connecting))
        // Connected, but the offers are not read yet: the restored form stays.
        val unread = connecting.copy(
            devices = listOf(pc.copy(connected = true)),
            pendingOffers = emptyList(),
            connection = app.avoska.engine.Connection.Online(1, 1),
            offersRead = false,
        )
        assertEquals(listOf(pcWait, secretPassword), reconcileStack(listOf(pcWait, secretPassword), unread))
        assertEquals(listOf(Screen.Computers), reconcileStack(listOf(pcWait, secretPassword), unread.copy(offersRead = true)))
    }

    @Test
    fun theStateSummaryNamesEachComputersConnection() {
        val seen = java.time.Instant.parse("2026-12-13T08:30:00Z")
        val status = noFolders.copy(
            devices = listOf(pc.copy(connected = true), laptop.copy(lastSeen = seen)),
            pendingOffers = listOf(media),
            connection = app.avoska.engine.Connection.Online(1, 2),
            listSource = ListSource.LIVE,
            offersRead = true,
        )
        assertEquals(
            "computers=2 [PCPCPCP connected, LAPTOPX offline last seen 2026-12-13T08:30:00Z], offers=1 [media from PCPCPCP], " +
                "folders=0, config=live, offers read, connection=online",
            plain(UiLog.state(status)),
        )
        val starting = status.copy(devices = listOf(pc), pendingOffers = emptyList(), connection = app.avoska.engine.Connection.Connecting)
        assertEquals(app.avoska.ui.pairing.PeerState.CONNECTING, app.avoska.ui.pairing.peerState(pc, starting.connection))
        assertTrue(UiLog.state(starting).startsWith("computers=1 [PCPCPCP connecting], offers=0 []"))
    }

    @Test
    fun peerChangesNameComputersByShortIds() {
        val before = noFolders.copy(devices = listOf(pc))
        val after = before.copy(devices = listOf(pc.copy(connected = true)), pendingOffers = listOf(media))
        assertEquals(listOf("Folder media offered by PCPCPCP"), peerChanges(before, after).map(::plain))
        assertEquals(
            listOf("Computer PCPCPCP removed", "Offer of folder media from PCPCPCP ended"),
            peerChanges(after, before.copy(devices = emptyList())).map(::plain),
        )
        assertEquals(
            "computers > first-run add-device > first-run connect-folder(PCPCPCP) > settings > connect-folder(PCPCPCP)",
            UiLog.stack(listOf(Screen.Computers, firstRun, pcWait, Screen.Settings, Screen.ConnectFolder(pc.id))),
        )
    }
}
