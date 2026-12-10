package app.avoska.ui

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.semantics.SemanticsActions
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.avoska.AppSettings
import app.avoska.AppContainer
import app.avoska.R
import app.avoska.engine.Connection
import app.avoska.engine.DemoData
import app.avoska.engine.DemoSyncEngine
import app.avoska.engine.FolderOffer
import app.avoska.engine.SyncEngine
import app.avoska.ui.theme.AvoskaTheme
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AppNavigationTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun configuredFoldersRemainReachableBelowAScreenfulOfOffers() {
        val offers = (1..24).map {
            FolderOffer("offered-$it", "Offered folder $it", DemoData.HOME_PC_ID)
        }
        val engine = DemoSyncEngine(
            CoroutineScope(Dispatchers.Main), initial = DemoData.initialState().copy(offers = offers), autoAdvance = false,
        )
        val settings = AppSettings()
        compose.setContent { AvoskaTheme { AppNavigation(engine, settings, listOf(Screen.Folders), onExit = {}) } }
        val books = compose.onNodeWithText("Books")
        val top = compose.onNodeWithContentDescription(label(R.string.settings))
        top.assertIsDisplayed()
        books.assertDoesNotExist()
        compose.onNode(hasScrollAction()).performScrollToNode(hasText("Books"))
        top.assertIsDisplayed()
        books.assertIsDisplayed().performClick()
        compose.onNodeWithContentDescription(label(R.string.back)).assertIsDisplayed()
    }

    @Test
    fun lastFolderRemovedOfflineLeavesPairingWithAWorkingTurnOffAction() {
        val container = AppContainer(compose.activity.applicationContext, demo = true)
        val engine = container.engine as DemoSyncEngine
        engine.autoAdvance = false
        engine.removeFolder("books")
        engine.removeFolder(DemoData.FOLDER_ID)
        val offer = FolderOffer(DemoData.OFFERED_FOLDER_ID, DemoData.OFFERED_FOLDER_LABEL, DemoData.SCANNED_DEVICE_ID)
        runBlocking {
            engine.addDevice(offer.deviceId)
            engine.acceptFolder(offer)
        }
        val stack = startStack(engine.status.value)
        compose.setContent { AvoskaTheme { AppNavigation(container, stack, onExit = {}) } }
        fun label(id: Int) = compose.activity.getString(id)

        compose.runOnIdle { container.settings.setOfflineMode(true) }
        compose.waitUntil(5_000) { engine.status.value.connection == Connection.Disabled }
        compose.runOnIdle { engine.removeFolder(offer.folderId) }
        compose.onNodeWithText(label(R.string.confirm_on_computer)).assertIsDisplayed()
        compose.onNodeWithText(label(R.string.turn_off)).performSemanticsAction(SemanticsActions.OnClick)
        compose.waitUntil(5_000) { engine.status.value.connection != Connection.Disabled }
        compose.runOnIdle { engine.connectPendingDevices() }
        compose.onNodeWithText(DemoData.OFFERED_FOLDER_LABEL).assertIsDisplayed()
    }

    @Test
    fun addDeviceCanTurnOffOfflineModeWithNoConfiguredFoldersOrComputers() {
        val container = AppContainer(compose.activity.applicationContext, demo = true)
        val engine = container.engine as DemoSyncEngine
        engine.autoAdvance = false
        engine.status.value.folders.forEach { engine.removeFolder(it.id) }
        runBlocking { engine.status.value.devices.forEach { engine.removeDevice(it.id) } }
        container.settings.setOfflineMode(true)
        val stack = startStack(engine.status.value)
        compose.setContent { AvoskaTheme { AppNavigation(container, stack, onExit = {}) } }
        compose.waitUntil(5_000) { engine.status.value.connection == Connection.Disabled }
        compose.onNodeWithText(compose.activity.getString(R.string.add_a_device)).assertIsDisplayed()
        val label = compose.activity.getString(R.string.turn_off)
        compose.waitUntil(5_000) { compose.onAllNodesWithText(label).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText(label).performSemanticsAction(SemanticsActions.OnClick)
        compose.waitUntil(5_000) { engine.status.value.connection != Connection.Disabled }
    }

    @Test
    fun foldersShowsNotificationDenialWhereSyncWasStarted() {
        val container = AppContainer(compose.activity.applicationContext, demo = true)
        val engine = container.engine as DemoSyncEngine
        engine.autoAdvance = false
        engine.connectPendingDevices()
        val stack = startStack(engine.status.value)
        compose.setContent { AvoskaTheme { AppNavigation(container, stack, onExit = {}) } }
        compose.onNodeWithText(compose.activity.getString(R.string.sync)).performClick()
        compose.runOnIdle { container.notificationsDenied() }
        compose.onNodeWithText(compose.activity.getString(R.string.message_notifications_off)).assertIsDisplayed()
        compose.onNodeWithText("Books").performClick()
        compose.onNodeWithText(compose.activity.getString(R.string.message_notifications_off)).assertDoesNotExist()
    }

    @Test
    fun firstAutomaticAcceptOpensFiles() {
        val engine = firstRunOffer(previouslyRemoved = false)
        openPairing(engine)
        val files = hasText(label(R.string.tab_all_files))
        compose.waitUntil(5_000) { compose.onAllNodes(files).fetchSemanticsNodes().isNotEmpty() }
        compose.onNode(files).assertIsDisplayed()
    }

    @Test
    fun backDuringFirstAcceptKeepsTheFormAboveFiles() {
        val demo = firstRunOffer()
        val accepting = CompletableDeferred<Unit>()
        val publish = CompletableDeferred<Unit>()
        val engine = object : SyncEngine by demo {
            override suspend fun acceptFolder(offer: FolderOffer, password: String?): Boolean = withContext(NonCancellable) {
                accepting.complete(Unit)
                publish.await()
                demo.acceptFolder(offer, password)
            }
        }
        try {
            openPairing(engine)
            compose.onNodeWithText(label(R.string.accept)).performClick()
            compose.waitUntil(5_000) { accepting.isCompleted }
            val back = compose.onNodeWithContentDescription(label(R.string.back))
            back.performClick()
            val form = compose.onNodeWithText(label(R.string.add_a_device))
            form.assertIsDisplayed()
            back.assertDoesNotExist()
            compose.runOnIdle { publish.complete(Unit) }
            compose.waitUntil(5_000) { demo.status.value.folders.isNotEmpty() }
            form.assertIsDisplayed()
            back.assertIsDisplayed().performClick()
            compose.onNodeWithText(label(R.string.tab_all_files)).assertIsDisplayed()
        } finally {
            publish.complete(Unit)
        }
    }

    @Test
    fun useAnotherIdStaysOnTheWaitScreenOnFailureAndReturnsOnSuccess() {
        val demo = firstRunOffer()
        val firstResult = CompletableDeferred<Boolean>()
        val secondResult = CompletableDeferred<Boolean>()
        var attempts = 0
        val engine = object : SyncEngine by demo {
            override suspend fun removeDevice(deviceId: String): Boolean {
                check(deviceId == DemoData.SCANNED_DEVICE_ID)
                return (if (attempts++ == 0) firstResult else secondResult).await()
            }
        }
        openPairing(engine)
        val button = compose.onNodeWithText(label(R.string.use_another_id))
        val accept = compose.onNodeWithText(label(R.string.accept))
        val error = compose.onNodeWithText(label(R.string.remove_device_failed))
        button.assertIsEnabled().performClick()
        button.assertIsNotEnabled()
        accept.assertIsNotEnabled()
        firstResult.complete(false)
        error.assertIsDisplayed()
        button.assertIsEnabled().performClick()
        button.assertIsNotEnabled()
        secondResult.complete(true)
        val form = hasText(label(R.string.add_a_device))
        compose.waitUntil(5_000) { compose.onAllNodes(form).fetchSemanticsNodes().isNotEmpty() }
        compose.onNode(form).assertIsDisplayed()
    }

    private fun firstRunOffer(previouslyRemoved: Boolean = true): DemoSyncEngine {
        val engine = DemoSyncEngine(
            CoroutineScope(Dispatchers.Main),
            initial = DemoData.initialState().copy(removedFolders = setOf(DemoData.OFFERED_FOLDER_ID).takeIf { previouslyRemoved }.orEmpty()),
            autoAdvance = false,
        )
        engine.status.value.folders.forEach { engine.removeFolder(it.id) }
        runBlocking { engine.addDevice(DemoData.SCANNED_DEVICE_ID) }
        engine.connectPendingDevices()
        return engine
    }

    private fun openPairing(engine: SyncEngine) {
        val settings = AppSettings()
        val stack = listOf(Screen.AddDevice, Screen.ConnectFolder(DemoData.SCANNED_DEVICE_ID))
        compose.setContent { AvoskaTheme { AppNavigation(engine, settings, stack, onExit = {}) } }
    }

    private fun label(id: Int) = compose.activity.getString(id)

    @Test
    fun folderListBackAndRestoreThenAcceptAndRemove() {
        val container = AppContainer(compose.activity.applicationContext, demo = true)
        val engine = container.engine as DemoSyncEngine
        engine.autoAdvance = false
        engine.connectPendingDevices()
        val restore = StateRestorationTester(compose)
        val initialStack = startStack(engine.status.value)
        restore.setContent { AvoskaTheme { AppNavigation(container, initialStack, onExit = {}) } }

        fun label(id: Int) = compose.activity.getString(id)
        val back = compose.onNodeWithContentDescription(label(R.string.back))
        val books = compose.onNodeWithText("Books")
        val files = compose.onNodeWithText(label(R.string.tab_all_files))
        books.assertIsDisplayed().performClick()
        files.assertIsDisplayed()
        restore.emulateSavedInstanceStateRestore()
        files.assertIsDisplayed()
        back.assertIsDisplayed().performClick()
        books.assertIsDisplayed()

        compose.runOnIdle { engine.removeFolder("books") }
        files.assertIsDisplayed()
        back.assertDoesNotExist()
        runBlocking { engine.addDevice(DemoData.SCANNED_DEVICE_ID) }
        compose.runOnIdle { engine.connectPendingDevices() }
        compose.onNodeWithText(label(R.string.accept)).performClick()
        compose.onNodeWithText("Photos").assertIsDisplayed()
        files.assertIsDisplayed()
        back.assertIsDisplayed()

        compose.runOnIdle {
            engine.removeFolder(DemoData.FOLDER_ID)
            engine.removeFolder(DemoData.OFFERED_FOLDER_ID)
        }
        compose.onNodeWithText(label(R.string.confirm_on_computer)).assertIsDisplayed()
    }
}
