package app.avoska.engine

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.SocketTimeoutException

class FolderAcceptTest {
    @get:Rule val files = TemporaryFolder()

    @Test
    fun anEncryptedPutThatTimesOutAfterCommitStillMarksThePeerUntrusted() {
        val offer = FolderOffer("media", "Media", "peer")
        val dir = File(files.root, "media")
        val pending = File(dir, ".stfolder/avoska-pending-accept")
        val fixture = Fixture(onPut = { assertEquals("peer", pending.readText()) })

        acceptNewFolder(fixture.api, offer, dir, "password")

        assertEquals(listOf("PUT folder", "PATCH trust", "POST ignores", "PATCH unpause"), fixture.mutations)
        assertTrue(parseConfig(fixture.config()).devices.single().untrusted)
        assertEquals("*\n", File(dir, ".stignore").readText())
        assertFalse(pending.exists())
    }

    @Test
    fun recoveryMarksTrustFromTheStoredPausedFolderAndPreservesPlainShares() {
        val offer = FolderOffer("media", "Media", "peer")
        val dir = File(files.root, "media")
        assertTrue(File(dir, ".stfolder").mkdirs())
        val folder = newFolderConfig(buildJsonObject {}, offer, dir.path, "password")
        val plainShare = newFolderConfig(buildJsonObject {}, offer.copy(folderId = "plain"), File(files.root, "plain").path)
        for (other in listOf(emptyList(), listOf(plainShare))) {
            savePendingFolderAccept(dir, offer.deviceId)
            val fixture = Fixture(folder, other)
            val config = parseConfig(fixture.config())
            finishFolderAccept(fixture.api, config, config.folders.first())
            val trust = if (other.isEmpty()) listOf("PATCH trust") else emptyList()
            assertEquals(trust + listOf("POST ignores", "PATCH unpause"), fixture.mutations)
            assertEquals(other.isEmpty(), parseConfig(fixture.config()).devices.single().untrusted)
        }
    }

    @Test
    fun recoveringAPausedFolderWithoutAnAcceptMarkerKeepsItsPeerTrusted() {
        val offer = FolderOffer("media", "Media", "peer")
        val folder = newFolderConfig(buildJsonObject {}, offer, File(files.root, "media").path, "password")
        val fixture = Fixture(folder)
        val config = parseConfig(fixture.config())

        finishFolderAccept(fixture.api, config, config.folders.single())

        assertEquals(listOf("POST ignores", "PATCH unpause"), fixture.mutations)
        assertFalse(parseConfig(fixture.config()).devices.single().untrusted)
    }

    @Test
    fun failedTrustAndUnpauseSavesKeepThePeerMarkerAcrossRestart() {
        val offer = FolderOffer("media", "Media", "peer")
        val dir = File(files.root, "media")
        assertTrue(File(dir, ".stfolder").mkdirs())
        val pending = File(dir, ".stfolder/avoska-pending-accept")
        savePendingFolderAccept(dir, offer.deviceId)
        val fixture = Fixture(newFolderConfig(buildJsonObject {}, offer, dir.path, "password"))
        fun finish() {
            val config = parseConfig(fixture.config())
            finishFolderAccept(fixture.api, config, config.folders.single())
        }

        fixture.failSaves = true
        assertEquals(500, assertThrows(RestHttpError::class.java, ::finish).status)
        assertTrue(parseConfig(fixture.config()).devices.single().untrusted)
        assertEquals("peer", pending.readText())
        assertEquals(500, assertThrows(RestHttpError::class.java, ::finish).status)
        assertEquals(listOf("PATCH trust", "POST ignores", "PATCH unpause", "PATCH pause"), fixture.mutations)
        assertTrue(parseConfig(fixture.config()).folders.single().paused)
        assertEquals("peer", pending.readText())

        fixture.restart()
        val restored = parseConfig(fixture.config())
        assertFalse(restored.devices.single().untrusted)
        assertTrue(restored.folders.single().paused)
        fixture.failSaves = false
        fixture.onUnpause = {
            val saved = parseConfig(fixture.savedConfig())
            assertTrue(saved.devices.single().untrusted)
            assertTrue(saved.folders.single().paused)
            assertEquals("peer", pending.readText())
        }
        finish()
        fixture.restart()
        val saved = parseConfig(fixture.config())
        assertTrue(saved.devices.single().untrusted)
        assertFalse(saved.folders.single().paused)
        assertFalse(pending.exists())
    }

