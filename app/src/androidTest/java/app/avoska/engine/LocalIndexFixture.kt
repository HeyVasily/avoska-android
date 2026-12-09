package app.avoska.engine

import app.avoska.syncthing.bridge.Bridge
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import java.io.File

/** Configures a local-only folder through Syncthing while the app is visible. */
internal fun addLocalIndexFolder(engine: SyncEngine, folderId: String, directory: File): RestApi {
    val marker = File(directory, ".stfolder")
    check(marker.isDirectory || marker.mkdirs())
    waitUntil("Syncthing serves the local index", 60_000) {
        Bridge.running() && Bridge.apiAddress().isNotEmpty()
    }
    val device = Bridge.deviceID()
    val api = RestApi(SyncthingSession(Bridge.apiAddress(), Bridge.apiKey(), device))
    val defaults = api.get("rest", "config", "defaults", "folder").jsonObject
    api.put(
        "rest", "config", "folders", folderId,
        body = JsonObject(
            defaults + mapOf(
                "id" to JsonPrimitive(folderId),
                "path" to JsonPrimitive(directory.absolutePath),
                "type" to JsonPrimitive("sendonly"),
                "devices" to JsonArray(listOf(JsonObject(mapOf("deviceID" to JsonPrimitive(device))))),
                "fsWatcherEnabled" to JsonPrimitive(false),
                "rescanIntervalS" to JsonPrimitive(0),
            ),
        ),
    )
    waitUntil("the app displays the configured folder", 30_000) {
        engine.status.value.folders.any { it.id == folderId }
    }
    return api
}
