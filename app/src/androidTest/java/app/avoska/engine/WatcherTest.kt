package app.avoska.engine

import android.system.Os
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.avoska.AvoskaApp
import app.avoska.syncthing.bridge.Bridge
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.IOException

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
        val initial = File(folder, "initial").apply {
            check(mkdir())
            File(this, "fixture.txt").writeText("initial scan fixture")
        }
        // The app's own engine is taken offline, so no session of it starts or runs meanwhile:
        // the bridge shows a start only once it has ended.
        val container = (context.applicationContext as AvoskaApp).container()
        val wasOffline = container.settings.preferences.value.offlineMode
        container.settings.setOfflineMode(true)
        try {
            waitUntil("the app's Syncthing stops", 60_000) {
                container.engine.status.value.connection == Connection.Disabled &&
                    (container.engine as? RestSyncEngine)?.noSession?.value != false && !Bridge.running()
            }
            Bridge.start(home.absolutePath, NETWORK, "")
        } catch (e: Throwable) {
            container.settings.setOfflineMode(wasOffline)
            throw e
        }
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
                        "rescanIntervalS" to JsonPrimitive(0),
                    ),
                ),
            )
            // Idle can precede both the initial scan and asynchronous watch registration.
            waitUntil("initial scan indexes the fixture and the folder is idle", 60_000) {
                val summary = status(api)
                summary["localFiles"]?.jsonPrimitive?.intOrNull == 1 &&
                    summary["state"]?.jsonPrimitive?.content == "idle"
            }
            // Notify adds the root's userspace routing entry before registering any child watch.
            waitForWatch(initial)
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
            container.settings.setOfflineMode(wasOffline)
            root.deleteRecursively()
        }
    }

    private fun status(api: RestApi) = api.get("rest", "db", "status", query = mapOf("folder" to FOLDER)).jsonObject

    private fun waitForWatch(folder: File) {
        val stat = Os.stat(folder.absolutePath)
        // fdinfo prints the kernel dev_t (20 minor bits), while stat uses Linux's user-space encoding.
        val major = ((stat.st_dev ushr 8) and 0xfff) or ((stat.st_dev ushr 32) and 0xfffff000)
        val minor = (stat.st_dev and 0xff) or ((stat.st_dev ushr 12) and 0xfff00)
        val device = (major shl 20) or minor
        val watch = " ino:${stat.st_ino.toULong().toString(16)} sdev:${device.toString(16)} "
        waitUntil("inotify watch is registered for ${folder.name}", 60_000) {
            checkNotNull(File("/proc/self/fdinfo").listFiles()).any { fd ->
                try {
                    fd.useLines { lines -> lines.any { it.startsWith("inotify wd:") && watch in it } }
                } catch (_: IOException) {
                    // A descriptor can close between listing and reading fdinfo.
                    false
                }
            }
        }
    }

    private companion object {
        const val FOLDER = "watcher-test"
        const val NETWORK = """{"listenAddresses":["tcp://127.0.0.1:0"],"discoveryServers":[],"relayServers":[],"stunServers":[]}"""
    }
}
