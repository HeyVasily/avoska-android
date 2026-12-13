package app.avoska.ui

import app.avoska.engine.DemoSyncEngine
import app.avoska.engine.Device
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
    private val single = noFolders.copy(folders = listOf(one), listSource = ListSource.LIVE)
    private val several = noFolders.copy(folders = listOf(one, two))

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
}
