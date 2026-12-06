package app.avoska.engine

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.avoska.syncthing.bridge.Bridge
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * Syncthing's filesystem watcher in the app process: inotify and epoll under the app's seccomp
 * policy. A separate Syncthing home with a local send-only folder; no peer.
 */
@RunWith(AndroidJUnit4::class)
class WatcherTest {
    private data class Change(val action: String, val path: String)

    @Test
    fun watcherReportsCreateModifyRenameAndDelete() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val root = File(context.cacheDir, "watcher-test")
        root.deleteRecursively()
        val home = File(root, "home")
        val folder = File(root, "folder").apply { File(this, ".stfolder").mkdirs() }
        // Another test's activity may still hold the app's Syncthing; it stops once none is visible.
        waitUntil("the app's Syncthing stops", 60_000) { !Bridge.running() }
        Bridge.start(home.absolutePath, NETWORK)
        try {
            val api = RestApi(SyncthingSession(Bridge.apiAddress(), Bridge.apiKey(), Bridge.deviceID()))
            val defaults = api.get("rest", "config", "defaults", "folder").jsonObject
            api.put(
                "rest", "config", "folders", FOLDER,
                body = JsonObject(
                    defaults + mapOf(
                        "id" to JsonPrimitive(FOLDER),
                        "path" to JsonPrimitive(folder.absolutePath),
                        "type" to JsonPrimitive("sendonly"),
                        "fsWatcherEnabled" to JsonPrimitive(true),
                        "fsWatcherDelayS" to JsonPrimitive(1),
                        "rescanIntervalS" to JsonPrimitive(3600),
                    ),
                ),
            )
            waitUntil("folder scanned and idle", 60_000) { status(api)["state"]?.jsonPrimitive?.content == "idle" }
            assertEquals("watch error", "", status(api)["watchError"]?.jsonPrimitive?.content.orEmpty())

            val changes = mutableListOf<Change>()
            var since = 0L
            // Syncthing reports a new or changed file as "modified" and a removed one as "deleted".
            fun expect(vararg wanted: Change) {
                changes.clear()
                try {
                    waitUntil("watcher reports ${wanted.toList()}", 60_000) {
                        for (event in api.get("rest", "events", "disk", query = mapOf("since" to "$since", "timeout" to "1")).jsonArray) {
                            val e = event.jsonObject
                            since = maxOf(since, e.getValue("id").jsonPrimitive.long)
                            val data = e.getValue("data").jsonObject
                            if (data["folder"]?.jsonPrimitive?.content == FOLDER) {
                                changes += Change(data.getValue("action").jsonPrimitive.content, data.getValue("path").jsonPrimitive.content)
                            }
                        }
                        wanted.all { it in changes }
                    }
                } catch (e: AssertionError) {
                    throw AssertionError("${e.message}; seen $changes; folder status ${status(api)}", e)
                }
            }
            val a = File(folder, "a.txt")
            a.writeText("created")
            expect(Change("modified", "a.txt"))
            a.appendText(", then modified")
            expect(Change("modified", "a.txt"))
            val b = File(folder, "b.txt")
            check(a.renameTo(b))
            expect(Change("deleted", "a.txt"), Change("modified", "b.txt"))
            check(b.delete())
            expect(Change("deleted", "b.txt"))
            assertEquals("watch error", "", status(api)["watchError"]?.jsonPrimitive?.content.orEmpty())
        } finally {
            Bridge.stop()
            root.deleteRecursively()
        }
    }

    private fun status(api: RestApi) = api.get("rest", "db", "status", query = mapOf("folder" to FOLDER)).jsonObject

    private companion object {
        const val FOLDER = "watcher-test"
        const val NETWORK = """{"listenAddresses":["tcp://127.0.0.1:0"],"discoveryServers":[],"relayServers":[],"stunServers":[]}"""
    }
}
