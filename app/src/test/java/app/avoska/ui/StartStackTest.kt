package app.avoska.ui

import app.avoska.Setup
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
    private val computers = Screen.Computers
    private val myId = Screen.DeviceId(firstRun = true)
    private val discovery = Screen.NetworkServers(firstRun = true)
    private val noFolders = DemoSyncEngine(CoroutineScope(EmptyCoroutineContext), autoAdvance = false)
        .status.value.copy(folders = emptyList(), devices = emptyList())
    private val peer = Device("peer", null, false)
    private val single = noFolders.copy(folders = listOf(one), listSource = ListSource.LIVE, devices = listOf(peer))
    private val several = noFolders.copy(folders = listOf(one, two), devices = listOf(peer))

    @Test
    fun startsAtYourComputersFilesOrTheFolderList() {
        assertEquals(listOf(computers), startStack(noFolders))
        assertEquals(listOf(computers), startStack(noFolders.copy(devices = listOf(Device("peer", null, false)))))
        assertEquals(listOf(files), startStack(single))
        assertEquals(listOf(Screen.Folders), startStack(several))
        // A setup is home until the user goes on to Files, also after a restart.
        val setup = Setup(setOf("peer"))
        assertEquals(listOf(computers), startStack(several, setup))
        assertEquals(listOf(Screen.Folders), startStack(several, setup.copy(filesOpened = true)))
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
        assertEquals(listOf(computers, Screen.Settings), reconcileStack(stack, live))
    }

    @Test
    fun restoredMoviesPasswordRouteKeepsItsPendingBooksEdit() {
        val movies = Screen.Files("movies")
        val password = Screen.fromRoute(Screen.FolderPassword(movies.folderId, "peer", forOffer = false).route)
        val books = SharedFolder("books", "Books", 1, listOf("peer"))
        val onlyBooks = single.copy(folders = listOf(books))
        val restored = reconcileStack(listOf(movies, password), onlyBooks, inputs = FormInputs(PasswordSelection(password as Screen.FolderPassword, "books")))
        assertEquals(listOf(Screen.Files("books"), password), restored)
        assertEquals(listOf(Screen.Files("books")), reconcileStack(listOf(movies, password), onlyBooks))
    }

    @Test
    fun restoredPasswordOfferFromSettingsStaysUntilTheConfigIsRead() {
        val password = Screen.FolderPassword(two.id, "peer", forOffer = true)
        val fromSettings = listOf(files, Screen.Settings, password)
        val starting = noFolders.copy(listSource = ListSource.STARTING)
        assertEquals(listOf(computers) + fromSettings, reconcileStack(fromSettings, starting))
        // The live configuration brings the folder back under Settings.
        assertEquals(fromSettings, reconcileStack(reconcileStack(fromSettings, starting), single))
    }

    @Test
    fun yourComputersStaysAboveSettingsAndEveryKeyRoundTrips() {
        val stack = listOf(files, Screen.Settings, computers)
        assertEquals(stack, reconcileStack(stack, single))
        for (screen in stack + Screen.Folders + files.copy(dir = "a\nb") + myId + discovery +
            Screen.FolderPassword("a\nb", "peer", forOffer = true, firstRun = true)
        ) {
            assertEquals(screen, Screen.fromRoute(screen.route))
        }
    }

    /** What an earlier version saved for its own pairing screens. */
    @Test
    fun retiredPairingRoutesRestoreAsYourComputers() {
        for (route in listOf("add-device", "first-run\nadd-device", "connect-folder\npeer", "first-run\nconnect-folder\npeer")) {
            assertEquals(route, computers, Screen.fromRoute(route))
        }
        assertEquals(listOf(files, Screen.Settings, computers), reconcileStack(listOf(files, Screen.Settings, computers, computers), single))
    }

    private val pc = Device("PCPCPCP-AAAAAAA", "PC", connected = false)
    private val laptop = Device("LAPTOPX-BBBBBBB", "Laptop", connected = false)
    private val media = FolderOffer("media", "Media", pc.id)
    private val secret = FolderOffer("secret", "Secret", pc.id, remoteEncrypted = true)
    private val secretPassword = Screen.FolderPassword(secret.folderId, pc.id, forOffer = true, firstRun = true)
    private val onDevice = Screen.Files("one", fromStorage = true)
    private val secretShare = SharedFolder(secret.folderId, "Secret", 1, listOf(pc.id))
    private val settingsSecret = Screen.FolderPassword(secret.folderId, pc.id, forOffer = true)
    private val nothing = NavState(devices = emptyList(), offers = emptyList(), folders = emptyList())
    private val onePc = nothing.copy(devices = listOf(pc))
    private val shared = onePc.copy(folders = listOf(one))
    private val settingUp = shared.copy(setupHome = true)

    private data class Row(
        val name: String,
        val stack: List<Screen>,
        val state: NavState,
        val expected: List<Screen>,
        val inputs: FormInputs = FormInputs(),
    )

    /** The reducer over a table of states: every row also holds when applied again to its result. */
    @Test
    fun navigationFollowsTheState() {
        val rows = listOf(
            Row("nothing configured", emptyList(), nothing, listOf(computers)),
            Row("nothing configured, My device ID open", listOf(computers, myId), nothing, listOf(computers, myId)),
            Row("computer configured, cold start before Syncthing runs", emptyList(), onePc.copy(offersRead = false), listOf(computers)),
            Row("offer arrives while Settings is open", listOf(computers, Screen.Settings), onePc.copy(offers = listOf(media)), listOf(computers, Screen.Settings)),
            // Your computers as home during a setup.
            Row("a setup with a folder", emptyList(), settingUp, listOf(computers)),
            Row("a setup with several folders", listOf(computers), settingUp.copy(folders = listOf(one, two)), listOf(computers)),
            Row("a folder comes while My device ID is open", listOf(computers, myId), settingUp, listOf(computers, myId)),
            Row("a folder comes while Settings is open", listOf(computers, Screen.Settings), settingUp, listOf(computers, Screen.Settings)),
            Row("storage opened from Settings during a setup", listOf(computers, Screen.Settings, onDevice), settingUp, listOf(computers, Screen.Settings, onDevice)),
            Row("the user goes on to Files", listOf(computers), shared, listOf(files)),
            Row("the user goes on to the folder list", listOf(computers), shared.copy(folders = listOf(one, two)), listOf(Screen.Folders)),
            Row("a folder shared directly, no setup, Settings open", listOf(computers, Screen.Settings), shared, listOf(files, Screen.Settings)),
            Row("a folder shared directly, no setup, My device ID open", listOf(computers, myId), shared, listOf(files)),
            Row("a folder shared directly, no setup, discovery repair open", listOf(computers, discovery), shared, listOf(files)),
            // Your computers above Files or Settings.
            Row("opened from Finish setup", listOf(files, computers), shared, listOf(files, computers)),
            Row("opened from Settings, with a screen of its own", listOf(files, Screen.Settings, computers, myId), shared,
                listOf(files, Screen.Settings, computers, myId)),
            Row("open above Files when the last folder goes", listOf(files, Screen.Settings, computers, myId), onePc, listOf(computers, myId)),
            Row("open above Settings when it becomes home", listOf(computers, Screen.Settings, computers), nothing, listOf(computers)),
            Row("a second folder comes under it", listOf(files, computers), shared.copy(folders = listOf(one, two)), listOf(Screen.Folders, files, computers)),
            // The password form opened from Your computers.
            Row("offer needing a password", listOf(computers, secretPassword), onePc.copy(offers = listOf(secret)), listOf(computers, secretPassword)),
            Row("offer needing a password, above Files", listOf(files, computers, secretPassword), shared.copy(offers = listOf(secret)),
                listOf(files, computers, secretPassword)),
            Row("offer needing a password, Syncthing restarting", listOf(computers, secretPassword), onePc.copy(offersRead = false), listOf(computers, secretPassword)),
            Row("offer needing a password, offer gone", listOf(computers, secretPassword), onePc, listOf(computers)),
            Row("offer needing a password, another folder comes", listOf(computers, secretPassword), settingUp.copy(offers = listOf(secret)),
                listOf(computers, secretPassword)),
            Row("removed computer with its offer password open", listOf(computers, secretPassword), nothing, listOf(computers)),
            Row("open password form, the offer turns to encrypted storage", listOf(computers, secretPassword),
                onePc.copy(offers = listOf(secret.copy(receiveEncrypted = true))), listOf(computers)),
            Row("open password form, the offer no longer needs a password", listOf(computers, secretPassword),
                onePc.copy(offers = listOf(secret.copy(remoteEncrypted = false))), listOf(computers)),
            Row("open password form, the computer is untrusted", listOf(computers, secretPassword),
                onePc.copy(devices = listOf(pc.copy(untrusted = true)), offers = listOf(secret.copy(remoteEncrypted = false))),
                listOf(computers, secretPassword)),
            Row("restored password form, cache lacks the computer, config loading", listOf(computers, secretPassword),
                nothing.copy(live = false, offersRead = false), listOf(computers, secretPassword)),
            Row("submitted password form, its folder is configured by its accept", listOf(computers, secretPassword),
                onePc.copy(folders = listOf(secretShare), setupHome = true), listOf(computers, secretPassword),
                FormInputs(submitted = setOf(secretPassword))),
            Row("Settings open above a password form", listOf(computers, secretPassword, Screen.Settings),
                onePc.copy(offers = listOf(secret)), listOf(computers, secretPassword, Screen.Settings)),
            Row("discovery repair stays open when the last computer is removed", listOf(computers, discovery), nothing, listOf(computers, discovery)),
            Row("last folder removed with its storage open from Settings", listOf(files, Screen.Settings, files.copy(fromStorage = true)),
                onePc, listOf(computers, Screen.Settings)),
            Row("last folder removed with the storage list open from Settings",
                listOf(Screen.Folders, Screen.Settings, Screen.StorageFolders, files.copy(fromStorage = true)),
                onePc, listOf(computers, Screen.Settings)),
            Row("last folder removed under an offer password from Files, offer gone",
                listOf(files, Screen.FolderPassword(secret.folderId, pc.id, forOffer = true)), onePc, listOf(computers)),
            Row("last folder removed under an offer password from Files, offer pending",
                listOf(files, Screen.FolderPassword(secret.folderId, pc.id, forOffer = true)), onePc.copy(offers = listOf(secret)),
                listOf(computers, Screen.FolderPassword(secret.folderId, pc.id, forOffer = true))),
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
            Row("untouched offer form, the folder is shared plainly and the offer goes away",
                listOf(files, settingsSecret), onePc.copy(folders = listOf(one, secretShare)), listOf(Screen.Folders, files)),
            Row("submitted offer form, its folder is configured by its accept",
                listOf(files, settingsSecret), onePc.copy(folders = listOf(one, secretShare)), listOf(Screen.Folders, files, settingsSecret),
                FormInputs(submitted = setOf(settingsSecret))),
            Row("submitted offer form, the offer is gone and no folder came of it",
                listOf(files, settingsSecret), onePc.copy(folders = listOf(one)), listOf(files),
                FormInputs(submitted = setOf(settingsSecret))),
            Row("restored storage screen, the startup cache lacks the folder", listOf(files, Screen.Settings, onDevice),
                nothing.copy(devices = listOf(pc), live = false, offersRead = false), listOf(computers, files, Screen.Settings, onDevice)),
            Row("restored storage screen, the live configuration has the folder", listOf(computers, files, Screen.Settings, onDevice),
                onePc.copy(folders = listOf(one)), listOf(files, Screen.Settings, onDevice)),
            Row("restored storage screen, the live configuration removed the folder", listOf(computers, files, Screen.Settings, onDevice),
                onePc, listOf(computers, Screen.Settings)),
            Row("files of a folder removed offline", listOf(files, Screen.Settings, onDevice),
                nothing.copy(devices = listOf(pc), live = false, offersRead = false, removing = setOf("one")),
                listOf(computers, Screen.Settings)),
            Row("storage list when its last folder is removed offline", listOf(files, Screen.Settings, Screen.StorageFolders, onDevice),
                nothing.copy(devices = listOf(pc), live = false, offersRead = false, removing = setOf("one")),
                listOf(computers, Screen.Settings)),
            Row("restored storage list, the startup cache lacks the folders",
                listOf(Screen.Folders, Screen.Settings, Screen.StorageFolders, onDevice),
                nothing.copy(devices = listOf(pc), live = false, offersRead = false),
                listOf(computers, Screen.Settings, Screen.StorageFolders, onDevice)),
            Row("search of every folder when the last folder is removed", listOf(Screen.Folders, Screen.Search()),
                onePc, listOf(computers)),
            Row("a subfolder of another folder, opened from a search, when the first folder is removed",
                listOf(Screen.Folders, Screen.Files("two"), Screen.Files("one", "Travel")), onePc.copy(folders = listOf(one)),
                listOf(files, Screen.Files("one", "Travel"))),
            Row("search of every folder above a single folder's files", listOf(Screen.Folders, Screen.Search()),
                onePc.copy(folders = listOf(one)), listOf(files, Screen.Search())),
            Row("restored storage list, the live configuration has the folders",
                listOf(computers, Screen.Settings, Screen.StorageFolders, onDevice), onePc.copy(folders = listOf(one, two)),
                listOf(Screen.Folders, Screen.Settings, Screen.StorageFolders, onDevice)),
        )
        for (row in rows) {
            assertEquals(row.name, row.expected, reduceStack(row.stack, row.state, row.inputs))
            assertEquals("${row.name}, again", row.expected, reduceStack(row.expected, row.state, row.inputs))
        }
    }

    @Test
    fun aFolderAcceptedAgainAfterARemovalKeepsItsRestoredStorageScreen() {
        val stack = listOf(files, Screen.Settings, onDevice)
        val starting = noFolders.copy(
            devices = listOf(pc), listSource = ListSource.STARTING, offersRead = false, removedFolders = setOf("one"),
        )
        assertEquals(listOf(computers) + stack, reconcileStack(stack, starting))
        assertEquals(listOf(computers, Screen.Settings), reconcileStack(stack, starting.copy(removingFolders = setOf("one"))))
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
        assertEquals(listOf(computers), reconcileStack(listOf(computers, secretPassword), connecting))
        // Connected, but the offers are not read yet: the restored form stays.
        val unread = connecting.copy(
            devices = listOf(pc.copy(connected = true)),
            pendingOffers = emptyList(),
            connection = app.avoska.engine.Connection.Online(1, 1),
            offersRead = false,
        )
        assertEquals(listOf(computers, secretPassword), reconcileStack(listOf(computers, secretPassword), unread))
        assertEquals(listOf(computers), reconcileStack(listOf(computers, secretPassword), unread.copy(offersRead = true)))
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
            plain(UiLog.state(status, setup = null)),
        )
        val starting = status.copy(devices = listOf(pc), pendingOffers = emptyList(), connection = app.avoska.engine.Connection.Connecting)
        assertTrue(UiLog.state(starting, setup = null).startsWith("computers=1 [PCPCPCP connecting], offers=0 []"))
        val waiting = status.copy(devices = listOf(pc.copy(awaitingApproval = true)))
        val described = plain(UiLog.state(waiting, Setup(setOf(pc.id))))
        assertTrue(described, described.startsWith("computers=1 [PCPCPCP awaiting approval]") && described.endsWith("setup of PCPCPCP"))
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
            "files > settings > computers > first-run device-id",
            UiLog.stack(listOf(files, Screen.Settings, computers, myId)),
        )
    }
}
