package app.avoska.ui.files

import app.avoska.Preferences
import app.avoska.engine.Connection
import app.avoska.engine.Device
import app.avoska.engine.EngineStatus
import app.avoska.engine.NetworkMode
import app.avoska.engine.NetworkServers
import app.avoska.engine.NetworkWait
import app.avoska.engine.PasswordCheck
import app.avoska.engine.PhoneChange
import app.avoska.engine.SharedFolder
import app.avoska.engine.SyncFailure
import app.avoska.engine.SyncKind
import app.avoska.engine.SyncStatus
import app.avoska.engine.TransferClass
import app.avoska.engine.TransferPause
import app.avoska.engine.UserHold
import org.junit.Assert.assertEquals
import org.junit.Test

class SyncReasonTest {
    private val pc = Device("PC", "Home PC", connected = true)
    private val nas = Device("NAS", "NAS", connected = false)
    private val movies = SharedFolder("movies", "Movies", 1, listOf(pc.id))
    private val books = SharedFolder("books", "Books", 1, listOf(nas.id))
    private val change = PhoneChange("1", movies.id, PhoneChange.Kind.DELETE, from = "Plan.pdf", failures = 1)
    private val wifiOnly = mapOf(TransferClass.CHANGES to NetworkWait.WIFI, TransferClass.LARGE to NetworkWait.WIFI)

    private fun status(devices: List<Device> = listOf(pc, nas), connection: Connection = Connection.Online(1, 2)) = EngineStatus(
        thisDeviceId = "PHONE", connection = connection, devices = devices, folders = listOf(movies, books), pendingOffers = emptyList(),
        sync = null, failure = null, pendingBytes = 0, onDeviceBytes = 0, freeBytes = 1_000,
    )

    private fun reason(status: EngineStatus, prefs: Preferences = Preferences(), folder: String? = movies.id, changes: List<PhoneChange> = emptyList()) =
        syncReason(status, prefs, folder, changes)

    /** Everything is wrong at once; each step solves the reason that shows, and the next one takes its place. */
    @Test
    fun theFirstReasonThatMustGoShows() {
        var prefs = Preferences(userHold = UserHold(SyncKind.SYNC, paused = true))
        var s = status(devices = emptyList(), connection = Connection.Disabled).copy(
            networkWaits = TransferClass.entries.associateWith { NetworkWait.NO_NETWORK }, settling = true,
            failure = SyncFailure.OTHER, pendingBytes = 5_000, spaceRequired = 5_000, hasPendingFiles = true, queuedChanges = 1,
        )
        fun next(expected: SyncReason?) = assertEquals(expected, reason(s, prefs, changes = listOf(change)))

        next(SyncReason.OfflineMode)
        s = s.copy(connection = Connection.Failed("test"))
        next(SyncReason.EngineFailed(serversUnreadable = false))
        s = s.copy(connection = Connection.Connecting)
        next(SyncReason.NoNetwork)
        s = s.copy(networkWaits = wifiOnly)
        next(SyncReason.WaitingForWifi)
        s = s.copy(networkWaits = emptyMap())
        next(SyncReason.NoComputers)
        s = s.copy(devices = listOf(nas), folders = listOf(movies.copy(deviceIds = emptyList()), books))
        next(SyncReason.FolderWithoutComputers)
        s = s.copy(folders = listOf(movies, books))
        val waiting = pc.copy(connected = false, awaitingApproval = true)
        s = s.copy(devices = listOf(waiting, nas))
        next(SyncReason.Connecting)
        s = s.copy(settling = false, connection = Connection.NoDevice)
        next(SyncReason.NotAccepted(waiting))
        s = s.copy(devices = listOf(pc.copy(connected = false), nas))
        next(SyncReason.NotFound(localOnly = false))
        val refused = pc.copy(password = PasswordCheck.WRONG)
        s = s.copy(devices = listOf(refused, nas), connection = Connection.Online(1, 2))
        next(SyncReason.Password(movies, refused, PasswordCheck.WRONG))
        val off = movies.copy(notSharedBy = setOf(pc.id))
        s = s.copy(devices = listOf(pc, nas), folders = listOf(off, books))
        next(SyncReason.NotShared(off, pc))
        val paused = movies.copy(pausedOn = setOf(pc.id))
        s = s.copy(folders = listOf(paused, books))
        next(SyncReason.FolderPaused(paused, pc))
        s = s.copy(folders = listOf(movies, books))
        next(SyncReason.HeldByUser(stopped = false, 5_000, 1))
        prefs = Preferences()
        next(SyncReason.NoSpace(4_000, 5_000, 1_000))
        s = s.copy(freeBytes = 9_000)
        next(SyncReason.Failed(SyncFailure.OTHER))
        s = s.copy(failure = null)
        next(SyncReason.ChangesFailed(1, change))
        assertEquals(null, reason(s))
    }

    @Test
    fun theNetworkSettingIsNamedForTheNetworkThePhoneIsOn() {
        val s = status(devices = listOf(nas), connection = Connection.NoDevice)
        fun on(wait: NetworkWait, wifi: Boolean = false) = reason(s.copy(networkWaits = mapOf(TransferClass.CHANGES to wait), onWifi = wifi))
        assertEquals(SyncReason.WaitingForWifi, on(NetworkWait.WIFI))
        assertEquals(SyncReason.MeteredWifi, on(NetworkWait.WIFI, wifi = true))
        assertEquals(SyncReason.Roaming, on(NetworkWait.NOT_ROAMING))
        assertEquals(SyncReason.LocalOnly, on(NetworkWait.LOCAL))
        // Large files alone wait in the bar only: the rest syncs.
        assertEquals(null, reason(status().copy(networkWaits = mapOf(TransferClass.LARGE to NetworkWait.WIFI))))
    }

