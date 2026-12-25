package app.avoska.engine

import androidx.activity.ComponentActivity
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.StateRestorationTester
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDisplayed
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.v2.runAndroidComposeUiTest
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.lifecycle.viewModelScope
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.avoska.AppSettings
import app.avoska.AvoskaApp
import app.avoska.R
import app.avoska.syncthing.bridge.Bridge
import app.avoska.ui.AppNavigation
import app.avoska.ui.KeyboardClosed
import app.avoska.ui.Screen
import app.avoska.ui.theme.AvoskaTheme
import app.avoska.ui.common.formatSize
import app.avoska.ui.files.FilesViewModel
import app.avoska.ui.files.FilesList
import app.avoska.ui.startStack
import app.avoska.ui.settings.FolderPasswordViewModel
import app.avoska.ui.settings.PasswordFormOperation
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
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
import org.junit.ClassRule
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestRule
import org.junit.rules.TemporaryFolder
import org.junit.runners.model.Statement
import org.junit.runner.RunWith
import java.io.File
import java.io.IOException
import java.net.SocketTimeoutException
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
class PairingRecoveryTest {
    @get:Rule val temporary = TemporaryFolder(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir)

    private val cache get() = StatusCache(File(temporary.root, "status.json"))
    private val home get() = File(temporary.root, "home")
    private val dataRoot get() = File(temporary.root, "folders")

    /** Sessions started by the engines of [withEngine]. */
    private val sessions = AtomicInteger()

    /** A changed folder password goes to the computers in a new session: [sessions] counts it, and its REST API answers. */
    private fun awaitSession(count: Int) {
        waitUntil("session $count runs", 60_000) { sessions.get() >= count && runCatching { runningConfig() }.isSuccess }
        assertEquals(count, sessions.get())
    }

    @Test
    fun coldStartShowsTheDevicesSyncthingLoadedOverAnOldCache() = runBlocking {
        val stale = DemoData.HOME_PC_ID
        val current = DemoData.SCANNED_DEVICE_ID
        val phone = prepareSyncthing { configurePeer(it, current, name = "Saved computer", untrusted = true) }
        cache.save(CachedStatus(phone, listOf(Device(stale, "Old computer", connected = false)), emptyList()))
        withEngine { engine ->
            assertEquals(listOf(stale), engine.status.value.devices.map { it.id })
            engine.setAppVisible(true)
            val live = withTimeout(60_000) { engine.status.first { it.listSource == ListSource.LIVE } }
            val computer = live.devices.single()
            assertEquals(current, computer.id)
            assertEquals("Saved computer", computer.name)
            assertTrue(computer.untrusted)
        }
    }

    /** Your computers restored before Syncthing's configuration is read stays until it is. */
    @Test
    fun restoredComputersOpenFilesWhenTheFirstAcceptedFolderWasMissingFromCache() =
        checkRestoredComputers(offline = false)

    @Test
    fun restoredOfflineComputersOpenFilesAfterTurningSyncBackOn() =
        checkRestoredComputers(offline = true)