    @Test
    fun onlyAPlainOfferOfAConnectedTrustedComputerIsAcceptedByItself() {
        val offer = FolderOffer("media", "Media", "peer")
        val other = FolderOffer("more", "More", "peer")
        val trusted = ConfigDevice("peer", "PC")
        fun folder(id: String, dir: String = folderDirName(id)) = ConfigFolder(id, id, File(files.root, dir).path, listOf("another"))
        fun allowed(
            offer: FolderOffer,
            folders: List<ConfigFolder> = emptyList(),
            pending: List<FolderOffer> = listOf(offer, other),
            device: ConfigDevice = trusted,
            connected: Set<String> = setOf("peer"),
            removed: Set<String> = emptySet(),
            inUse: Set<String> = emptySet(),
        ) = automaticAcceptAllowed(ConfigSnapshot(listOf(device), folders), pending, connected, offer, removed, files.root) { it in inUse }

        assertTrue(allowed(offer))
        assertTrue("a second folder", allowed(offer, folders = listOf(folder("books")), inUse = setOf("books")))
        assertTrue("a join", allowed(offer, folders = listOf(folder("media"))))

        assertFalse("a folder password", allowed(offer.copy(remoteEncrypted = true)))
        assertFalse("an untrusted phone", allowed(offer.copy(receiveEncrypted = true)))
        assertFalse("an untrusted computer", allowed(offer, device = trusted.copy(untrusted = true)))
        assertFalse("not configured", allowed(offer, device = ConfigDevice("another", "NAS")))
        assertFalse("not connected", allowed(offer, connected = setOf("another")))
        assertFalse("removed before", allowed(offer, removed = setOf("media")))
        assertFalse("a join of a folder in use", allowed(offer, folders = listOf(folder("media")), inUse = setOf("media")))
        assertFalse("a join of a folder elsewhere", allowed(offer, folders = listOf(folder("media", "a/b"))))
        assertFalse("no longer offered", allowed(offer, pending = listOf(other)))
        assertFalse("a password now", allowed(offer, pending = listOf(offer.copy(remoteEncrypted = true))))
        assertFalse("another label", allowed(offer, pending = listOf(offer.copy(label = "Photos"))))

        val many = List(AUTOMATIC_FOLDER_LIMIT) { folder("folder $it") }
        assertTrue(allowed(offer, folders = many.drop(1)))
        assertFalse(allowed(offer, folders = many))
        assertTrue(allowed(offer, folders = many.drop(1) + folder("media")))
    }

    @Test
    fun aManualAcceptRechecksTheOfferBeforeWriting() {
        val trusted = ConfigSnapshot(listOf(ConfigDevice("peer", "PC")), emptyList())
        val untrusted = ConfigSnapshot(listOf(ConfigDevice("peer", "PC", untrusted = true)), emptyList())
        val plain = FolderOffer("media", "Media", "peer")
        val encrypted = plain.copy(remoteEncrypted = true)
        assertTrue(newShareAllowed(trusted, listOf(plain), plain, null))
        assertTrue(newShareAllowed(trusted, listOf(encrypted), encrypted, "password"))
        assertTrue(newShareAllowed(untrusted, listOf(plain), plain, "password"))
        // The computer now stores the phone's copy encrypted: only Ignore remains.
        assertFalse(newShareAllowed(trusted, listOf(encrypted.copy(receiveEncrypted = true)), encrypted, "password"))
        // The offer changed whether it needs a password, the computer became untrusted, or it is gone.
        assertFalse(newShareAllowed(trusted, listOf(plain), encrypted, "password"))
        assertFalse(newShareAllowed(trusted, listOf(encrypted), plain, null))
        assertFalse(newShareAllowed(untrusted, listOf(plain), plain, null))
        assertFalse(newShareAllowed(ConfigSnapshot(emptyList(), emptyList()), listOf(plain), plain, null))
        // A withdrawn offer creates no folder, also when the app still holds it (a Retry in Files).
        assertFalse(newShareAllowed(trusted, emptyList(), plain, null))
        assertFalse(newShareAllowed(trusted, emptyList(), encrypted, "password"))
    }

