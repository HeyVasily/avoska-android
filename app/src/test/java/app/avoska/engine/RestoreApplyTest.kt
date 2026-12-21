package app.avoska.engine

import app.avoska.backup.BackupComputer
import app.avoska.backup.BackupDocument
import app.avoska.backup.BackupFolder
import app.avoska.backup.BackupSettings
import app.avoska.backup.PendingRestore
import app.avoska.Preferences
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

class RestoreApplyTest {
    @get:Rule val tmp = TemporaryFolder()

    private val own = DemoData.THIS_DEVICE_ID
    private val laptop = DemoData.LAPTOP_ID
    private val nas = DemoData.NAS_ID

    @Test
    fun aRestoreAddsOnlyWhatIsMissingAndRepeatsSafely() {
        val syncthing = FakeSyncthing(
            devices = mutableMapOf(
                own to device(own, "Phone"),
                laptop to device(laptop, "Work laptop"),
            ),
            folders = mutableMapOf("movies" to buildJsonObject {
                put("id", "movies"); put("label", "My movies"); put("path", "/elsewhere"); put("paused", false)
                put("devices", buildJsonArray { add(buildJsonObject { put("deviceID", laptop) }) })
            }),
        )
        val document = BackupDocument(
            BackupSettings.of(Preferences()),
            listOf(BackupComputer(own, "Old phone"), BackupComputer(laptop, "Laptop"), BackupComputer(nas, "NAS")),
            listOf(
                BackupFolder("movies", "Movies", listOf(laptop, nas), emptyMap()),
                BackupFolder("books", "Books", listOf(nas), emptyMap()),
            ),
        )
        val dataRoot = tmp.newFolder("folders")

        assertEquals(RestoreResult(1, 1), applyRestore(syncthing.api, document, own, dataRoot, skip = emptySet()))

        assertEquals("Work laptop", syncthing.devices.getValue(laptop)["name"]!!.jsonPrimitive.content)
        assertEquals("NAS", syncthing.devices.getValue(nas)["name"]!!.jsonPrimitive.content)
        assertEquals("Phone", syncthing.devices.getValue(own)["name"]!!.jsonPrimitive.content)
        val movies = syncthing.folders.getValue("movies")
        assertEquals("an existing folder keeps its label and shares", "My movies", movies["label"]!!.jsonPrimitive.content)
        assertEquals(1, (movies["devices"] as JsonArray).size)
        val books = parseConfig(syncthing.config()).folders.single { it.id == "books" }
        assertEquals(listOf(nas), books.deviceIds)
        assertEquals(false, books.paused)
        assertEquals(File(dataRoot, folderDirName("books")).absolutePath, books.path)
        assertEquals("*\n", File(books.path, ".stignore").readText())
        assertEquals(listOf("PUT device $nas", "PUT folder books", "POST ignores books", "PATCH folder books"), syncthing.mutations)

        syncthing.mutations.clear()
        assertEquals(RestoreResult(0, 0), applyRestore(syncthing.api, document, own, dataRoot, skip = emptySet()))
        assertEquals(emptyList<String>(), syncthing.mutations)
    }

    @Test
    fun aPendingRestoreIsClearedOnlyOnceAppliedAndAnImportMeanwhileStays() {
        val syncthing = FakeSyncthing(devices = mutableMapOf(own to device(own, "Phone")), folders = mutableMapOf())
        val pending = PendingRestore(tmp.newFile("restore.json"))
        val dataRoot = tmp.newFolder("folders")
        val document = BackupDocument(
            BackupSettings.of(Preferences()),
            listOf(BackupComputer(laptop, "Laptop")),
            listOf(BackupFolder("movies", "Movies", listOf(laptop), emptyMap())),
        )
        pending.write(document, localApplied = false)
        assertEquals("the local part comes first", null, restorePending(syncthing.api, pending, own, dataRoot, emptySet()))

        pending.write(document, localApplied = true)
        syncthing.failFolderPut = true
        assertThrows(IOException::class.java) { restorePending(syncthing.api, pending, own, dataRoot, emptySet()) }
        assertEquals("a failure keeps the restore", document, pending.read()?.document)

        // The next refresh finishes it; an import saved during that run stays for the refresh after.
        syncthing.failFolderPut = false
        val newer = document.copy(computers = document.computers + BackupComputer(nas, "NAS"))
        syncthing.onFolderPut = { pending.write(newer, localApplied = true) }
        assertEquals(RestoreResult(0, 1), restorePending(syncthing.api, pending, own, dataRoot, emptySet()))
        assertEquals(newer, pending.read()?.document)

        syncthing.onFolderPut = {}
        assertEquals(RestoreResult(1, 0), restorePending(syncthing.api, pending, own, dataRoot, emptySet()))
        assertEquals(null, pending.read())
        assertEquals(setOf(own, laptop, nas), syncthing.devices.keys)
        assertEquals(setOf("movies"), syncthing.folders.keys)
    }

    private fun device(id: String, name: String) = buildJsonObject { put("deviceID", id); put("name", name) }

    /** Syncthing's config endpoints over an in-memory config. */
    private class FakeSyncthing(val devices: MutableMap<String, JsonObject>, val folders: MutableMap<String, JsonObject>) {
        val mutations = mutableListOf<String>()
        var failFolderPut = false
        var onFolderPut: () -> Unit = {}

        fun config() = JsonObject(mapOf("devices" to JsonArray(devices.values.toList()), "folders" to JsonArray(folders.values.toList())))

        val api = RestApi(SyncthingSession("127.0.0.1:1", "fixture", "fixture"), OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val path = request.url.encodedPath
            val id = path.substringAfterLast('/')
            val result = when {
                request.method == "GET" && path == "/rest/config" -> config()
                request.method == "GET" && path.startsWith("/rest/config/defaults/") -> JsonObject(emptyMap())
                request.method == "PUT" && path.startsWith("/rest/config/devices/") -> {
                    mutations += "PUT device $id"
                    devices[id] = request.json()
                    JsonObject(emptyMap())
                }
                request.method == "PUT" && path.startsWith("/rest/config/folders/") -> {
                    if (failFolderPut) throw IOException("the folder was not saved")
                    onFolderPut()
                    mutations += "PUT folder $id"
                    folders[id] = request.json()
                    JsonObject(emptyMap())
                }
                request.method == "PATCH" && path.startsWith("/rest/config/folders/") -> {
                    mutations += "PATCH folder $id"
                    folders[id] = JsonObject(folders.getValue(id) + request.json())
                    JsonObject(emptyMap())
                }
                request.method == "POST" && path == "/rest/db/ignores" -> {
                    mutations += "POST ignores ${request.url.queryParameter("folder")}"
                    JsonObject(emptyMap())
                }
                else -> error("unexpected request ${request.method} $path")
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                .code(200).message("fixture").body(result.toString().toResponseBody()).build()
        }.build())

        private fun okhttp3.Request.json(): JsonObject {
            val buffer = Buffer()
            checkNotNull(body).writeTo(buffer)
            return Json.parseToJsonElement(buffer.readUtf8()).jsonObject
        }
    }
}
