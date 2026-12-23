package app.avoska.ui.pairing

import app.avoska.Setup
import app.avoska.engine.AUTOMATIC_FOLDER_LIMIT
import app.avoska.engine.Connection
import app.avoska.engine.DeviceIds
import app.avoska.engine.Device
import app.avoska.engine.DemoSyncEngine
import app.avoska.engine.EngineStatus
import app.avoska.engine.FolderOffer
import app.avoska.engine.ListSource
import app.avoska.engine.SharedFolder
import kotlinx.coroutines.CoroutineScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.coroutines.EmptyCoroutineContext

class SetupModelTest {
    private val empty = DemoSyncEngine(CoroutineScope(EmptyCoroutineContext), autoAdvance = false).status.value.copy(
        folders = emptyList(), devices = emptyList(), pendingOffers = emptyList(), removedFolders = emptySet(),
        listSource = ListSource.LIVE, offersRead = true, offerRefresh = 1, connection = Connection.Online(2, 3), thisDeviceId = OWN,
    )
    private val a = Device(A, "Home PC", connected = true)
    private val b = Device(B, null, connected = false)
    private val photos = SharedFolder("photos", "Photos", 1, listOf(A))
    private val setup = Setup(setOf(A, B))

    private fun status(devices: List<Device> = listOf(a, b), folders: List<SharedFolder> = emptyList(), offers: List<FolderOffer> = emptyList()) =
        empty.copy(devices = devices, folders = folders, pendingOffers = offers)

    @Test
    fun aComputerIsReadyOnceItSharesAFolderAndARestoredOneOnlyAfterItConnected() {
        assertEquals(setOf(A, B), status().notReady(setup))
        assertEquals(setOf(B), status(folders = listOf(photos)).notReady(setup))
        assertEquals(setOf(A, B), status(folders = listOf(photos)).notReady(setup.copy(unseen = setOf(A))))
        // A computer the setup lists and the configuration does not have yet is not counted.
        assertEquals(emptySet<String>(), status(devices = emptyList()).notReady(setup))
        assertEquals(emptySet<String>(), status().notReady(null))
    }

    @Test
    fun aComputerLeavesTheSetupAMinuteAfterItsLastFolderOffTheScreenOrWhenRemoved() {
        val ready = status(folders = listOf(photos))
        fun pruned(
            setup: Setup, status: EngineStatus, before: Set<String> = setOf(A, B), onScreen: Boolean = false,
            now: Long = 100_000, accepts: AcceptMemory = AcceptMemory(),
        ) = prunedSetup(setup, status, before, onScreen, now, accepts)
        val done = setup.copy(doneAt = mapOf(A to 100_000L))
        assertEquals(done, pruned(setup, ready))
        assertEquals(done, pruned(done, ready, now = 159_999))
        assertEquals(Setup(setOf(B)), pruned(done, ready, now = 160_000))
        assertEquals("the clock was set back", Setup(setOf(B)), pruned(done, ready, now = 99_999))
        assertEquals("the user is back", setup, pruned(done, ready, onScreen = true, now = 160_000))
        // Its next folder is on the way, also after a restart; one that is asked holds up nothing.
        val music = FolderOffer("music", "Music", A)
        val offering = ready.copy(pendingOffers = listOf(music))
        assertEquals(setup, pruned(done, offering, now = 130_000))
        assertEquals("the minute was over before the offer", Setup(setOf(B)), pruned(done, offering, now = 160_000))
        assertEquals("the clock was set back", Setup(setOf(B)), pruned(done, offering, now = 99_999))
        assertEquals(done, pruned(setup, offering.copy(removedFolders = setOf("music"))))
        assertEquals("it waits for Try again", done, pruned(setup, offering, accepts = AcceptMemory(failed = setOf(music))))
        // At a start the offers are not read yet: a saved time still counts, a new one does not begin.
        val unread = ready.copy(offersRead = false)
        assertEquals(setup, pruned(setup, unread))
        assertEquals(Setup(setOf(B)), pruned(done, unread, now = 160_000))
        // A restored one is ready only once it connected.
        val restored = setup.copy(unseen = setOf(A, B))
        assertEquals(setup.copy(unseen = setOf(B)), pruned(restored, ready, onScreen = true))
        assertEquals(done.copy(unseen = setOf(B)), pruned(restored, ready))
        val offline = status(devices = listOf(a.copy(connected = false), b), folders = listOf(photos))
        assertEquals(restored, pruned(restored, offline))

        val withoutB = status(devices = listOf(a))
        assertEquals(Setup(setOf(A)), pruned(setup, withoutB, onScreen = true))
        assertEquals("a restore is about to add it", setup, pruned(setup, withoutB, before = setOf(A), onScreen = true))
        val cache = withoutB.copy(listSource = ListSource.STARTING, offersRead = false)
        assertEquals("the cache lacks it", setup, pruned(setup, cache, onScreen = true))
    }

