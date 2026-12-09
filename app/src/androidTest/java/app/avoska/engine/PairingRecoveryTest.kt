package app.avoska.engine

import androidx.activity.ComponentActivity
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.StateRestorationTester
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.v2.runAndroidComposeUiTest
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.avoska.AppSettings
import app.avoska.AvoskaApp
import app.avoska.R
import app.avoska.syncthing.bridge.Bridge
import app.avoska.ui.AppNavigation
import app.avoska.ui.Screen
import app.avoska.ui.settings.SettingsScreen
import app.avoska.ui.settings.SettingsViewModel
import app.avoska.ui.theme.AvoskaTheme
import app.avoska.ui.files.FilesViewModel
import app.avoska.ui.files.FilesList
import app.avoska.ui.startStack
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.Request
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import java.io.File
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
class PairingRecoveryTest {
    @get:Rule val temporary = TemporaryFolder(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir)

    private val cache get() = StatusCache(File(temporary.root, "status.json"))
    private val home get() = File(temporary.root, "home")
    private val dataRoot get() = File(temporary.root, "folders")

    @Test
    fun coldStartRestoresTheNewPeerAfterSyncthingSavedItWithAnOldStatusCache() {
        val first = DemoData.HOME_PC_ID
        val second = DemoData.SCANNED_DEVICE_ID
        val phone = prepareSyncthing { configurePeer(it, first) }
        cache.save(CachedStatus(phone, listOf(Device(first, "First", connected = false)), emptyList()))
        val awaited = Pairing(File(temporary.root, "awaited-device.json"))
        awaited.save(Awaited(first, null))

        // The user navigated after journalling the intent. Syncthing wrote the second peer, then
        // the app process was interrupted before its status snapshot could replace the old cache.
        awaited.save(Awaited(second, true))
        prepareSyncthing { configurePeer(it, second, name = "Already saved", untrusted = true) }
        assertEquals(listOf(first), cache.load()?.devices?.map { it.id })

        withEngine { restarted ->
            assertEquals(Screen.ConnectFolder(second), startStack(restarted.status.value).last())
            restarted.setAppVisible(true)
            waitUntil("restored pairing is reconciled with the Syncthing configuration", 60_000) {
                val status = restarted.status.value
                status.devices.any { it.id == second } && Pairing(File(temporary.root, "awaited-device.json")).record == Awaited(second, null)
            }
            val device = restarted.status.value.devices.single { it.id == second }
            assertEquals("Already saved", device.name)
            assertTrue(device.untrusted)
            assertEquals(second, restarted.status.value.awaitedDeviceId)
        }
    }

    @Test
    fun restoredWaitOpensFilesWhenTheFirstAcceptedFolderWasMissingFromCache() =
        checkRestoredWait(offline = false)

    @Test
    fun restoredOfflineWaitOpensFilesAfterTurningSyncBackOn() =
        checkRestoredWait(offline = true)

    private fun checkRestoredWait(offline: Boolean) = withAppEngineOffline {
        val peer = DemoData.SCANNED_DEVICE_ID
        seedFolderMissingFromCache(cachedPeer = true)
        val allowStart = CountDownLatch(1)
        withEngine(process = delayStartUntil(allowStart)) { engine ->
            try {
                val initial = startStack(engine.status.value)
                assertEquals(Screen.ConnectFolder(peer), initial.last())
                val settings = AppSettings()
                settings.setOfflineMode(offline)
                engine.setOffline(offline)
                engine.setAppVisible(true)
                runAndroidComposeUiTest<ComponentActivity> {
                    val restore = StateRestorationTester(this)
                    restore.setContent {
                        LaunchedEffect(settings) {
                            settings.preferences.map { it.offlineMode }.distinctUntilChanged().collect(engine::setOffline)
                        }
                        AvoskaTheme { AppNavigation(engine, settings, initial, onExit = {}) }
                    }
                    val resources = checkNotNull(activity).resources
                    val wait = onNodeWithText(resources.getString(R.string.confirm_on_computer))
                    wait.assertIsDisplayed()
                    restore.emulateSaveAndRestore()
                    wait.assertIsDisplayed()
                    assertFalse(Bridge.running())
                    if (offline) onNodeWithText(resources.getString(R.string.turn_off)).performClick()
                    allowStart.countDown()
                    waitUntil(timeoutMillis = 60_000) { engine.status.value.folders.any { it.id == FOLDER } }
                    onNodeWithText(resources.getString(R.string.tab_all_files)).assertIsDisplayed()
                }
            } finally {
                allowStart.countDown()
            }
        }
    }