    @Test
    fun filesLooksAtItsOwnFolderAndTheFolderListAtEveryComputer() {
        assertEquals(null, reason(status(), folder = null))
        assertEquals(null, reason(status(), folder = movies.id))
        assertEquals(SyncReason.NotFound(localOnly = false), reason(status(), folder = books.id))
        assertEquals(SyncReason.Connecting, reason(status().copy(settling = true), folder = books.id))
        // The phone has computers, and none of them this folder.
        assertEquals(SyncReason.FolderWithoutComputers, reason(status().copy(folders = listOf(movies.copy(deviceIds = emptyList())))))
    }

    @Test
    fun aPasswordProblemShowsOnlyWhenNoOtherConnectedComputerServesTheFolder() {
        val refused = nas.copy(password = PasswordCheck.REQUIRED)
        val both = movies.copy(deviceIds = listOf(pc.id, nas.id))
        val s = status(devices = listOf(pc, refused.copy(connected = true))).copy(folders = listOf(both))
        assertEquals(null, reason(s))
        // Syncthing drops the connection over the password, so the computer is not there either.
        val dropped = s.copy(devices = listOf(pc.copy(connected = false), refused), connection = Connection.NoDevice)
        assertEquals(SyncReason.Password(both, refused, PasswordCheck.REQUIRED), reason(dropped))
        assertEquals(SyncReason.Password(both, refused, PasswordCheck.REQUIRED), reason(dropped, folder = null))
    }

    @Test
    fun aFolderPausedOnOneComputerSyncsWithAnother() {
        val both = movies.copy(deviceIds = listOf(pc.id, nas.id), pausedOn = setOf(pc.id))
        val s = status(devices = listOf(pc, nas.copy(connected = true))).copy(folders = listOf(both))
        assertEquals(null, reason(s))
        assertEquals(SyncReason.FolderPaused(both, pc), reason(s.copy(devices = listOf(pc, nas))))
        assertEquals("the folder list has no folder of its own", null, reason(s.copy(devices = listOf(pc, nas)), folder = null))
    }

    /** Files is not green before Syncthing said whether the computer shares the folder, unless another one does. */
    @Test
    fun anUnansweredQuestionAboutTheFolderIsStillConnecting() {
        val both = movies.copy(deviceIds = listOf(pc.id, nas.id), sharingUnknown = setOf(pc.id))
        val s = status(devices = listOf(pc, nas)).copy(folders = listOf(both))
        assertEquals(SyncReason.Connecting, reason(s))
        assertEquals(null, reason(s, folder = null))
        val online = s.copy(devices = listOf(pc, nas.copy(connected = true)))
        assertEquals(null, reason(online))
        val off = both.copy(notSharedBy = setOf(nas.id))
        assertEquals("the other one may still have it", SyncReason.Connecting, reason(online.copy(folders = listOf(off))))
        assertEquals(SyncReason.NotShared(off.copy(sharingUnknown = emptySet()), online.devices[1]),
            reason(online.copy(devices = online.devices.drop(1), folders = listOf(off.copy(sharingUnknown = emptySet())))))
    }

    /** A sync ran out of space that is free again: the reason does not claim a lack of it. */
    @Test
    fun aPastLackOfSpaceIsAFailureToTryAgain() {
        val s = status().copy(failure = SyncFailure.OUT_OF_SPACE, pendingBytes = 1, spaceRequired = 1, hasPendingFiles = true)
        assertEquals(SyncReason.Failed(SyncFailure.OUT_OF_SPACE), reason(s))
        assertEquals(SyncReason.NoSpace(1, 1, 0), reason(s.copy(freeBytes = 0)))
    }

    @Test
    fun withoutServersTheAppLooksOnlyOnThisNetwork() {
        val s = status(devices = listOf(nas), connection = Connection.NoDevice)
        assertEquals(SyncReason.NotFound(localOnly = true), reason(s, Preferences(networkServers = NetworkServers(NetworkMode.OFF)), books.id))
    }

    @Test
    fun aRunningSyncHidesWhatTheLastOneEndedWith() {
        val run = SyncStatus(SyncKind.SYNC, 1, 2, 1, 1, paused = false, id = 1)
        val s = status().copy(sync = run, failure = SyncFailure.OTHER, pendingBytes = 1, hasPendingFiles = true)
        assertEquals(null, reason(s, changes = listOf(change)))
        // An automatic run that Android has not started yet does not hide it.
        assertEquals(SyncReason.Failed(SyncFailure.OTHER), reason(s.copy(sync = run.copy(kind = SyncKind.UPDATE, starting = true))))
        // Download now goes over a network the setting does not allow.
        assertEquals(null, reason(s.copy(sync = run.copy(kind = SyncKind.SINGLE_DOWNLOAD), networkWaits = wifiOnly)))
        val held = s.copy(sync = run.copy(paused = true, pauseReason = TransferPause.USER))
        assertEquals(SyncReason.HeldByUser(stopped = false, 1, 0), reason(held))
    }

    @Test
    fun aFailureCountsWhileSomethingWaitsOrTheListIsUnknown() {
        assertEquals(null, reason(status().copy(failure = SyncFailure.NOT_SENT)))
        assertEquals(SyncReason.Failed(SyncFailure.LIST_UNREAD), reason(status().copy(failure = SyncFailure.LIST_UNREAD)))
    }

    @Test
    fun aStopCountsOnlyWhileSomethingWaits() {
        val prefs = Preferences(userHold = UserHold(SyncKind.SYNC, paused = false))
        assertEquals(null, reason(status(), prefs))
        assertEquals(SyncReason.HeldByUser(stopped = true, 0, 2), reason(status().copy(queuedChanges = 2), prefs))
    }
}