    @Test
    fun onlyPlainOffersOfComputersInTheSetupAreAccepted() {
        val plain = FolderOffer("photos", "Photos", A)
        fun asked(offer: FolderOffer, status: EngineStatus = status(), setup: Setup? = this.setup) =
            offer in status.copy(pendingOffers = listOf(offer)).offerPlan(setup, AcceptMemory()).asked
        assertFalse(asked(plain))
        assertFalse("another folder", asked(plain, status(folders = listOf(photos.copy(id = "books", inUse = true)))))
        assertFalse("a join", asked(plain, status(folders = listOf(photos.copy(deviceIds = listOf(B))))))
        assertTrue("a join of a folder in use", asked(plain, status(folders = listOf(photos.copy(deviceIds = listOf(B), inUse = true)))))
        assertTrue("added earlier", asked(plain, setup = null))
        assertTrue("added earlier", asked(plain, setup = Setup(setOf(B))))
        assertTrue("a password", asked(plain.copy(remoteEncrypted = true)))
        assertTrue("an untrusted phone", asked(plain.copy(receiveEncrypted = true)))
        assertTrue("an untrusted computer", asked(plain, status(devices = listOf(a.copy(untrusted = true)))))
        assertTrue("removed before", asked(plain, status().copy(removedFolders = setOf("photos"))))
    }

    @Test
    fun aComputerThatOffersManyFoldersFillsThePhoneOnlyToItsLimit() {
        val folders = List(AUTOMATIC_FOLDER_LIMIT - 2) { SharedFolder("f$it", "f$it", 1, listOf(B)) }
        val offers = listOf(FolderOffer("one", "1", A), FolderOffer("one", "1", B), FolderOffer("two", "2", A), FolderOffer("three", "3", A), FolderOffer("f0", "f0", A))
        val plan = status(folders = folders, offers = offers).offerPlan(setup, AcceptMemory())
        assertEquals(offers - offers[3], plan.automatic)
        assertEquals(listOf(offers[3]), plan.asked)
    }

    @Test
    fun acceptsGoOneByOneAndARefusedOneLetsTheOthersPass() {
        val (one, two) = listOf(FolderOffer("one", "1", A), FolderOffer("two", "2", A))
        val offered = status(offers = listOf(FolderOffer("zero", "0", B), one, two))
        assertEquals("the first of a connected computer", one, offered.nextAccept(setup, AcceptMemory()))
        assertEquals(null, offered.nextAccept(setup, AcceptMemory(accepting = one)))
        assertEquals(null, offered.copy(listSource = ListSource.STARTING).nextAccept(setup, AcceptMemory()))
        assertEquals(two, offered.nextAccept(setup, AcceptMemory(failed = setOf(one))))

        val refused = AcceptMemory(refused = mapOf(one to AcceptMemory.Refusal(1, offerRefresh = 1)))
        assertEquals(two, offered.nextAccept(setup, refused))
        assertEquals("still behind the other", two, offered.copy(offerRefresh = 2).nextAccept(setup, refused))
        val alone = offered.copy(pendingOffers = listOf(one))
        assertEquals("it waits for a newer read", null, alone.nextAccept(setup, refused))
        assertEquals(one, alone.copy(offerRefresh = 2).nextAccept(setup, refused))
        val tired = AcceptMemory(refused = mapOf(one to AcceptMemory.Refusal(REFUSALS_BEFORE_ASKING, 1)))
        assertEquals(listOf(one), alone.copy(offerRefresh = 2).offerPlan(setup, tired).asked)
    }

    @Test
    fun aComputerRowSaysWhatIsKnown() {
        fun state(device: Device, status: EngineStatus = status(), setup: Setup? = this.setup) =
            computerRows(status.copy(devices = listOf(device)), setup, emptyList()).single().state
        assertEquals(ComputerState.CONNECTED, state(a))
        assertEquals(ComputerState.LOOKING, state(b))
        assertEquals(ComputerState.AWAITING_APPROVAL, state(b.copy(awaitingApproval = true)))
        assertEquals(ComputerState.CONNECTING, state(b, status().copy(connection = Connection.Connecting)))
        assertEquals(ComputerState.NOT_CONNECTED, state(b, status().copy(connection = Connection.Disabled)))
        assertEquals(ComputerState.READY, state(a, status(folders = listOf(photos))))
        assertEquals(ComputerState.CONNECTED, state(a, status(folders = listOf(photos)), setup.copy(unseen = setOf(A))))

        val rows = computerRows(status(folders = listOf(photos)), setup, listOf(Save(A), Save(C), Save(D, failed = true)))
        assertEquals(listOf(A, B, C, D), rows.map { it.id })
        assertEquals(listOf(ComputerState.READY, ComputerState.LOOKING, ComputerState.ADDING, ComputerState.NOT_SAVED), rows.map { it.state })
        assertEquals(listOf(false, true, true, true), rows.map { it.canRemove })
        // A restore's computer comes with Syncthing's next session.
        assertEquals(ComputerState.ADDING, computerRows(status(), setup.copy(unseen = setOf(D)), emptyList()).single { it.id == D }.state)
    }

