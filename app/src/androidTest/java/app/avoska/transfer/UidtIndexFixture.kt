package app.avoska.transfer

import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.avoska.AvoskaApp
import app.avoska.MainActivity
import app.avoska.engine.FileRef
import app.avoska.engine.RestApi
import app.avoska.engine.SyncthingSession
import app.avoska.engine.parseConnectedDevices
import app.avoska.engine.waitUntil
import app.avoska.syncthing.bridge.Bridge
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** Seeds pending work for the UIDT lifecycle tests run by dev/instrumented-tests.sh. */
@RunWith(AndroidJUnit4::class)
class UidtIndexFixture {
    @Test
    fun selectAnIndexedFileWithNoConnectedPeer() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as AvoskaApp
        val engine = app.container().engine
        val directory = File(app.filesDir, "uidt-index-fixture")
        val marker = File(directory, ".stfolder")
        check(marker.isDirectory || marker.mkdirs())
        val file = File(directory, "file.txt").apply {
            if (!exists()) writeText("Pending UIDT fixture")
        }
        val ref = FileRef("uidt-handoff", file.name)

        ActivityScenario.launch(MainActivity::class.java).use {
            waitUntil("Syncthing serves the local index", 60_000) {
                Bridge.running() && Bridge.apiAddress().isNotEmpty()
            }
            val device = Bridge.deviceID()
            val api = RestApi(SyncthingSession(Bridge.apiAddress(), Bridge.apiKey(), device))
            val defaults = api.get("rest", "config", "defaults", "folder").jsonObject
            api.put(
                "rest", "config", "folders", ref.folderId,
                body = JsonObject(
                    defaults + mapOf(
                        "id" to JsonPrimitive(ref.folderId),
                        "path" to JsonPrimitive(directory.absolutePath),
                        "type" to JsonPrimitive("sendonly"),
                        "devices" to JsonArray(listOf(JsonObject(mapOf("deviceID" to JsonPrimitive(device))))),
                        "fsWatcherEnabled" to JsonPrimitive(false),
                        "rescanIntervalS" to JsonPrimitive(0),
                    ),
                ),
            )
            waitUntil("Syncthing indexes the fixture file", 30_000) {
                runCatching {
                    val status = api.get("rest", "db", "status", query = mapOf("folder" to ref.folderId)).jsonObject
                    status["globalFiles"]?.jsonPrimitive?.int == 1
                }.getOrDefault(false)
            }
            check(engine.setKeep(ref, true))
            waitUntil("a selected file is missing from the app library", 30_000) {
                engine.status.value.pendingBytes == file.length()
            }
            check(parseConnectedDevices(api.get("rest", "system", "connections")).isEmpty())
        }
        waitUntil("Syncthing closes the seeded index", 60_000) { !Bridge.running() }
    }
}