    @Test
    fun coldRecoveryKeepsTheEmptyDeviceIdFieldFocusedAndAddsABackArrow() = withAppEngineOffline {
        seedFolderMissingFromCache(cachedPeer = false)
        val allowStart = CountDownLatch(1)
        withEngine(process = delayStartUntil(allowStart)) { engine ->
            try {
                val initial = startStack(engine.status.value)
                assertEquals(listOf(Screen.AddDevice), initial)
                val settings = AppSettings()
                engine.setAppVisible(true)
                runAndroidComposeUiTest<ComponentActivity> {
                    setContent { AvoskaTheme { AppNavigation(engine, settings, initial, onExit = {}) } }
                    val resources = checkNotNull(activity).resources
                    val input = onNode(hasSetTextAction())
                    input.performClick().assertIsFocused()
                    assertFalse(Bridge.running())
                    allowStart.countDown()
                    waitUntil(timeoutMillis = 60_000) { engine.status.value.folders.any { it.id == FOLDER } }
                    val back = onNodeWithContentDescription(resources.getString(R.string.back))
                    back.assertIsDisplayed()
                    input.assertIsFocused().performTextInput(DemoData.HOME_PC_ID)
                    onNodeWithText(DemoData.HOME_PC_ID).assertIsDisplayed()
                    back.performClick()
                    onNodeWithText(resources.getString(R.string.tab_all_files)).assertIsDisplayed()
                }
            } finally {
                allowStart.countDown()
            }
        }
    }

    @Test
    fun useAnotherIdReturnsToTheFormAndRemovesTheDeviceAfterTheFirstBrowse() = withAppEngineOffline {
        val peer = DemoData.SCANNED_DEVICE_ID
        seedFolderMissingFromCache(cachedPeer = true)
        val allowStart = CountDownLatch(1)
        val allowBrowse = CountDownLatch(1)
        val delayed = delayStartUntil(allowStart)
        val process = object : SyncthingProcess by delayed {
            override fun globalTree(folderId: String): List<RemoteEntry> {
                check(allowBrowse.await(60, TimeUnit.SECONDS))
                return delayed.globalTree(folderId)
            }
        }
        withEngine(process = process) { engine ->
            try {
                val initial = startStack(engine.status.value)
                assertEquals(Screen.ConnectFolder(peer), initial.last())
                val settings = AppSettings()
                engine.setAppVisible(true)
                runAndroidComposeUiTest<ComponentActivity> {
                    setContent { AvoskaTheme { AppNavigation(engine, settings, initial, onExit = {}) } }
                    val resources = checkNotNull(activity).resources
                    val form = onNodeWithText(resources.getString(R.string.add_a_device))
                    onNodeWithText(resources.getString(R.string.use_another_id)).performClick()
                    form.assertIsDisplayed()
                    waitUntil(timeoutMillis = 10_000) { engine.status.value.awaitedDeviceId == null }
                    assertFalse(Bridge.running())

                    allowStart.countDown()
                    waitUntil(timeoutMillis = 60_000) { engine.status.value.folders.any { it.id == FOLDER } }
                    form.assertIsDisplayed()
                    onNodeWithContentDescription(resources.getString(R.string.back)).assertIsDisplayed()
                    assertEquals(ListSource.STARTING, engine.status.value.listSource)
                    assertTrue(runningConfig().devices.any { it.id == peer })

                    allowBrowse.countDown()
                    waitUntil(timeoutMillis = 60_000) { engine.status.value.devices.none { it.id == peer } }
                    assertFalse(runningConfig().devices.any { it.id == peer })
                    form.assertIsDisplayed()
                }
            } finally {
                allowStart.countDown()
                allowBrowse.countDown()
            }
        }
    }

    @Test
    fun restartReportsTheTrustConflictWhenAnUnsavedReAddRestoresTheTrustedRow() = runBlocking {
        val peer = DemoData.SCANNED_DEVICE_ID
        val directory = File(home, "config.xml")
        val backup = File(home, "original.xml")
        val record = File(temporary.root, "awaited-device.json")
        prepareSyncthing { configurePeer(it, peer, name = "Trusted computer") }
        try {
            withEngine { engine ->
                engine.setAppVisible(true)
                withTimeout(60_000) { engine.status.first { it.listSource == ListSource.LIVE } }
                assertTrue(directory.renameTo(backup))
                assertTrue(directory.mkdir())
                assertFalse(engine.removeDevice(peer))
                assertFalse(runningConfig().devices.any { it.id == peer })
                assertEquals(AddDeviceResult.Added, engine.addDevice(peer, untrusted = true))
                assertTrue(runningConfig().devices.single { it.id == peer }.untrusted)
                assertEquals(Awaited(peer, true), Pairing(record).record)
            }
        } finally {
            if (backup.exists()) {
                if (directory.exists()) assertTrue(directory.delete())
                assertTrue(backup.renameTo(directory))
            }
        }

        withEngine { restarted ->
            restarted.setAppVisible(true)
            val status = withTimeout(60_000) {
                restarted.status.first { it.recoveredPairingTrustConflict != null }
            }
            assertEquals(AddDeviceResult.TrustConflict(false), status.recoveredPairingTrustConflict)
            assertFalse(status.devices.single { it.id == peer }.untrusted)
            assertNull(Pairing(record).record)
            assertEquals(AddDeviceResult.TrustConflict(false), restarted.addDevice(peer, untrusted = true))
        }
    }