    @Test
    fun aFolderIsOneRowWhicheverComputersShareIt() {
        val offers = listOf(
            FolderOffer("music", "Music", A), FolderOffer("music", "My music", C),
            FolderOffer("photos", "Photos", C), FolderOffer("books", "Books", A), FolderOffer("later", "Later", B),
        )
        val status = status(devices = listOf(a, b, Device(C, "NAS", connected = true)), folders = listOf(photos.copy(inUse = false)), offers = offers)
        val plan = status.offerPlan(Setup(setOf(A, B, C)), AcceptMemory(failed = setOf(offers[3])))
        assertEquals(
            listOf(
                FolderRow("photos", "Photos", listOf("Home PC"), canRemove = true),
                FolderRow("music", "Music", listOf("Home PC", "NAS"), adding = true),
                FolderRow("books", "Books", listOf("Home PC"), failed = offers[3]),
            ),
            folderRows(status, plan),
        )
        assertFalse(folderRows(status(folders = listOf(photos.copy(inUse = true))), OfferPlan()).single().canRemove)
    }

    @Test
    fun filesOpensByItselfOnlyForTheOnlyComputerWithNothingLeftToAnswer() {
        val done = status(devices = listOf(a), folders = listOf(photos))
        fun opens(status: EngineStatus = done, setup: Setup? = Setup(setOf(A)), saves: List<Save> = emptyList(), memory: AcceptMemory = AcceptMemory()) =
            status.opensFilesByItself(setup, saves, memory)
        assertTrue(opens())
        assertFalse(opens(setup = null))
        assertFalse(opens(setup = Setup(setOf(A), unseen = setOf(A))))
        assertFalse(opens(done.copy(devices = listOf(a, b))))
        assertFalse(opens(done.copy(offersRead = false)))
        assertFalse(opens(done.copy(folders = emptyList())))
        assertFalse(opens(saves = listOf(Save(B))))
        assertFalse(opens(memory = AcceptMemory(accepting = FolderOffer("books", "Books", A))))
        val secret = FolderOffer("secret", "Secret", A, remoteEncrypted = true)
        assertFalse("a password is asked", opens(done.copy(pendingOffers = listOf(secret))))
        // The offers are read again after the accept: until then the accepted one is still listed.
        assertTrue(opens(done.copy(pendingOffers = listOf(FolderOffer("photos", "Photos", A)))))
    }

    @Test
    fun aPasteAddsEachNewComputerOnceAndCountsTheRest() {
        val scan = DeviceIds.Scan(listOf(C, A, C, OWN, D, OWN), typos = listOf("ABCDEFG", "ABCDEFG"))
        assertEquals(
            Paste(add = listOf(C, D), duplicates = 2, alreadyAdded = 1, ownId = true, typos = listOf("ABCDEFG")),
            classifyPaste(scan, OWN, known = setOf(A)),
        )
        assertTrue(classifyPaste(DeviceIds.Scan(emptyList(), emptyList()), OWN, emptySet()).foundNothing)
        val twenty = List(PASTE_LIMIT) { "ID $it" }
        assertEquals(Paste(add = twenty), classifyPaste(DeviceIds.Scan(twenty, emptyList()), OWN, emptySet()))
        val more = twenty + A + "one more"
        assertEquals(Paste(alreadyAdded = 1, tooMany = 21), classifyPaste(DeviceIds.Scan(more, emptyList()), OWN, setOf(A)))
    }

    @Test
    fun theScannerReadsACodeHeldInViewOnce() {
        var session = ScanSession()
        fun see(code: ScannedCode, at: Long, known: Set<String> = setOf(A)): ScanSession.Step =
            session.on(code, at, OWN, known).also { session = it.session }
        assertEquals(C, see(ScannedCode.Id(C), 0).add)
        // It is being saved now, and stays in view for longer than the pause between two reads.
        for (at in listOf(500L, 2_400, 4_300)) assertEquals(null to null, see(ScannedCode.Id(C), at, setOf(A, C)).let { it.add to it.note })
        assertEquals(ScanNote.ALREADY_ADDED, see(ScannedCode.Id(C), 6_300, setOf(A, C)).note)
        assertEquals("a save that failed is tried again", C, see(ScannedCode.Id(C), 8_300).add)
        assertEquals(ScanNote.ALREADY_ADDED, see(ScannedCode.Id(A), 8_400).note)
        assertEquals(ScanNote.OWN_ID, see(ScannedCode.Id(OWN), 8_500).note)
        assertEquals(ScanNote.NOT_AN_ID, see(ScannedCode.Other, 8_600).note)
        assertEquals(null, see(ScannedCode.Other, 8_700).note)
        assertEquals("another code in between", ScanNote.OWN_ID, see(ScannedCode.Id(OWN), 8_800).note)
    }

    private companion object {
        const val OWN = "OWN"
        const val A = "AAAAAAA-1"
        const val B = "BBBBBBB-1"
        const val C = "CCCCCCC-1"
        const val D = "DDDDDDD-1"
    }
}
