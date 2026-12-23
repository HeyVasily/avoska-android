package app.avoska

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put

/**
 * The computers the user is setting up on Your computers, by device ID, until each has its folders. Their
 * folders are accepted without a question, and Files shows Finish setup for them. The phone's own
 * state: no backup carries it.
 */
data class Setup(
    val computers: Set<String>,
    /** Those a restore added that have not connected since: their folders came from the backup. */
    val unseen: Set<String> = emptySet(),
    /** The user has left Your computers for Files, so it is no longer the home screen. */
    val filesOpened: Boolean = false,
    /** It came from a restore that kept the previous device ID, which the computers know. */
    val keptId: Boolean = false,
    /** Since when, by the wall clock, a computer has had nothing left to add while the user is past Your computers. */
    val doneAt: Map<String, Long> = emptyMap(),
) {
    fun without(ids: Set<String>) = copy(computers = computers - ids, unseen = unseen - ids, doneAt = doneAt - ids)

    internal fun toJson(): String = buildJsonObject {
        put("computers", JsonArray(computers.map(::JsonPrimitive)))
        put("unseen", JsonArray(unseen.map(::JsonPrimitive)))
        put("filesOpened", filesOpened)
        put("keptId", keptId)
        put("doneAt", JsonObject(doneAt.mapValues { JsonPrimitive(it.value) }))
    }.toString()

    companion object {
        /** [setup] with the computer [id] that the user added. Your computers is home until the phone [hasFolders] and the user leaves it. */
        fun adding(setup: Setup?, id: String, hasFolders: Boolean): Setup {
            val old = setup ?: Setup(emptySet(), filesOpened = true)
            return old.copy(computers = old.computers + id, filesOpened = old.filesOpened && hasFolders, keptId = false)
        }

        /** [setup] with the computers [ids] that a restore adds to the phone. */
        fun restoring(setup: Setup?, ids: Set<String>, keptId: Boolean): Setup =
            Setup(setup?.computers.orEmpty() + ids, setup?.unseen.orEmpty() + ids, keptId = keptId)

        internal fun fromJson(text: String): Setup? = runCatching {
            val root = Json.parseToJsonElement(text).jsonObject
            fun ids(key: String) = root.getValue(key).jsonArray.map { it.jsonPrimitive.content }.toSet()
            fun flag(key: String) = root.getValue(key).jsonPrimitive.content.toBooleanStrict()
            Setup(ids("computers"), ids("unseen"), flag("filesOpened"), flag("keptId"),
                root.getValue("doneAt").jsonObject.mapValues { it.value.jsonPrimitive.long })
        }.getOrNull()
    }
}