    private fun seedFolderMissingFromCache(cachedPeer: Boolean) {
        val peer = DemoData.SCANNED_DEVICE_ID
        val phone = prepareSyncthing { api ->
            configurePeer(api, peer)
            acceptNewFolder(api, FolderOffer(FOLDER, "Media", peer), File(dataRoot, folderDirName(FOLDER)), null) {}
        }
        val devices = if (cachedPeer) listOf(Device(peer, "Computer", connected = false)) else emptyList()
        cache.save(CachedStatus(phone, devices, emptyList()))
        if (cachedPeer) Pairing(File(temporary.root, "awaited-device.json")).save(Awaited(peer, null))
    }

    private fun delayStartUntil(allowStart: CountDownLatch) = object : SyncthingProcess by BridgeProcess {
        override fun start(home: File, networkJson: String, deviceName: String): SyncthingSession {
            check(allowStart.await(60, TimeUnit.SECONDS))
            return BridgeProcess.start(home, networkJson, deviceName)
        }
    }

    @Test
    fun anAppliedButUnsavedDeviceDeleteKeepsItsRetryTarget() = withAppEngineOffline {
        runBlocking { checkDeviceRemovalAndReAdd() }
    }

    private suspend fun CoroutineScope.checkDeviceRemovalAndReAdd() {
        val peer = DemoData.SCANNED_DEVICE_ID
        prepareSyncthing { api ->
            configurePeer(api, peer, name = "Computer")
            acceptNewFolder(api, FolderOffer(FOLDER, "Media", peer), File(dataRoot, folderDirName(FOLDER)), null) {}
        }
        withEngine { engine ->
            engine.setAppVisible(true)
            waitUntil("configured computer and folder are visible", 60_000) {
                engine.status.value.devices.any { it.id == peer } && engine.status.value.folders.any { it.id == FOLDER }
            }
            suspend fun failRemoval(remove: suspend () -> Unit, whileUnsaved: suspend () -> Unit = {}) {
                // Block Syncthing's config rename. Its running copy changes, but the prior file still
                // represents what would be read after a process death.
                val config = File(home, "config.xml")
                val backup = File(home, "original.xml")
                assertTrue(config.renameTo(backup))
                assertTrue(config.mkdir())
                try {
                    remove()
                    waitUntil("Settings retains the retry target after refreshing the missing device", 60_000) {
                        val status = engine.status.value
                        status.folders.singleOrNull { it.id == FOLDER }?.deviceCount == 0 &&
                            status.devices.any { it.id == peer } && peer in status.failedDeviceRemovals
                    }
                    assertFalse(runningConfig().devices.any { it.id == peer })
                    whileUnsaved()
                } finally {
                    assertTrue(config.delete())
                    assertTrue(backup.renameTo(config))
                }
            }

            val record = File(temporary.root, "awaited-device.json")
            val statuses = ConcurrentLinkedQueue<EngineStatus>()
            val collector = launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
                engine.status.collect { statuses.add(it) }
            }
            try {
                failRemoval(remove = { assertFalse(engine.removeDevice(peer)) }) {
                    assertEquals(AddDeviceResult.Added, engine.addDevice(peer))
                    assertEquals(Awaited(peer, false), Pairing(record).record)
                    assertTrue(runningConfig().devices.any { it.id == peer })
                    withTimeout(60_000) { engine.status.first { it.awaitedDeviceId == peer } }
                    val unsaved = engine.status.value
                    assertTrue(unsaved.devices.any { it.id == peer })
                    assertTrue(peer in unsaved.failedDeviceRemovals)
                }
                val saved = withTimeout(60_000) { engine.status.first { peer !in it.failedDeviceRemovals } }
                assertEquals(Awaited(peer, null), Pairing(record).record)
                val reAdd = statuses.toList().dropWhile { peer !in it.failedDeviceRemovals }
                assertTrue(reAdd.isNotEmpty())
                assertTrue((reAdd + saved).all { status -> status.devices.any { it.id == peer } })
                assertTrue(reAdd.dropWhile { peer in it.failedDeviceRemovals }.none { peer in it.failedDeviceRemovals })
            } finally {
                collector.cancel()
            }

            val name = engine.status.value.devices.single { it.id == peer }.let { it.name ?: peer.substringBefore('-') }
            val settings = AppSettings()
            runAndroidComposeUiTest<ComponentActivity> {
                setContent {
                    AvoskaTheme {
                        SettingsScreen(
                            viewModel { SettingsViewModel(engine, settings) },
                            onBack = {}, onAddDevice = {}, onSyncNetwork = {}, onNetworkServers = {},
                            onShowDeviceId = {}, onOpenSourceLicenses = {},
                        )
                    }
                }
                val resources = checkNotNull(activity).resources
                val retry = hasText(resources.getString(R.string.retry))
                onNodeWithText(name).performClick()
                onNode(retry).assertDoesNotExist()
                val remove = resources.getString(R.string.remove_device)
                val prompt = resources.getString(R.string.remove_device_confirm, name)
                onNodeWithText(remove).performClick()
                onNodeWithText(prompt).assertIsDisplayed()
                failRemoval(remove = {
                    val confirm = hasText(remove) and hasClickAction() and hasAnyAncestor(hasAnyDescendant(hasText(prompt)))
                    onNode(confirm).performClick()
                })
                val enabledRetry = retry and isEnabled()
                waitUntil(timeoutMillis = 10_000) { onAllNodes(enabledRetry).fetchSemanticsNodes().size == 1 }
                onNode(enabledRetry).performClick()
            }
            waitUntil("the idempotent retry clears the device but keeps its folder", 60_000) {
                val status = engine.status.value
                status.devices.none { it.id == peer } && peer !in status.failedDeviceRemovals &&
                    status.folders.any { it.id == FOLDER }
            }
        }
        prepareSyncthing { api ->
            assertFalse(parseConfig(api.get("rest", "config")).devices.any { it.id == peer })
        }
    }

    @Test
    fun removingTheAwaitedComputerOnlineWaitsForStartup() = runBlocking {
        val peer = DemoData.SCANNED_DEVICE_ID
        val phone = prepareSyncthing { configurePeer(it, peer) }
        val record = File(temporary.root, "awaited-device.json")
        Pairing(record).save(Awaited(peer, null))
        cache.save(CachedStatus(phone, listOf(Device(peer, "Computer", connected = false)), emptyList()))
        val allowStart = CountDownLatch(1)
        val starts = CountDownLatch(1)
        val delayed = object : SyncthingProcess by BridgeProcess {
            override fun start(home: File, networkJson: String, deviceName: String): SyncthingSession {
                starts.countDown()
                check(allowStart.await(20, TimeUnit.SECONDS))
                return BridgeProcess.start(home, networkJson, deviceName)
            }
        }
        withEngine(process = delayed) { engine ->
            engine.setAppVisible(true)
            assertTrue(starts.await(10, TimeUnit.SECONDS))
            val removal = async { engine.removeDevice(peer) }
            try {
                withTimeout(10_000) { engine.status.first { it.awaitedDeviceId == null } }
                assertFalse(removal.isCompleted)
                assertFalse(Bridge.running())
            } finally {
                allowStart.countDown()
            }
            assertTrue(withTimeout(30_000) { removal.await() })
            assertFalse(runningConfig().devices.any { it.id == peer })
        }
    }

    @Test
    fun coldOfflineCatalogueReadsAllocatedStagingAndKeepsUnknownDistinctFromZero() {
        val unread = "unread"
        val empty = "empty"
        cache.save(CachedStatus("phone", emptyList(), listOf(
            SharedFolder(FOLDER, "Media", 0), SharedFolder(unread, "Unread", 0), SharedFolder(empty, "Empty", 0),
        )))
        val staged = 256L * 1024 * 1024
        val process = object : SyncthingProcess by BridgeProcess {
            override fun stagedBytes(target: File): Long = when (target.name) {
                folderDirName(FOLDER) -> staged
                folderDirName(unread) -> throw IOException("unreadable staging")
                else -> 0
            }
        }
        withEngine(process = process) { engine ->
            engine.setOffline(true)
            waitUntil("offline staged size is read without a live session", 30_000) {
                val status = engine.status.value
                status.connection == Connection.Disabled && status.folders.find { it.id == FOLDER }?.localBytes == staged
            }
            assertEquals(0L, engine.status.value.folders.single { it.id == empty }.localBytes)
            assertNull(engine.status.value.folders.single { it.id == unread }.localBytes)
            assertFalse(Bridge.running())
        }
    }

    @Test
    fun offlineColdStartRemembersTheIndexWithoutClaimingTheRemoteListIsAvailable() = runBlocking {
        cache.save(CachedStatus(
            DemoData.THIS_DEVICE_ID, emptyList(), listOf(SharedFolder(FOLDER, "Media", 0)),
            indexedFolders = setOf(FOLDER),
        ))
        withEngine { engine ->
            engine.setOffline(true)
            val model = withContext(Dispatchers.Main) { FilesViewModel(engine, AppSettings(), FOLDER, dir = "") }
            try {
                val state = withTimeout(10_000) {
                    model.uiState.first { it.connection == Connection.Disabled && it.list == FilesList.Offline }
                }
                assertEquals(FilesList.Offline, state.list)
                assertNull(engine.fileList(FOLDER, "").first().listing)
            } finally {
                withContext(Dispatchers.Main) { model.viewModelScope.cancel() }
            }
        }
    }

    @Test
    fun removingAnIndexedFolderClearsItsReceiptBeforeTheSameIdIsAccepted() {
        val peer = DemoData.SCANNED_DEVICE_ID
        val offer = FolderOffer(FOLDER, "Media", peer)
        val phone = prepareSyncthing { api ->
            configurePeer(api, peer)
            val path = File(temporary.root, "original")
            assertTrue(File(path, ".stfolder").mkdirs())
            val defaults = api.get("rest", "config", "defaults", "folder")
            api.put(
                "rest", "config", "folders", FOLDER,
                body = newFolderConfig(defaults, offer, path.absolutePath).withUnpausedFolder(),
            )
        }
        cache.save(CachedStatus(
            phone, emptyList(), listOf(SharedFolder(FOLDER, "Media", 1, listOf(peer))),
            indexedFolders = setOf(FOLDER),
        ))
        val selection = SelectionStore(File(temporary.root, "selection.json"))
        val deletes = AtomicInteger()
        val sessions = AtomicInteger()
        val failConnections = AtomicBoolean()
        val failedConnections = AtomicBoolean()
        val intercept = restWithInterceptor { call ->
            val request = call.request()
            when {
                request.method == "DELETE" && request.url.encodedPath == "/rest/config/folders/$FOLDER" -> {
                    if (deletes.getAndIncrement() == 0) failure(request)
                    else call.proceed(request).also { failConnections.set(true) }
                }
                request.url.encodedPath == "/rest/system/connections" && failConnections.compareAndSet(true, false) -> {
                    failedConnections.set(true)
                    throw SocketTimeoutException("connections read immediately after recovery")
                }
                else -> call.proceed(request)
            }
        }
        withEngine(selection = selection, restApi = { session ->
            sessions.incrementAndGet()
            intercept(session)
        }) { engine ->
            engine.setAppVisible(true)
            waitUntil("the original folder has a browse and a remembered index", 60_000) {
                runBlocking { engine.fileList(FOLDER, "").first().listing == Listing.INDEXED }
            }
            assertTrue(engine.removeFolder(FOLDER))
            waitUntil("a failed DELETE leaves the folder hidden and journalled", 60_000) {
                val status = engine.status.value
                status.folders.none { it.id == FOLDER } && status.removalFailed && FOLDER in selection.folderRemovals()
            }
            assertTrue(FOLDER in cache.load()!!.indexedFolders)
            assertTrue(runningConfig().folders.any { it.id == FOLDER })
            engine.setOffline(true)
            waitUntil("Syncthing stops", 60_000) { !Bridge.running() && engine.status.value.connection == Connection.Disabled }
            engine.setOffline(false)
            waitUntil("a new session retries the removal and reconnects", 60_000) {
                sessions.get() >= 3 && engine.status.value.listSource == ListSource.LIVE &&
                    FOLDER !in selection.folderRemovals() && FOLDER !in cache.load()!!.indexedFolders
            }
            assertEquals(2, deletes.get())
            assertTrue(failedConnections.get())
            assertTrue(File(temporary.root, "original").isDirectory)

            runBlocking { assertTrue(engine.acceptFolder(offer)) }
            waitUntil("Syncthing browses the newly accepted folder", 60_000) {
                engine.status.value.folders.any { it.id == FOLDER } &&
                    runBlocking { engine.fileList(FOLDER, "").first().listing == Listing.UNCONFIRMED }
            }
            assertFalse(FOLDER in cache.load()!!.indexedFolders)
            assertNull(engine.status.value.folderConnections[FOLDER])
        }
    }

    @Test
    fun emptyFolderAndExistingSharesReturnAcceptanceFailuresUntilRetried() = runBlocking {
        val first = DemoData.HOME_PC_ID
        val second = DemoData.SCANNED_DEVICE_ID
        prepareSyncthing { api ->
            configurePeer(api, first)
            configurePeer(api, second)
        }
        val blockedIgnore = File(File(dataRoot, folderDirName(FOLDER)), ".stignore")
        assertTrue(blockedIgnore.mkdirs())
        val failingShare = AtomicInteger()
        val factory = restWithInterceptor { call ->
            val request = call.request()
            if (request.method == "PATCH" && request.url.encodedPath == "/rest/config/folders/$FOLDER") {
                val body = Buffer()
                checkNotNull(request.body).writeTo(body)
                val patch = Json.decodeFromString<JsonObject>(body.readUtf8())
                assertFalse("a plain accept never pauses the folder", patch["paused"]?.jsonPrimitive?.booleanOrNull == true)
                if (failingShare.compareAndSet(1, 0)) return@restWithInterceptor failure(request)
            }
            call.proceed(request)
        }
        withEngine(restApi = factory) { engine ->
            engine.setAppVisible(true)
            withTimeout(60_000) { engine.status.first { it.listSource == ListSource.LIVE } }
            val initial = FolderOffer(FOLDER, "Media", first)
            assertFalse(engine.acceptFolder(initial))
            assertTrue(engine.status.value.folders.none { it.id == FOLDER })
            assertTrue(blockedIgnore.delete())
            assertTrue(engine.acceptFolder(initial))
            withTimeout(60_000) { engine.status.first { it.folders.any { f -> f.id == FOLDER && first in f.deviceIds } } }

            val next = FolderOffer(FOLDER, "Media", second)
            failingShare.set(1)
            assertFalse(engine.acceptFolder(next))
            assertFalse(second in engine.status.value.folders.single { it.id == FOLDER }.deviceIds)
            assertTrue(engine.acceptFolder(next))
            withTimeout(60_000) { engine.status.first { it.folders.any { f -> f.id == FOLDER && second in f.deviceIds } } }
        }
    }

    @Test
    fun acceptingAnEncryptedCopyOfAnExistingFolderMarksItsOnlyOfferingPeerUntrusted() = runBlocking {
        val first = DemoData.HOME_PC_ID
        val second = DemoData.SCANNED_DEVICE_ID
        prepareSyncthing { api ->
            configurePeer(api, first)
            configurePeer(api, second)
        }
        withEngine { engine ->
            engine.setAppVisible(true)
            withTimeout(60_000) { engine.status.first { it.listSource == ListSource.LIVE } }
            assertTrue(engine.acceptFolder(FolderOffer(FOLDER, "Media", first)))
            val before = withTimeout(60_000) {
                engine.status.first { it.folders.any { folder -> folder.id == FOLDER && first in folder.deviceIds } }
            }
            assertFalse(before.devices.single { it.id == second }.untrusted)
            savePasswordForTrustedPeer(engine, first)

            val encrypted = FolderOffer(FOLDER, "Media", second, remoteEncrypted = true)
            assertTrue(engine.acceptFolder(encrypted, "fixture password"))
            val after = withTimeout(60_000) {
                engine.status.first { it.folders.any { folder -> folder.id == FOLDER && second in folder.deviceIds } }
            }
            val folder = after.folders.single { it.id == FOLDER }
            assertEquals(setOf(first, second), folder.deviceIds.toSet())
            assertEquals(setOf(first, second), folder.passwordDeviceIds)
            assertTrue(after.devices.single { it.id == second }.untrusted)
            assertFalse(after.devices.single { it.id == first }.untrusted)
        }
    }

    @Test
    fun droppedEncryptedShareResponseLeavesARecoverablePauseAcrossRestart() = runBlocking {
        val first = DemoData.HOME_PC_ID
        val second = DemoData.SCANNED_DEVICE_ID
        val folderPath = "/rest/config/folders/$FOLDER"
        val pending = File(dataRoot, "${folderDirName(FOLDER)}/.stfolder/avoska-pending-accept")
        val dropShareResponse = AtomicBoolean()
        prepareSyncthing { api ->
            configurePeer(api, first)
            configurePeer(api, second)
        }
        val interrupted = restWithInterceptor { call ->
            val request = call.request()
            when {
                request.method == "PATCH" && request.url.encodedPath == folderPath &&
                    dropShareResponse.compareAndSet(true, false) -> {
                    call.proceed(request).use { assertTrue(it.isSuccessful) }
                    throw SocketTimeoutException("the applied share PATCH response was dropped")
                }
                request.method == "PATCH" && request.url.encodedPath == "/rest/config/devices/$second" ->
                    failure(request) // Keep recovery for the next engine instance.
                else -> call.proceed(request)
            }
        }
        withEngine(restApi = interrupted) { engine ->
            engine.setAppVisible(true)
            withTimeout(60_000) { engine.status.first { it.listSource == ListSource.LIVE } }
            assertTrue(engine.acceptFolder(FolderOffer(FOLDER, "Media", first)))
            savePasswordForTrustedPeer(engine, first)
            dropShareResponse.set(true)
            assertFalse(engine.acceptFolder(FolderOffer(FOLDER, "Media", second, remoteEncrypted = true), "fixture password"))
            assertFalse(dropShareResponse.get())

            val stored = runningConfig()
            val folder = stored.folders.single { it.id == FOLDER }
            assertTrue(folder.paused)
            assertTrue(setOf(first, second).all { it in folder.deviceIds })
            assertEquals(setOf(first, second), folder.passwordDevices)
            assertFalse(stored.devices.single { it.id == second }.untrusted)
            assertEquals(second, pending.readText())
            val model = withContext(Dispatchers.Main) { FilesViewModel(engine, AppSettings(), FOLDER, dir = "") }
            try {
                withTimeout(60_000) { engine.fileList(FOLDER, "").first { it.acceptFailed } }
                withTimeout(10_000) { model.uiState.first { it.list == FilesList.Unavailable } }
            } finally {
                withContext(Dispatchers.Main) { model.viewModelScope.cancel() }
            }
        }

        val beforeResume = AtomicReference<ConfigSnapshot>()
        val restarted = restWithInterceptor { call ->
            val request = call.request()
            if (request.method == "PATCH" && request.url.encodedPath == folderPath) {
                beforeResume.set(runningConfig())
            }
            call.proceed(request)
        }
        withEngine(restApi = restarted) { engine ->
            engine.setAppVisible(true)
            waitUntil("the interrupted encrypted folder resumes and clears its marker", 60_000) {
                beforeResume.get() != null && !pending.exists() && !runningConfig().folders.single { it.id == FOLDER }.paused
            }
            val paused = checkNotNull(beforeResume.get())
            assertTrue(paused.folders.single { it.id == FOLDER }.paused)
            assertTrue(paused.devices.single { it.id == second }.untrusted)
            assertFalse(paused.devices.single { it.id == first }.untrusted)
            val recovered = runningConfig()
            assertTrue(setOf(first, second).all { it in recovered.folders.single { f -> f.id == FOLDER }.deviceIds })
            assertTrue(recovered.devices.single { it.id == second }.untrusted)
            assertFalse(recovered.devices.single { it.id == first }.untrusted)
            assertFalse(pending.exists())
        }
    }

    @Test
    fun aPartialRefreshAfterFailureBrowsesCachedFoldersBeforePublishingLive() = runBlocking {
        val peer = DemoData.SCANNED_DEVICE_ID
        val phone = prepareSyncthing { api ->
            configurePeer(api, peer)
            val path = File(temporary.root, "original")
            assertTrue(File(path, ".stfolder").mkdirs())
            val defaults = api.get("rest", "config", "defaults", "folder")
            api.put(
                "rest", "config", "folders", FOLDER,
                body = newFolderConfig(defaults, FolderOffer(FOLDER, "Media", peer), path.absolutePath).withUnpausedFolder(),
            )
        }
        cache.save(CachedStatus(phone, emptyList(), listOf(SharedFolder(FOLDER, "Media", 1, listOf(peer)))))
        val configReads = AtomicInteger()
        val browseReads = AtomicInteger()
        val canBrowse = CountDownLatch(1)
        val factory = restWithInterceptor { call ->
            val request = call.request()
            if (request.url.encodedPath == "/rest/config" && configReads.incrementAndGet() == 1) {
                failure(request)
            } else {
                call.proceed(request)
            }
        }
        val process = object : SyncthingProcess by BridgeProcess {
            override fun globalTree(folderId: String): List<RemoteEntry> {
                if (browseReads.incrementAndGet() == 1) throw IOException("test browse failure")
                check(canBrowse.await(30, TimeUnit.SECONDS))
                return BridgeProcess.globalTree(folderId)
            }
        }
        withEngine(process = process, restApi = factory) { engine ->
            engine.setAppVisible(true)
            try {
                waitUntil("the session retries the missing browse", 60_000) { browseReads.get() >= 2 }
                assertEquals(ListSource.FAILED, engine.status.value.listSource)
                assertNull(engine.fileList(FOLDER, "").first().listing)
            } finally {
                canBrowse.countDown()
            }
            withTimeout(60_000) { engine.status.first { it.listSource == ListSource.LIVE } }
            assertEquals(Listing.UNCONFIRMED, engine.fileList(FOLDER, "").first().listing)
        }
    }

    @Test
    fun localRowsStayUnknownUntilTheCatalogueFinishesRecovery() = runBlocking {
        cache.save(CachedStatus(DemoData.THIS_DEVICE_ID, emptyList(), listOf(SharedFolder(FOLDER, "Media", 0))))
        val selection = SelectionStore(File(temporary.root, "selection.json"))
        assertTrue(selection.beginRemoval(FOLDER, "discarded.mkv"))
        val recoveryEntered = CountDownLatch(1)
        val finishRecovery = CountDownLatch(1)
        val process = object : SyncthingProcess by BridgeProcess {
            override fun stagedFiles(target: File): List<StagedFile> {
                recoveryEntered.countDown()
                check(finishRecovery.await(30, TimeUnit.SECONDS))
                return emptyList()
            }
        }
        withEngine(process = process, selection = selection) { engine ->
            try {
                assertTrue(recoveryEntered.await(15, TimeUnit.SECONDS))
                assertNull(withTimeoutOrNull(500) { engine.fileList(FOLDER, "").first() })
            } finally {
                finishRecovery.countDown()
            }
            assertEquals(emptyList<Entry>(), withTimeout(15_000) { engine.fileList(FOLDER, "").first().onDevice })
        }
    }

    @Test
    fun retryStartsANewSessionAfterTheFirstStartFails() = runBlocking {
        val starts = AtomicInteger()
        val process = object : SyncthingProcess by BridgeProcess {
            override fun start(home: File, networkJson: String, deviceName: String): SyncthingSession {
                if (starts.incrementAndGet() == 1) throw IOException("test start failure")
                return BridgeProcess.start(home, networkJson, deviceName)
            }
        }
        withEngine(process = process) { engine ->
            engine.setAppVisible(true)
            withTimeout(60_000) { engine.status.first { it.connection is Connection.Failed } }
            assertEquals(AddDeviceResult.EngineUnavailable, engine.addDevice(DemoData.SCANNED_DEVICE_ID))
            engine.retryEngineStart()
            assertEquals(AddDeviceResult.Added, withTimeout(60_000) { engine.addDevice(DemoData.SCANNED_DEVICE_ID) })
            assertEquals(2, starts.get())
        }
    }

    private fun restWithInterceptor(interceptor: Interceptor): (SyncthingSession) -> RestApi {
        val client = OkHttpClient.Builder().addInterceptor(interceptor).build()
        return { RestApi(it, client) }
    }

    private fun failure(request: Request) = Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
        .code(500).message("Injected failure").body("test failure".toResponseBody()).build()

    private fun runningConfig(): ConfigSnapshot {
        val api = RestApi(SyncthingSession(Bridge.apiAddress(), Bridge.apiKey(), Bridge.deviceID()))
        return parseConfig(api.get("rest", "config"))
    }

    private fun savePasswordForTrustedPeer(engine: RestSyncEngine, deviceId: String) {
        engine.setFolderPassword(FOLDER, deviceId, "existing peer password")
        waitUntil("the existing peer's password is stored", 60_000) {
            deviceId in runningConfig().folders.single { it.id == FOLDER }.passwordDevices
        }
        assertFalse(runningConfig().devices.single { it.id == deviceId }.untrusted)
    }

    private fun configurePeer(api: RestApi, id: String, name: String = "", untrusted: Boolean = false) {
        val defaults = newDeviceConfig(api.get("rest", "config", "defaults", "device"), id)
        api.put("rest", "config", "devices", id, body = JsonObject(defaults.toMutableMap().apply {
            put("name", JsonPrimitive(name))
            put("untrusted", JsonPrimitive(untrusted))
        }))
    }

    private fun JsonObject.withUnpausedFolder() = JsonObject(toMutableMap().apply {
        put("paused", JsonPrimitive(false))
    })

    private fun prepareSyncthing(setup: (RestApi) -> Unit): String {
        waitUntil("any previous Syncthing session stops", 60_000) { !Bridge.running() }
        val session = BridgeProcess.start(home, NETWORK, "Test phone")
        try {
            val api = RestApi(session)
            waitUntil("the test REST API starts", 60_000) { runCatching { api.get("rest", "system", "ping") }.isSuccess }
            setup(api)
            return session.deviceId
        } finally {
            BridgeProcess.stop()
        }
    }

    /** A Compose test activity also wakes the app's process-lifecycle engine from AppStartTest. */
    private inline fun withAppEngineOffline(test: () -> Unit) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as AvoskaApp
        val container = app.container()
        val wasOffline = container.settings.preferences.value.offlineMode
        container.settings.setOfflineMode(true)
        try {
            waitUntil("the app's engine is offline", 60_000) {
                container.engine.status.value.connection == Connection.Disabled && !Bridge.running()
            }
            test()
        } finally {
            try {
                waitUntil("the Compose test activity leaves the foreground", 10_000) {
                    var visible = true
                    instrumentation.runOnMainSync {
                        visible = ProcessLifecycleOwner.get().lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
                    }
                    !visible
                }
            } finally {
                container.settings.setOfflineMode(wasOffline)
            }
        }
    }

    private inline fun withEngine(
        process: SyncthingProcess = BridgeProcess,
        selection: SelectionStore = SelectionStore(File(temporary.root, "selection.json")),
        noinline restApi: (SyncthingSession) -> RestApi = { RestApi(it) },
        test: (RestSyncEngine) -> Unit,
    ) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val engine = RestSyncEngine(
            scope, process, home, dataRoot,
            selection, cache,
            Catalogue(File(temporary.root, "catalogue.json"), File(temporary.root, "library")),
            MutableStateFlow(null),
            transferHost = object : TransferHost {
                override fun schedule(request: TransferRequest, estimatedBytes: Long) = false
                override fun enqueueUpdate(expediteRetry: Boolean) = Unit
                override fun resumeUpdate() = false
            },
            network = MutableStateFlow(NETWORK),
            deviceName = "Test phone",
            restApi = restApi,
        )
        try {
            test(engine)
        } finally {
            scope.cancel()
            waitUntil("test Syncthing stops", 60_000) { !Bridge.running() }
        }
    }

    private companion object {
        const val FOLDER = "test-media"
        const val NETWORK = """{"listenAddresses":["tcp://127.0.0.1:0"],"discoveryServers":[],"relayServers":[],"stunServers":[]}"""
    }
}