    private fun checkRestoredComputers(offline: Boolean) {
        val peer = DemoData.SCANNED_DEVICE_ID
        seedFolderMissingFromCache(cachedPeer = true)
        val allowStart = CountDownLatch(1)
        withEngine(process = delayStartUntil(allowStart)) { engine ->
            try {
                val initial = startStack(engine.status.value)
                assertEquals(listOf(Screen.Computers), initial)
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
                    val computers = onNodeWithText(resources.getString(R.string.computers_title))
                    computers.assertIsDisplayed()
                    restore.emulateSaveAndRestore()
                    computers.assertIsDisplayed()
                    onNodeWithText(resources.getString(R.string.waiting_for_computers)).assertIsNotEnabled()
                    assertFalse(Bridge.running())
                    if (offline) onNodeWithText(resources.getString(R.string.turn_off)).performClick()
                    allowStart.countDown()
                    val files = onNodeWithText(resources.getString(R.string.tab_all_files))
                    waitUntil(timeoutMillis = 60_000) { files.isDisplayed() }
                    assertTrue(runningConfig().devices.any { it.id == peer })
                }
            } finally {
                allowStart.countDown()
            }
        }
    }

    @Test
    fun coldRecoveryKeepsTheDeviceIdFieldFocusedUntilTheLoadedFolderOpensFiles() {
        seedFolderMissingFromCache(cachedPeer = false)
        val allowStart = CountDownLatch(1)
        withEngine(process = delayStartUntil(allowStart)) { engine ->
            try {
                val initial = startStack(engine.status.value)
                assertEquals(listOf(Screen.Computers), initial)
                val settings = AppSettings()
                engine.setAppVisible(true)
                runAndroidComposeUiTest<ComponentActivity> {
                    setContent { AvoskaTheme { AppNavigation(engine, settings, initial, onExit = {}) } }
                    val resources = checkNotNull(activity).resources
                    val input = onNode(hasSetTextAction())
                    input.performClick().assertIsFocused()
                    assertFalse(Bridge.running())
                    input.performTextInput(DemoData.HOME_PC_ID)
                    // The keyboard opens late and scrolls the field out of view for a few frames; check its text.
                    input.assert(hasText(DemoData.HOME_PC_ID))
                    input.assertIsFocused()
                    allowStart.countDown()
                    // The folder Syncthing loads is configured, so Files replaces the form.
                    val files = onNodeWithText(resources.getString(R.string.tab_all_files))
                    waitUntil(timeoutMillis = 60_000) { files.isDisplayed() }
                    onNodeWithContentDescription(resources.getString(R.string.back)).assertDoesNotExist()
                }
            } finally {
                allowStart.countDown()
            }
        }
    }

    @Test
    fun yourComputersReturnsToTheFirstScreenWhenTheComputerIsRemoved() {
        val peer = DemoData.SCANNED_DEVICE_ID
        val phone = prepareSyncthing { configurePeer(it, peer, name = "Computer") }
        cache.save(CachedStatus(phone, listOf(Device(peer, "Computer", connected = false)), emptyList()))
        val allowStart = CountDownLatch(1)
        withEngine(process = delayStartUntil(allowStart)) { engine ->
            try {
                val settings = AppSettings()
                val initial = startStack(engine.status.value)
                assertEquals(listOf(Screen.Computers), initial)
                engine.setAppVisible(true)
                runAndroidComposeUiTest<ComponentActivity> {
                    setContent { AvoskaTheme { AppNavigation(engine, settings, initial, onExit = {}) } }
                    val resources = checkNotNull(activity).resources
                    allowStart.countDown()
                    val remove = onNodeWithContentDescription(resources.getString(R.string.remove_named, "Computer"))
                    waitUntil(timeoutMillis = 60_000) { engine.status.value.listSource == ListSource.LIVE }
                    remove.performScrollTo().performClick()
                    val form = hasText(resources.getString(R.string.add_a_device))
                    waitUntil(timeoutMillis = 60_000) { onAllNodes(form).fetchSemanticsNodes().isNotEmpty() }
                    onNode(form).assertIsDisplayed()
                    assertFalse(runningConfig().devices.any { it.id == peer })
                }
            } finally {
                allowStart.countDown()
            }
        }
    }

    @Test
    fun unsavedDeleteAndUntrustedAddDoNotChangeTheTrustedDeviceAfterRestart() = runBlocking {
        val peer = DemoData.SCANNED_DEVICE_ID
        val config = File(home, "config.xml")
        val backup = File(home, "original.xml")
        prepareSyncthing { configurePeer(it, peer, name = "Trusted computer") }
        try {
            withEngine { engine ->
                engine.setAppVisible(true)
                withTimeout(60_000) { engine.status.first { it.listSource == ListSource.LIVE } }
                assertTrue(config.renameTo(backup))
                assertTrue(config.mkdir())
                assertFalse(engine.removeDevice(peer))
                assertFalse(runningConfig().devices.any { it.id == peer })
                repeat(2) { assertEquals(AddDeviceResult.Failed, engine.addDevice(peer, untrusted = true)) }
                assertTrue(runningConfig().devices.single { it.id == peer }.untrusted)
            }
        } finally {
            if (backup.exists()) {
                if (config.exists()) assertTrue(config.delete())
                assertTrue(backup.renameTo(config))
            }
        }
        withEngine { restarted ->
            restarted.setAppVisible(true)
            val status = withTimeout(60_000) { restarted.status.first { it.listSource == ListSource.LIVE } }
            assertFalse(status.devices.single { it.id == peer }.untrusted)
            assertEquals(AddDeviceResult.TrustConflict(false), restarted.addDevice(peer, untrusted = true))
            assertFalse(File(temporary.root, "awaited-device.json").exists())
        }
    }

    @Test
    fun encryptedOfferOpensAfterUnpauseAndLaterDeviceFailuresStillWarnOnFiles() = runBlocking {
        val peer = DemoData.SCANNED_DEVICE_ID
        val other = "other-encrypted-share"
        prepareSyncthing { api ->
            configurePeer(api, peer, name = "Office PC")
            acceptNewFolder(api, FolderOffer(other, "Other share", peer), File(dataRoot, folderDirName(other)), "other fixture entry")
        }
        val events = PasswordEvents(peer)
        val unpause = CountDownLatch(1)
        val release = CountDownLatch(1)
        val factory = restWithInterceptor { call ->
            val request = call.request()
            when (request.url.encodedPath) {
                "/rest/events" -> events.response(call)
                "/rest/cluster/pending/folders" -> eventResponse(
                    request, """{"$FOLDER":{"offeredBy":{"$peer":{"label":"Media","remoteEncrypted":true}}}}""",
                )
                else -> {
                    if (request.method == "PATCH" && request.url.encodedPath == "/rest/config/folders/$FOLDER" &&
                        passwordPatch(request)["paused"]?.jsonPrimitive?.booleanOrNull == false
                    ) {
                        unpause.countDown()
                        check(release.await(45, TimeUnit.SECONDS)) { "held unpause was never released" }
                    }
                    call.proceed(request)
                }
            }
        }
        withEngine(restApi = factory) { engine ->
            engine.setAppVisible(true)
            withTimeout(60_000) { engine.status.first { it.pendingOffers.any { offer -> offer.folderId == FOLDER } } }
            try {
                runAndroidComposeUiTest<ComponentActivity> {
                    val resources = checkNotNull(activity).resources
                    val stack = listOf(Screen.Files(other), Screen.FolderPassword(FOLDER, peer, forOffer = true))
                    val settings = AppSettings()
                    setContent { KeyboardClosed { AvoskaTheme { AppNavigation(engine, settings, stack, onExit = {}) } } }
                    onNode(hasSetTextAction()).performTextReplacement("offer fixture entry")
                    onNodeWithText(resources.getString(R.string.accept)).performClick()
                    waitUntil(timeoutMillis = 15_000) { unpause.count == 0L }
                    assertTrue(runningConfig().folders.single { it.id == FOLDER }.paused)
                    events.confirm(40)
                    waitUntil(timeoutMillis = 10_000) { events.polledSince.get() >= 40 }
                    onNodeWithText(resources.getString(R.string.folder_password_saving)).assertIsDisplayed()
                    onNodeWithText(resources.getString(R.string.tab_all_files)).assertDoesNotExist()
                    release.countDown()

                    val files = hasText(resources.getString(R.string.tab_all_files))
                    waitUntil(timeoutMillis = 30_000) { onAllNodes(files).fetchSemanticsNodes().isNotEmpty() }
                    onNodeWithText("Media").assertIsDisplayed()
                    onNodeWithText("Password accepted").assertDoesNotExist()
                    awaitSession(2)
                    events.confirm(41)
                    events.reject(43, "remote expects to exchange encrypted data, but is configured for plain data")
                    val warning = resources.getString(R.string.password_banner, "Office PC", resources.getString(R.string.password_problem_required))
                    waitUntil(timeoutMillis = 20_000) {
                        onAllNodes(hasText(warning)).fetchSemanticsNodes().isNotEmpty()
                    }
                    onNodeWithText(warning).assertIsDisplayed()
                    onNodeWithContentDescription(resources.getString(R.string.back)).performClick()
                    onNodeWithText(resources.getString(R.string.app_name)).assertIsDisplayed()
                    onNodeWithText("Media").assertIsDisplayed()
                    onNodeWithText(resources.getString(R.string.folder_password)).assertDoesNotExist()
                }
            } finally {
                release.countDown()
            }
        }
    }

    @Test
    fun identicalSavesUseHttpEvenAsTheDeviceWarningAppearsAndClears() = runBlocking {
        val peer = DemoData.SCANNED_DEVICE_ID
        seedPasswordShare(peer)
        val events = PasswordEvents(peer)
        val factory = restWithInterceptor { call ->
            val request = call.request()
            if (request.url.encodedPath == "/rest/events") events.response(call) else call.proceed(request)
        }
        withEngine(restApi = factory) { engine ->
            engine.setAppVisible(true)
            withTimeout(60_000) { engine.status.first { it.listSource == ListSource.LIVE } }
            val model = withContext(Dispatchers.Main) { FolderPasswordViewModel(engine, FOLDER, peer, forOffer = false) }
            suspend fun save() {
                withContext(Dispatchers.Main) {
                    model.onPassword(FOLDER, "same fixture entry")
                    assertTrue(model.save())
                }
                withTimeout(15_000) { model.uiState.first { it.operation == PasswordFormOperation.SAVED && it.password.isEmpty() } }
            }
            try {
                events.confirm(40)
                waitUntil("initial peer confirmation reduced", 10_000) { events.polledSince.get() >= 40 }
                save()
                awaitSession(2)
                events.confirm(41)
                events.reject(43)
                withTimeout(15_000) { engine.status.first { state -> state.devices.any { it.id == peer && it.password == PasswordCheck.WRONG } } }
                save()
                assertEquals(PasswordCheck.WRONG, engine.status.value.devices.single { it.id == peer }.password)
                events.confirm(45)
                withTimeout(15_000) { engine.status.first { state -> state.devices.any { it.id == peer && it.password == null } } }
                save()
                assertNull(engine.status.value.devices.single { it.id == peer }.password)
                assertEquals("a save that changes nothing keeps the session", 2, sessions.get())
            } finally {
                withContext(Dispatchers.Main) { model.viewModelScope.cancel() }
            }
        }
    }

    @Test
    fun identicalRetryPersistsTheOldPasswordAfterAnUnappliedWrite() = retryRunningPassword(applied = false)

    @Test
    fun identicalRetryPersistsTheNewPasswordAfterAFailedDiskSave() = retryRunningPassword(applied = true)

    private fun retryRunningPassword(applied: Boolean) = runBlocking {
        val peer = DemoData.SCANNED_DEVICE_ID
        seedPasswordShare(peer)
        val config = File(home, "config.xml")
        val backup = File(home, "before-password.xml")
        val emptyPatches = AtomicInteger()
        val rejectWrite = AtomicBoolean()
        val oldValue = "initial fixture entry"
        val newValue = "replacement fixture entry"
        val running = if (applied) newValue else oldValue
        val factory = restWithInterceptor { call ->
            val request = call.request()
            if (request.method == "PATCH" && request.url.encodedPath == "/rest/config/folders/$FOLDER") {
                if (passwordPatch(request).isEmpty()) emptyPatches.incrementAndGet()
                if (rejectWrite.compareAndSet(true, false)) return@restWithInterceptor failure(request)
            }
            call.proceed(request)
        }
        withEngine(restApi = factory) { engine ->
            engine.setAppVisible(true)
            withTimeout(60_000) { engine.status.first { it.listSource == ListSource.LIVE } }
            assertTrue(engine.setFolderPassword(FOLDER, peer, oldValue).await())
            awaitSession(2)
            if (applied) assertTrue(config.renameTo(backup)) else rejectWrite.set(true)
            try {
                if (applied) assertTrue(config.mkdir())
                assertFalse(engine.setFolderPassword(FOLDER, peer, newValue).await())
                assertTrue(runningPasswordMatches(peer, running))
                if (applied) {
                    assertFalse(engine.setFolderPassword(FOLDER, peer, running).await())
                    assertEquals(1, emptyPatches.get())
                }
            } finally {
                if (applied) {
                    if (config.isDirectory) assertTrue(config.delete())
                    assertTrue(backup.renameTo(config))
                }
            }
            assertTrue(engine.setFolderPassword(FOLDER, peer, running).await())
            assertEquals(if (applied) 2 else 1, emptyPatches.get())
            awaitSession(3)
            assertTrue(runningPasswordMatches(peer, running))
        }
        withEngine { engine ->
            engine.setAppVisible(true)
            withTimeout(60_000) { engine.status.first { it.listSource == ListSource.LIVE } }
            assertTrue(runningPasswordMatches(peer, running))
        }
    }

    @Test
    fun aReadFailureAfterThePasswordPatchDoesNotChangeTheSaveReceipt() = runBlocking {
        val peer = DemoData.SCANNED_DEVICE_ID
        seedPasswordShare(peer)
        val saved = AtomicBoolean()
        val rejectedRead = CountDownLatch(1)
        val factory = restWithInterceptor { call ->
            val request = call.request()
            if (saved.get() && request.url.encodedPath == "/rest/config" && request.method == "GET") {
                rejectedRead.countDown()
                return@restWithInterceptor failure(request)
            }
            call.proceed(request).also { response ->
                if (request.method == "PATCH" && request.url.encodedPath == "/rest/config/folders/$FOLDER" && response.code == 200) {
                    saved.set(true)
                }
            }
        }
        withEngine(restApi = factory) { engine ->
            engine.setAppVisible(true)
            withTimeout(60_000) { engine.status.first { it.listSource == ListSource.LIVE } }
            assertTrue(engine.setFolderPassword(FOLDER, peer, "saved fixture entry").await())
            assertTrue(rejectedRead.await(15, TimeUnit.SECONDS))
        }
    }

    private fun passwordPatch(request: Request): JsonObject {
        val body = Buffer()
        checkNotNull(request.body).writeTo(body)
        return Json.decodeFromString(body.readUtf8())
    }

    private fun runningPasswordMatches(peer: String, expected: String): Boolean {
        val api = RestApi(SyncthingSession(Bridge.apiAddress(), Bridge.apiKey(), Bridge.deviceID()))
        return api.get("rest", "config", "folders", FOLDER).jsonObject.getValue("devices").jsonArray
            .map { it.jsonObject }.first { it["deviceID"]?.jsonPrimitive?.content == peer }
            .getValue("encryptionPassword").jsonPrimitive.content == expected
    }

    private inner class PasswordEvents(private val peer: String) {
        val polledSince = AtomicLong()
        private val events = LinkedBlockingDeque<String>()

        fun response(call: Interceptor.Chain): Response {
            val request = call.request()
            polledSince.set(checkNotNull(request.url.queryParameter("since")).toLong())
            // One wait at a time: that of a session that ended can still take the first events of the
            // next one. It puts them back before the next one reads, so they stay in order.
            val batch = synchronized(events) {
                val taken = events.poll(1, TimeUnit.SECONDS)
                if (taken != null && call.call().isCanceled()) events.addFirst(taken)
                taken
            }
            return eventResponse(request, batch ?: "[]")
        }

        fun confirm(id: Long, computer: String = peer) {
            events.add("""[{"id":${id - 1},"type":"DeviceConnected","data":{"id":"$computer"}},
                {"id":$id,"type":"ClusterConfigReceived","data":{"device":"$computer"}}]""")
        }

        fun reject(id: Long, text: String = "different encryption passwords used") {
            events.add("""[{"id":${id - 1},"type":"Failure","data":"$text"},
                {"id":$id,"type":"DeviceDisconnected","data":{"id":"$peer"}}]""")
        }
    }

    @Test
    fun offlinePasswordSaveSurvivesLeavingTheFormAndWritesOnce() = runBlocking {
        val peer = DemoData.SCANNED_DEVICE_ID
        seedPasswordShare(peer)
        val writes = AtomicInteger()
        val factory = restWithInterceptor { call ->
            val request = call.request()
            if (request.method == "PATCH" && request.url.encodedPath == "/rest/config/folders/$FOLDER") {
                writes.incrementAndGet()
            }
            call.proceed(request)
        }
        withEngine(restApi = factory) { engine ->
            engine.setAppVisible(true)
            withTimeout(60_000) { engine.status.first { it.listSource == ListSource.LIVE } }
            engine.setOffline(true)
            withTimeout(30_000) { engine.status.first { it.connection == Connection.Disabled } }
            waitUntil("the offline session stops", 30_000) { !Bridge.running() }
            withContext(Dispatchers.Main) {
                val model = FolderPasswordViewModel(engine, FOLDER, peer, forOffer = false)
                model.onPassword(FOLDER, "new test password")
                assertTrue(model.save())
                model.viewModelScope.cancel()
            }
            assertEquals(0, writes.get())
            engine.setOffline(false)
            withTimeout(60_000) {
                engine.status.first { it.folders.any { folder -> folder.id == FOLDER && peer in folder.passwordDeviceIds } }
            }
            assertEquals(1, writes.get())
        }
    }

    @Test
    fun aQueuedPasswordEditCannotRestoreARevokedShare() = runBlocking {
        val peer = DemoData.SCANNED_DEVICE_ID
        seedPasswordShare(peer)
        val patches = AtomicInteger()
        val factory = restWithInterceptor { call ->
            val request = call.request()
            if (request.method == "PATCH" && request.url.encodedPath == "/rest/config/folders/$FOLDER") {
                patches.incrementAndGet()
            }
            call.proceed(request)
        }
        withEngine(restApi = factory) { engine ->
            engine.setAppVisible(true)
            withTimeout(60_000) { engine.status.first { it.listSource == ListSource.LIVE } }
            val model = withContext(Dispatchers.Main) { FolderPasswordViewModel(engine, FOLDER, peer, forOffer = false) }
            try {
                withContext(Dispatchers.Main) { model.onPassword(FOLDER, "queued fixture entry") }
                engine.setOffline(true)
                withTimeout(30_000) { engine.status.first { it.connection == Connection.Disabled } }
                waitUntil("the original session stops", 30_000) { !Bridge.running() }
                withContext(Dispatchers.Main) { assertTrue(model.save()) }
                val receipt = checkNotNull(engine.activeFolderPasswordWrite(FOLDER, peer))

                prepareSyncthing { rest ->
                    val folder = rest.get("rest", "config", "folders", FOLDER).jsonObject
                    val remaining = folder.getValue("devices").jsonArray.filterNot {
                        it.jsonObject["deviceID"]?.jsonPrimitive?.content == peer
                    }
                    rest.patch(
                        "rest", "config", "folders", FOLDER,
                        body = JsonObject(mapOf("devices" to JsonArray(remaining))),
                    )
                }
                engine.setOffline(false)
                assertFalse(withTimeout(60_000) { receipt.await() })
                withTimeout(60_000) { engine.status.first { state ->
                    state.listSource == ListSource.LIVE && state.folders.any { it.id == FOLDER && peer !in it.deviceIds }
                } }
                assertEquals(0, patches.get())
                val config = runningConfig()
                assertTrue(config.devices.any { it.id == peer })
                assertFalse(peer in config.folders.single { it.id == FOLDER }.deviceIds)
            } finally {
                withContext(Dispatchers.Main) { model.viewModelScope.cancel() }
            }
        }
    }

    private fun seedPasswordShare(peer: String) {
        prepareSyncthing { api ->
            configurePeer(api, peer)
            acceptNewFolder(api, FolderOffer(FOLDER, "Media", peer), File(dataRoot, folderDirName(FOLDER)), null)
        }
    }

    private fun seedFolderMissingFromCache(cachedPeer: Boolean) {
        val peer = DemoData.SCANNED_DEVICE_ID
        val phone = prepareSyncthing { api ->
            configurePeer(api, peer)
            acceptNewFolder(api, FolderOffer(FOLDER, "Media", peer), File(dataRoot, folderDirName(FOLDER)), null)
        }
        val devices = if (cachedPeer) listOf(Device(peer, "Computer", connected = false)) else emptyList()
        cache.save(CachedStatus(phone, devices, emptyList()))
    }

    private fun delayStartUntil(allowStart: CountDownLatch) = object : SyncthingProcess by BridgeProcess {
        override fun start(home: File, networkJson: String, deviceName: String): SyncthingSession {
            check(allowStart.await(60, TimeUnit.SECONDS))
            return BridgeProcess.start(home, networkJson, deviceName)
        }
    }

    @Test
    fun unsavedDeleteReportsFailureAndPublishesTheRunningConfig() = runBlocking<Unit> {
        val peer = DemoData.SCANNED_DEVICE_ID
        prepareSyncthing { configurePeer(it, peer) }
        withEngine { engine ->
            engine.setAppVisible(true)
            withTimeout(60_000) { engine.status.first { it.listSource == ListSource.LIVE } }
            val config = File(home, "config.xml")
            val backup = File(home, "original.xml")
            assertTrue(config.renameTo(backup))
            assertTrue(config.mkdir())
            try {
                assertFalse(engine.removeDevice(peer))
                assertFalse(runningConfig().devices.any { it.id == peer })
                withTimeout(60_000) { engine.status.first { status -> status.devices.none { it.id == peer } } }
            } finally {
                assertTrue(config.delete())
                assertTrue(backup.renameTo(config))
            }
            assertTrue(engine.removeDevice(peer))
        }
        prepareSyncthing { api ->
            assertFalse(parseConfig(api.get("rest", "config")).devices.any { it.id == peer })
        }
    }

    @Test
    fun removalWithoutASessionReturnsImmediately() = runBlocking {
        withEngine { engine ->
            assertFalse(withTimeout(1_000) { engine.removeDevice(DemoData.SCANNED_DEVICE_ID) })
        }
    }

    @Test
    fun offlineFolderSheetAndConfirmationCountAPublishedCopyWithoutACatalogueRow() {
        cache.save(CachedStatus("phone", emptyList(), listOf(SharedFolder(FOLDER, "Media", 0))))
        val selection = SelectionStore(File(temporary.root, "selection.json"))
        val copy = File(File(temporary.root, "library/${folderDirName(FOLDER)}"), "video.mkv")
        assertTrue(copy.parentFile!!.mkdirs())
        copy.writeBytes(ByteArray(MB.toInt()))
        selection.set(FOLDER, copy.name, true)
        val process = object : SyncthingProcess by BridgeProcess {
            override fun stagedBytes(target: File): Long = MB
        }
        withEngine(process = process, selection = selection) { engine ->
            engine.setOffline(true)
            runBlocking { withTimeout(60_000) { engine.fileList(FOLDER, "").first() } }
            assertTrue(copy.isFile)
            runAndroidComposeUiTest<ComponentActivity> {
                setContent {
                    AvoskaTheme {
                        AppNavigation(engine, AppSettings(), listOf(Screen.Files(FOLDER), Screen.Settings), onExit = {})
                    }
                }
                val resources = checkNotNull(activity).resources
                onNodeWithText("Media").performClick()
                val size = formatSize(2 * MB)
                val details = hasText(resources.getString(R.string.folder_local_size, size))
                waitUntil(timeoutMillis = 10_000) { onAllNodes(details).fetchSemanticsNodes().isNotEmpty() }
                onNode(details).assertIsDisplayed()

                onNodeWithText(resources.getString(R.string.remove_folder)).performClick()
                onNodeWithText(resources.getString(R.string.remove_folder_confirm, "Media", size)).assertIsDisplayed()
            }
        }
    }

    @Test
    fun openRemovalConfirmationUpdatesWhenADownloadFinishes() {
        val peer = DemoData.SCANNED_DEVICE_ID
        val name = "video.mkv"
        val ref = FileRef(FOLDER, name)
        val modTime = "2026-01-01T00:00:00Z"
        val identity = FileIdentity(name, MB, modTime, "version", "hash")
        val allowPublication = AtomicBoolean()
        val published = AtomicBoolean()
        val selection = SelectionStore(File(temporary.root, "selection.json"))
        selection.set(FOLDER, name, true)
        prepareSyncthing { api ->
            configurePeer(api, peer)
            acceptNewFolder(api, FolderOffer(FOLDER, "Media", peer), File(dataRoot, folderDirName(FOLDER)), null)
        }
        val process = object : SyncthingProcess by BridgeProcess {
            override fun readIndex(folderId: String, known: String?) =
                RemoteIndex("one file", listOf(RemoteEntry(name, false, MB, identity.modifiedMillis))).takeUnless { it.revision == known }

            override fun globalFiles(folderId: String, names: List<String>) =
                names.map { IndexedFile(it, IndexState.FILE, identity) }

            override fun startDownload(folderId: String, names: List<String>, target: File) = "gated-download"
            override fun downloadProgress(id: String): TransferProgress {
                if (!allowPublication.get()) return TransferProgress("running", files = emptyList())
                if (published.compareAndSet(false, true)) {
                    val copy = File(File(temporary.root, "library/${folderDirName(FOLDER)}"), name)
                    check(copy.parentFile!!.mkdirs() || copy.parentFile!!.isDirectory)
                    copy.writeBytes(ByteArray(MB.toInt()))
                }
                return TransferProgress("completed", files = listOf(TransferFileProgress(name, MB, MB, true, "hash", modTime, "version")))
            }

            override fun cancelDownload(id: String) = Unit
        }
        val api = restWithInterceptor { call ->
            val request = call.request()
            if (request.url.encodedPath != "/rest/system/connections") return@restWithInterceptor call.proceed(request)
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body("""{"connections":{"$peer":{"connected":true}}}""".toResponseBody()).build()
        }
        withEngine(process = process, selection = selection, restApi = api) { engine ->
            engine.setAppVisible(true)
            runBlocking { withTimeout(60_000) { engine.status.first { it.listSource == ListSource.LIVE } } }
            runBlocking {
                val begin = CompletableDeferred<Unit>()
                val transfer = async(Dispatchers.Default) {
                    begin.await()
                    engine.transfers.run(TransferRequest(SyncKind.SINGLE_DOWNLOAD, listOf(ref)))
                }
                try {
                    val settings = AppSettings()
                    runAndroidComposeUiTest<ComponentActivity> {
                        setContent {
                            AvoskaTheme {
                                AppNavigation(engine, settings, listOf(Screen.Files(FOLDER), Screen.Settings), onExit = {})
                            }
                        }
                        val resources = checkNotNull(activity).resources
                        onNodeWithText("Media").performClick()
                        onNodeWithText(resources.getString(R.string.remove_folder)).performClick()
                        val empty = hasText(resources.getString(R.string.remove_folder_confirm_empty, "Media"))
                        waitUntil(timeoutMillis = 10_000) { onAllNodes(empty).fetchSemanticsNodes().isNotEmpty() }
                        onNode(empty).assertIsDisplayed()

                        begin.complete(Unit)
                        val unknown = hasText(resources.getString(R.string.remove_folder_confirm_unknown, "Media"))
                        waitUntil(timeoutMillis = 15_000) {
                            ref in engine.transfers.state.value.active && onAllNodes(unknown).fetchSemanticsNodes().isNotEmpty()
                        }
                        onNode(unknown).assertIsDisplayed()

                        allowPublication.set(true)
                        val updated = hasText(resources.getString(R.string.remove_folder_confirm, "Media", formatSize(MB)))
                        waitUntil(timeoutMillis = 20_000) { onAllNodes(updated).fetchSemanticsNodes().isNotEmpty() }
                        onNode(updated).assertIsDisplayed()
                        assertTrue(published.get())
                    }
                } finally {
                    if (begin.isCompleted) {
                        engine.stopSync()
                        withTimeout(60_000) { transfer.await() }
                    } else transfer.cancel()
                }
            }
        }
    }

    @Test
    fun publicationBetweenStagingAndLibraryReadsShowsAnUnknownSize() {
        cache.save(CachedStatus("phone", emptyList(), listOf(SharedFolder(FOLDER, "Media", 0))))
        val part = File(temporary.root, "video.part")
        part.writeBytes(ByteArray(MB.toInt()))
        val copy = File(File(temporary.root, "library/${folderDirName(FOLDER)}"), "video.mkv")
        assertTrue(copy.parentFile!!.mkdirs())
        val firstRead = CountDownLatch(1)
        val moved = CountDownLatch(1)
        val gate = AtomicBoolean()
        val measured = AtomicLong(-2)
        val process = object : SyncthingProcess by BridgeProcess {
            override fun stagedBytes(target: File): Long {
                val bytes = part.length()
                if (gate.compareAndSet(true, false)) {
                    firstRead.countDown()
                    check(moved.await(20, TimeUnit.SECONDS))
                }
                return bytes
            }

            override fun stagedFiles(target: File): List<StagedFile> =
                if (part.isFile) listOf(StagedFile(FOLDER, "video.mkv", MB, false)) else emptyList()
        }
        withEngine(process = process) { engine ->
            engine.setOffline(true)
            runBlocking {
                withTimeout(60_000) {
                    engine.fileList(FOLDER, "").first()
                    engine.status.first { it.listSource == ListSource.OFFLINE }
                }
            }
            val observed = object : SyncEngine by engine {
                override fun folderRemovalBytes(folderId: String) =
                    engine.folderRemovalBytes(folderId).onEach { measured.compareAndSet(-2L, it ?: -1L) }
            }
            try {
                runAndroidComposeUiTest<ComponentActivity> {
                    setContent {
                        AvoskaTheme {
                            AppNavigation(observed, AppSettings(), listOf(Screen.Files(FOLDER), Screen.Settings), onExit = {})
                        }
                    }
                    val resources = checkNotNull(activity).resources
                    gate.set(true)
                    onNodeWithText("Media").performClick()
                    waitUntil(timeoutMillis = 10_000) { firstRead.count == 0L }
                    Files.move(part.toPath(), copy.toPath())
                    moved.countDown()
                    waitUntil(timeoutMillis = 10_000) { measured.get() != -2L }
                    assertEquals(-1L, measured.get())
                    onNodeWithText(resources.getString(R.string.folder_local_size_unknown)).assertIsDisplayed()

                    onNodeWithText(resources.getString(R.string.remove_folder)).performClick()
                    onNodeWithText(resources.getString(R.string.remove_folder_confirm_unknown, "Media")).assertIsDisplayed()
                    onNodeWithText(resources.getString(R.string.remove_folder_confirm, "Media", formatSize(2 * MB))).assertDoesNotExist()
                }
            } finally {
                moved.countDown()
            }
        }
    }

    @Test
    fun enablingIntroducerForAnUntrustedPeerSendsNoWrite() = runBlocking {
        val peer = DemoData.SCANNED_DEVICE_ID
        prepareSyncthing { configurePeer(it, peer, untrusted = true) }
        val writes = AtomicInteger()
        val factory = restWithInterceptor { call ->
            val request = call.request()
            if (request.method == "PATCH" && request.url.encodedPath == "/rest/config/devices/$peer") {
                writes.incrementAndGet()
            }
            call.proceed(request)
        }
        withEngine(restApi = factory) { engine ->
            engine.setAppVisible(true)
            withTimeout(60_000) { engine.status.first { it.listSource == ListSource.LIVE } }
            assertFalse(engine.setIntroducer(peer, true))
            assertEquals(0, writes.get())
            assertFalse(runningConfig().devices.single { it.id == peer }.introducer)
        }
    }

    @Test
    fun trustedAddOverridesAnUntrustedSyncthingDefault() = runBlocking {
        val peer = DemoData.SCANNED_DEVICE_ID
        prepareSyncthing { api ->
            val defaults = api.get("rest", "config", "defaults", "device").let { it as JsonObject }
            api.put("rest", "config", "defaults", "device", body = JsonObject(defaults + ("untrusted" to JsonPrimitive(true))))
        }
        withEngine { engine ->
            engine.setAppVisible(true)
            withTimeout(60_000) { engine.status.first { it.listSource == ListSource.LIVE } }
            assertEquals(AddDeviceResult.Added, engine.addDevice(peer, untrusted = false))
            assertFalse(runningConfig().devices.single { it.id == peer }.untrusted)
            assertEquals(AddDeviceResult.Added, engine.addDevice(peer, untrusted = false))
            val untrusted = DemoData.HOME_PC_ID
            assertEquals(AddDeviceResult.Added, engine.addDevice(untrusted, untrusted = true))
            assertTrue(runningConfig().devices.single { it.id == untrusted }.untrusted)
        }
    }

    @Test
    fun reacceptedFolderReceivesOnlyFreshIndexEventsWhileAnotherTransferHoldsTheSession() = runBlocking {
        val peer = DemoData.SCANNED_DEVICE_ID
        val other = "held-transfer"
        val file = "video.mkv"
        val offer = FolderOffer(FOLDER, "Media", peer)
        prepareSyncthing { api ->
            configurePeer(api, peer)
            for (folder in listOf(offer, FolderOffer(other, "Other", peer))) {
                acceptNewFolder(api, folder, File(dataRoot, folderDirName(folder.folderId)), null)
            }
        }

        val sessions = AtomicInteger()
        val browses = AtomicInteger()
        val process = object : SyncthingProcess by BridgeProcess {
            override fun start(home: File, networkJson: String, deviceName: String): SyncthingSession {
                sessions.incrementAndGet()
                return BridgeProcess.start(home, networkJson, deviceName)
            }
            override fun readIndex(folderId: String, known: String?): RemoteIndex? {
                if (folderId == other) return RemoteIndex("one file", listOf(RemoteEntry(file, false, 1_024, 0))).takeUnless { it.revision == known }
                browses.incrementAndGet()
                return RemoteIndex("empty", emptyList()).takeUnless { it.revision == known }
            }
            override fun startDownload(folderId: String, names: List<String>, target: File): String {
                check(folderId == other && names == listOf(file))
                return "held-download"
            }
            override fun downloadProgress(id: String) = TransferProgress("running", files = emptyList())
            override fun cancelDownload(id: String) = Unit
        }
        val events = LinkedBlockingQueue<Long>()
        val polledSince = AtomicLong()
        val boundaryReads = AtomicInteger()
        fun indexEvent(id: Long) = """[{"id":$id,"type":"RemoteIndexUpdated","data":{"folder":"$FOLDER"}}]"""
        val api = restWithInterceptor(listOf(offer)) { call ->
            val request = call.request()
            val body = when (request.url.encodedPath) {
                "/rest/system/connections" -> """{"connections":{"$peer":{"connected":true}}}"""
                "/rest/events" -> if (request.url.queryParameter("limit") == "1") {
                    boundaryReads.incrementAndGet()
                    indexEvent(40)
                } else {
                    polledSince.set(checkNotNull(request.url.queryParameter("since")).toLong())
                    events.poll(1, TimeUnit.SECONDS)?.let(::indexEvent) ?: "[]"
                }
                else -> return@restWithInterceptor call.proceed(request)
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                .code(200).message("OK").body(body.toResponseBody()).build()
        }
        val selection = SelectionStore(File(temporary.root, "selection.json"))
        selection.set(other, file, true)
        withEngine(process = process, selection = selection, restApi = api) { engine ->
            engine.setAppVisible(true)
            withTimeout(60_000) { engine.status.first { it.listSource == ListSource.LIVE } }
            val ref = FileRef(other, file)
            val transfer = async(Dispatchers.Default) { engine.transfers.run(TransferRequest(SyncKind.SINGLE_DOWNLOAD, listOf(ref))) }
            try {
                withTimeout(60_000) { engine.transfers.state.first { ref in it.active } }
                assertTrue(engine.removeFolder(FOLDER))
                waitUntil("folder removal finishes in the held session", 60_000) {
                    FOLDER !in selection.folderRemovals() && runningConfig().folders.none { it.id == FOLDER }
                }
                assertTrue(engine.acceptFolder(offer))
                withTimeout(60_000) { engine.fileList(FOLDER, "").first { it.listing == Listing.UNCONFIRMED } }

                val beforeOldEvent = browses.get()
                events.add(40)
                waitUntil("the old event triggered a browse", 60_000) {
                    polledSince.get() == 40L && browses.get() > beforeOldEvent
                }
                assertEquals(Listing.UNCONFIRMED, engine.fileList(FOLDER, "").first().listing)
                assertFalse(FOLDER in cache.load()!!.indexedFolders)

                events.add(41)
                withTimeout(60_000) { engine.fileList(FOLDER, "").first { it.listing == Listing.INDEXED } }
                assertTrue(FOLDER in cache.load()!!.indexedFolders)
                assertEquals(1, boundaryReads.get())
                assertEquals(1, sessions.get())
                assertFalse(transfer.isCompleted)
                assertTrue(ref in engine.transfers.state.value.active)
            } finally {
                engine.stopSync()
                withTimeout(60_000) { transfer.await() }
            }
        }
    }

    @Test
    fun coldOfflineCatalogueReadsAllocatedStagingAndKeepsUnknownDistinctFromZero() = runBlocking {
        val unread = "unread"
        val empty = "empty"
        cache.save(CachedStatus("phone", emptyList(), listOf(
            SharedFolder(FOLDER, "Media", 0), SharedFolder(unread, "Unread", 0), SharedFolder(empty, "Empty", 0),
        )))
        val staged = 256L * 1024 * 1024
        val attemptedStart = AtomicBoolean()
        val process = object : SyncthingProcess by BridgeProcess {
            override fun start(home: File, networkJson: String, deviceName: String): SyncthingSession {
                attemptedStart.set(true)
                throw IOException("the offline fixture must not start a session")
            }

            override fun stagedBytes(target: File): Long = when (target.name) {
                folderDirName(FOLDER) -> staged
                folderDirName(unread) -> throw IOException("unreadable staging")
                else -> 0
            }
        }
        withEngine(process = process) { engine ->
            engine.setOffline(true)
            engine.setAppVisible(true)
            withTimeout(30_000) { engine.status.first { it.connection == Connection.Disabled } }
            assertEquals(staged, withTimeout(30_000) { engine.folderRemovalBytes(FOLDER).first() })
            assertEquals(0L, engine.folderRemovalBytes(empty).first())
            assertNull(engine.folderRemovalBytes(unread).first())
            assertFalse(attemptedStart.get())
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
        val intercept = restWithInterceptor(listOf(offer)) { call ->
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

    /** Against Syncthing's own configuration: an offer that got a password is refused, the others are accepted. */
    @Test
    fun automaticAcceptTakesSeveralFoldersAndASecondComputerButNoChangedOffer() = runBlocking {
        val peer = DemoData.SCANNED_DEVICE_ID
        val other = DemoData.HOME_PC_ID
        val offer = FolderOffer(FOLDER, "Media", peer)
        val second = FolderOffer("more", "More", peer)
        val joining = FolderOffer("more", "More", other)
        prepareSyncthing { api -> listOf(peer, other).forEach { configurePeer(api, it) } }
        val events = PasswordEvents(peer)
        val changed = AtomicBoolean()
        val folderWrites = AtomicInteger()
        val factory = restWithInterceptor { call ->
            val request = call.request()
            when (request.url.encodedPath) {
                "/rest/events" -> events.response(call)
                "/rest/system/connections" ->
                    eventResponse(request, """{"connections":{"$peer":{"connected":true},"$other":{"connected":true}}}""")
                "/rest/cluster/pending/folders" ->
                    eventResponse(request, pendingFolders(listOf(offer.copy(remoteEncrypted = changed.get()), second, joining)))
                else -> {
                    if (request.method != "GET" && request.url.encodedPath.startsWith("/rest/config/folders")) folderWrites.incrementAndGet()
                    call.proceed(request)
                }
            }
        }
        withEngine(restApi = factory) { engine ->
            engine.setAppVisible(true)
            withTimeout(60_000) { engine.status.first { it.listSource == ListSource.LIVE && offer in it.pendingOffers } }
            events.confirm(10)
            events.confirm(12, other)
            val ready = withTimeout(60_000) { engine.status.first { status -> status.devices.all { it.connected } } }

            changed.set(true)
            val result = engine.acceptFolderAutomatically(offer)
            assertTrue("$result", result is AutomaticFolderAcceptResult.OfferChanged)
            assertEquals(0, folderWrites.get())
            withTimeout(60_000) {
                engine.status.first { it.offerRefresh > ready.offerRefresh && offer.copy(remoteEncrypted = true) in it.pendingOffers }
            }

            assertEquals(AutomaticFolderAcceptResult.Accepted, engine.acceptFolderAutomatically(second))
            assertEquals(AutomaticFolderAcceptResult.Accepted, engine.acceptFolderAutomatically(joining))
            val folder = runningConfig().folders.single()
            assertEquals("more", folder.id)
            assertTrue(folder.deviceIds.containsAll(listOf(peer, other)))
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
        val factory = restWithInterceptor(listOf(FolderOffer(FOLDER, "Media", first), FolderOffer(FOLDER, "Media", second))) { call ->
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
        val offers = listOf(FolderOffer(FOLDER, "Media", first), FolderOffer(FOLDER, "Media", second, remoteEncrypted = true))
        withEngine(restApi = restWithInterceptor(offers)) { engine ->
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

            awaitSession(3)
            // A stale form accepts the configured shares again: nothing about them changes.
            assertTrue(engine.acceptFolder(encrypted, "stale form password"))
            assertTrue(engine.acceptFolder(FolderOffer(FOLDER, "Media", first), "stale form password"))
            assertTrue(runningPasswordMatches(second, "fixture password"))
            assertTrue(runningPasswordMatches(first, "existing peer password"))
            assertFalse(runningConfig().devices.single { it.id == first }.untrusted)
            assertEquals(3, sessions.get())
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
        val offers = listOf(FolderOffer(FOLDER, "Media", first), FolderOffer(FOLDER, "Media", second, remoteEncrypted = true))
        val interrupted = restWithInterceptor(offers) { call ->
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
            assertEquals(
                FolderPasswordRestore.Offer(FolderOffer(FOLDER, "Media", second), configured = false),
                withTimeout(60_000) { engine.restoreFolderPassword(FOLDER, second, forOffer = true) },
            )
            val model = withContext(Dispatchers.Main) { FilesViewModel(engine, AppSettings(), FOLDER, dir = "") }
            try {
                withTimeout(60_000) { engine.fileList(FOLDER, "").first { it.acceptFailed } }
                withTimeout(10_000) { model.uiState.first { it.list == FilesList.Unavailable } }
            } finally {
                withContext(Dispatchers.Main) { model.viewModelScope.cancel() }
            }
        }

        val beforeResume = AtomicReference<ConfigSnapshot>()
        val unpauseReached = CountDownLatch(1)
        val allowUnpause = CountDownLatch(1)
        val restarted = restWithInterceptor { call ->
            val request = call.request()
            if (request.method == "PATCH" && request.url.encodedPath == folderPath &&
                passwordPatch(request)["paused"]?.jsonPrimitive?.booleanOrNull == false
            ) {
                beforeResume.set(runningConfig())
                unpauseReached.countDown()
                check(allowUnpause.await(30, TimeUnit.SECONDS)) { "recovery unpause was never released" }
            }
            call.proceed(request)
        }
        withEngine(restApi = restarted) { engine ->
            engine.setAppVisible(true)
            val restore = async(start = CoroutineStart.UNDISPATCHED) { engine.restoreFolderPassword(FOLDER, second, forOffer = true) }
            try {
                assertTrue(unpauseReached.await(30, TimeUnit.SECONDS))
                assertFalse(restore.isCompleted)
                assertTrue(pending.exists())
            } finally {
                allowUnpause.countDown()
            }
            assertEquals(
                FolderPasswordRestore.Offer(FolderOffer(FOLDER, "Media", second), configured = true),
                withTimeout(60_000) { restore.await() },
            )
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
    fun restoringAnOfferReadsRunningConfigEvenWhenACachedShareExists() = runBlocking {
        val peer = DemoData.SCANNED_DEVICE_ID
        val phone = prepareSyncthing { configurePeer(it, peer) }
        cache.save(CachedStatus(phone, emptyList(), listOf(SharedFolder(FOLDER, "Old share", 1, listOf(peer), setOf(peer)))))
        val starter = CountDownLatch(1)
        withEngine(process = delayStartUntil(starter)) { engine ->
            try {
                engine.setAppVisible(true)
                val restored = async(start = CoroutineStart.UNDISPATCHED) {
                    engine.restoreFolderPassword(FOLDER, peer, forOffer = true)
                }
                assertTrue(engine.status.value.folders.any { it.id == FOLDER })
                assertFalse(restored.isCompleted)
                starter.countDown()
                assertEquals(FolderPasswordRestore.Unavailable, withTimeout(60_000) { restored.await() })
            } finally {
                starter.countDown()
            }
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
            override fun readIndex(folderId: String, known: String?): RemoteIndex? {
                if (browseReads.incrementAndGet() == 1) throw IOException("test browse failure")
                check(canBrowse.await(30, TimeUnit.SECONDS))
                return BridgeProcess.readIndex(folderId, known)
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

    /**
     * A REST client through [interceptor]. Syncthing lists [offers] as pending, as computers
     * offering them would; a manual accept of a new share needs its current offer.
     */
    private fun restWithInterceptor(
        offers: List<FolderOffer> = emptyList(),
        interceptor: Interceptor = Interceptor { it.proceed(it.request()) },
    ): (SyncthingSession) -> RestApi {
        val listing = Interceptor { chain ->
            val request = chain.request()
            if (offers.isNotEmpty() && request.method == "GET" && request.url.encodedPath == "/rest/cluster/pending/folders") {
                eventResponse(request, pendingFolders(offers))
            } else interceptor.intercept(chain)
        }
        val client = OkHttpClient.Builder().addInterceptor(listing).build()
        return { RestApi(it, client) }
    }

    private fun pendingFolders(offers: List<FolderOffer>): String = offers.groupBy { it.folderId }.entries
        .joinToString(",", "{", "}") { (folder, offered) ->
            offered.joinToString(",", "\"$folder\":{\"offeredBy\":{", "}}") {
                "\"${it.deviceId}\":{\"label\":\"${it.label}\",\"remoteEncrypted\":${it.remoteEncrypted}," +
                    "\"receiveEncrypted\":${it.receiveEncrypted}}"
            }
        }

    private fun eventResponse(request: Request, body: String) = Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
        .code(200).message("OK").body(body.toResponseBody()).build()

    private fun failure(request: Request) = Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
        .code(500).message("Injected failure").body("test failure".toResponseBody()).build()

    private fun runningConfig(): ConfigSnapshot {
        val api = RestApi(SyncthingSession(Bridge.apiAddress(), Bridge.apiKey(), Bridge.deviceID()))
        return parseConfig(api.get("rest", "config"))
    }

    private suspend fun savePasswordForTrustedPeer(engine: RestSyncEngine, deviceId: String) {
        val before = sessions.get()
        assertTrue(engine.setFolderPassword(FOLDER, deviceId, "existing peer password").await())
        awaitSession(before + 1)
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

    private inline fun withEngine(
        process: SyncthingProcess = BridgeProcess,
        selection: SelectionStore = SelectionStore(File(temporary.root, "selection.json")),
        noinline restApi: (SyncthingSession) -> RestApi = { RestApi(it) },
        test: (RestSyncEngine) -> Unit,
    ) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val counted = object : SyncthingProcess by process {
            override fun start(home: File, networkJson: String, deviceName: String) =
                process.start(home, networkJson, deviceName).also { sessions.incrementAndGet() }
        }
        val engine = RestSyncEngine(
            scope, counted, home, dataRoot,
            selection, cache,
            Catalogue(File(temporary.root, "catalogue.json"), File(temporary.root, "library")),
            MutableStateFlow(Decision.ANYWHERE),
            transferHost = object : TransferHost {
                override fun schedule(request: TransferRequest, estimatedBytes: Long, attempt: String?) = false
                override fun enqueueUpdate() = Unit
                override fun resumeUpdate() = false
            },
            network = MutableStateFlow(NETWORK),
            deviceName = "Test phone",
            restApi = restApi,
        )
        try {
            test(engine)
        } finally {
            runBlocking { withTimeout(60_000) { scope.coroutineContext.job.cancelAndJoin() } }
        }
    }

    companion object {
        // Compose test activities wake the app container from AppStartTest. Keep it
        // offline across the whole class, including gaps between fixture methods.
        @ClassRule @JvmField
        val appBridgeIsolation = TestRule { suite, _ ->
            object : Statement() {
                override fun evaluate() = withAppEngineOffline { suite.evaluate() }
            }
        }

        private inline fun withAppEngineOffline(test: () -> Unit) {
            val instrumentation = InstrumentationRegistry.getInstrumentation()
            val app = instrumentation.targetContext.applicationContext as AvoskaApp
            val container = app.container()
            val wasOffline = container.settings.preferences.value.offlineMode
            container.settings.setOfflineMode(true)
            try {
                waitUntil("the app's engine is offline", 60_000) {
                    container.engine.status.value.connection == Connection.Disabled &&
                        (container.engine as? RestSyncEngine)?.noSession?.value != false && !Bridge.running()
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

        private const val FOLDER = "test-media"
        private const val NETWORK = """{"listenAddresses":["tcp://127.0.0.1:0"],"discoveryServers":[],"relayServers":[],"stunServers":[]}"""
    }
}