    @Test
    fun acceptingAConfiguredShareKeepsItsPasswordAndTrust() {
        val dir = File(files.root, "media")
        assertTrue(File(dir, ".stfolder").mkdirs())
        val offer = FolderOffer("media", "Media", "peer")
        val share = newFolderConfig(buildJsonObject {}, offer, dir.path, "working password")
        val configured = JsonObject(share + ("paused" to JsonPrimitive(false)))
        fun accept(fixture: Fixture) {
            val config = parseConfig(fixture.config())
            val folder = config.folders.single()
            acceptExistingShare(fixture.api, config, folder, isAcceptInterrupted(folder, "peer"))
        }
        // Configured meanwhile, also when another computer's accept left a marker.
        for (marker in listOf(null, "other")) {
            marker?.let { savePendingFolderAccept(dir, it) }
            val fixture = Fixture(configured)
            accept(fixture)
            assertEquals(listOf("save folder"), fixture.mutations)
            assertEquals(Json.parseToJsonElement(configured.toString()), Json.parseToJsonElement(fixture.folder.toString()))
            assertFalse(parseConfig(fixture.config()).devices.single().untrusted)
        }
        // This computer's own accept was interrupted: its setup finishes with the password it wrote.
        savePendingFolderAccept(dir, "peer")
        val interrupted = Fixture(share)
        accept(interrupted)
        assertEquals(listOf("PATCH trust", "POST ignores", "PATCH unpause"), interrupted.mutations)
        assertEquals(configured["devices"], interrupted.folder?.get("devices"))
        assertFalse(File(dir, ".stfolder/avoska-pending-accept").exists())
    }

    private class Fixture(
        folder: JsonObject? = null,
        private val other: List<JsonObject> = emptyList(),
        private val onPut: () -> Unit = {},
    ) {
        val mutations = mutableListOf<String>()
        var folder = folder
            private set
        private var untrusted = false
        private var diskUntrusted = false
        private var diskFolder = folder
        var failSaves = false
        var onUnpause: () -> Unit = {}
        val api = RestApi(SyncthingSession("127.0.0.1:1", "fixture", "fixture"), OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            var status = 200
            val result = when (val route = "${request.method} ${request.url.encodedPath}") {
                "GET /rest/config/defaults/folder" -> "{}"
                "GET /rest/config" -> config().toString()
                "PUT /rest/config/folders/media" -> {
                    onPut()
                    mutations += "PUT folder"
                    this.folder = request.bodyJson()
                    diskFolder = this.folder
                    throw SocketTimeoutException("the committed folder PUT did not return a response")
                }
                "PATCH /rest/config/devices/peer" -> {
                    mutations += "PATCH trust"
                    untrusted = request.bodyJson().getValue("untrusted").jsonPrimitive.content.toBooleanStrict()
                    status = saveStatus()
                    "{}"
                }
                "POST /rest/db/ignores" -> {
                    mutations += "POST ignores"
                    "{}"
                }
                "PATCH /rest/config/folders/media" -> {
                    val patch = request.bodyJson()
                    val pause = patch["paused"]?.jsonPrimitive?.content?.toBooleanStrict()
                    if (pause == false) onUnpause()
                    mutations += when (pause) {
                        null -> "save folder"
                        true -> "PATCH pause"
                        false -> "PATCH unpause"
                    }
                    this.folder = JsonObject(checkNotNull(this.folder) + patch)
                    status = saveStatus()
                    "{}"
                }
                else -> error("unexpected request $route")
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                .code(status).message("fixture response").body(result.toResponseBody()).build()
        }.build())

        private fun okhttp3.Request.bodyJson(): JsonObject {
            val buffer = Buffer()
            checkNotNull(body).writeTo(buffer)
            return Json.decodeFromString<JsonObject>(buffer.readUtf8())
        }

        private fun saveStatus(): Int {
            if (failSaves) return 500
            diskUntrusted = untrusted
            diskFolder = this.folder
            return 200
        }

        fun restart() {
            untrusted = diskUntrusted
            folder = diskFolder
        }

        fun config() = config(folder, untrusted)

        fun savedConfig() = config(diskFolder, diskUntrusted)

        private fun config(folder: JsonObject?, untrusted: Boolean) = buildJsonObject {
            val peer = buildJsonObject {
                put("deviceID", "peer")
                put("untrusted", untrusted)
            }
            put("devices", JsonArray(listOf(peer)))
            put("folders", JsonArray(listOfNotNull(folder) + other))
        }
    }
}
