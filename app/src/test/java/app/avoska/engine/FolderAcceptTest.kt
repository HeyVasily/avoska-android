package app.avoska.engine

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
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
        val saved = mutableListOf<String>()

        acceptNewFolder(fixture.api, offer, dir, "password", saved::add)

        assertEquals(listOf("peer"), saved)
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

    private class Fixture(
        private var folder: JsonObject? = null,
        private val other: List<JsonObject> = emptyList(),
        private val onPut: () -> Unit = {},
    ) {
        val mutations = mutableListOf<String>()
        private var untrusted = false
        val api = RestApi(SyncthingSession("127.0.0.1:1", "fixture", "fixture"), OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val result = when (val route = "${request.method} ${request.url.encodedPath}") {
                "GET /rest/config/defaults/folder" -> "{}"
                "GET /rest/config" -> config().toString()
                "PUT /rest/config/folders/media" -> {
                    onPut()
                    mutations += "PUT folder"
                    folder = request.bodyJson()
                    throw SocketTimeoutException("the committed folder PUT did not return a response")
                }
                "PATCH /rest/config/devices/peer" -> {
                    mutations += "PATCH trust"
                    untrusted = request.bodyJson().getValue("untrusted").jsonPrimitive.content.toBooleanStrict()
                    "{}"
                }
                "POST /rest/db/ignores" -> {
                    mutations += "POST ignores"
                    "{}"
                }
                "PATCH /rest/config/folders/media" -> {
                    mutations += "PATCH unpause"
                    "{}"
                }
                else -> error("unexpected request $route")
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                .code(200).message("OK").body(result.toResponseBody()).build()
        }.build())

        private fun okhttp3.Request.bodyJson(): JsonObject {
            val buffer = Buffer()
            checkNotNull(body).writeTo(buffer)
            return Json.decodeFromString<JsonObject>(buffer.readUtf8())
        }

        fun config() = buildJsonObject {
            val peer = buildJsonObject {
                put("deviceID", "peer")
                put("untrusted", untrusted)
            }
            put("devices", JsonArray(listOf(peer)))
            put("folders", JsonArray(listOfNotNull(folder) + other))
        }
    }
}
