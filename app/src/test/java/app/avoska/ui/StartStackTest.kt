package app.avoska.ui

import app.avoska.engine.DemoData
import app.avoska.engine.DemoSyncEngine
import app.avoska.engine.Device
import app.avoska.engine.SharedFolder
import kotlinx.coroutines.CoroutineScope
import kotlin.coroutines.EmptyCoroutineContext
import org.junit.Assert.assertEquals
import org.junit.Test

class StartStackTest {
    private val one = SharedFolder("one", "One", 0)
    private val two = SharedFolder("two", "Two", 0)
    private val files = Screen.Files(one.id)
    private val firstRun = Screen.AddDevice(firstLaunch = true)
    private val waiting = Screen.ConnectFolder("peer", firstLaunch = true)
    private val noFolders = DemoSyncEngine(CoroutineScope(EmptyCoroutineContext), autoAdvance = false)
        .status.value.copy(folders = emptyList(), devices = emptyList())
    private val single = noFolders.copy(folders = listOf(one))
    private val several = noFolders.copy(folders = listOf(one, two))

    @Test
    fun startsAtPairingFilesOrTheFolderList() {
        assertEquals(listOf(firstRun), startStack(noFolders))
        assertEquals(listOf(firstRun, waiting), startStack(noFolders.copy(awaitedDeviceId = "peer")))
        assertEquals(listOf(firstRun, waiting), startStack(noFolders.copy(devices = listOf(Device("peer", null, false)))))
        assertEquals(listOf(files), startStack(single))
        assertEquals(listOf(Screen.Folders), startStack(several))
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
        assertEquals(listOf(firstRun, waiting), reconcileStack(stack, noFolders.copy(awaitedDeviceId = "peer")))
    }

    @Test
    fun leavesRestoredPairingWhenSyncthingConfirmsAnEarlierAccept() {
        val pairing = listOf(firstRun, waiting, Screen.FolderPassword(one.id, "peer", forOffer = true))
        assertEquals(pairing, reconcileStack(pairing, single))
        val recovered = single.copy(startupFolders = setOf(one.id))
        assertEquals(listOf(files), reconcileStack(pairing, recovered))
        assertEquals(pairing, reconcileStack(pairing, recovered, allowStartupRedirect = false))
        assertEquals(listOf(firstRun), reconcileStack(listOf(firstRun), recovered, allowStartupRedirect = false))
    }

    @Test
    fun preservesFirstRunAndRestoresRoutes() {
        val stack = listOf(firstRun, waiting)
        assertEquals(stack, reconcileStack(stack, several))
        for (screen in stack + Screen.Folders + files.copy(dir = "a\nb")) {
            assertEquals(screen, Screen.fromRoute(screen.route))
        }
    }
}
