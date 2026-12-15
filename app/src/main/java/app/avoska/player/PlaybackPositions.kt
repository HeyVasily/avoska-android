package app.avoska.player

import android.util.Log
import app.avoska.engine.writeAtomicJson
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import java.io.File

/**
 * Where each video stopped, by the content ID of its file ([app.avoska.engine.OpenTarget.contentId]):
 * a renamed video keeps its position and an updated one starts from the beginning. The [LIMIT]
 * positions saved last are kept, so entries of deleted videos go in time. Without a [file]
 * positions live in memory only.
 */
internal class PlaybackPositions(private val file: File?) {
    /** Content ID to milliseconds, the one saved last at the end. */
    private val positions by lazy { load() }
    private val writing = Any()

    @Synchronized
    fun get(contentId: String): Long = positions[contentId] ?: 0

    /**
     * Remembers that the video stopped at [positionMs]. A video watched to its end, or almost, has
     * no position, so it starts from the beginning next time. [write] puts it on disk.
     */
    @Synchronized
    fun set(contentId: String, positionMs: Long, durationMs: Long?) {
        positions.remove(contentId)
        val end = durationMs?.let { it - minOf(it / 20, END_MS) }
        if (positionMs <= 0 || end != null && positionMs >= end) return
        positions[contentId] = positionMs
        while (positions.size > LIMIT) positions.remove(positions.keys.first())
    }

    /** Writes the current positions; for a background thread. */
    fun write() {
        val target = file ?: return
        synchronized(writing) {
            val json = synchronized(this) { JsonObject(positions.mapValues { JsonPrimitive(it.value) }) }
            try {
                writeAtomicJson(target, json)
            } catch (e: Exception) {
                Log.w(TAG, "positions not saved", e)
            }
        }
    }

    private fun load(): LinkedHashMap<String, Long> {
        val saved = LinkedHashMap<String, Long>()
        if (file?.isFile == true) try {
            for ((id, value) in Json.parseToJsonElement(file.readText()).jsonObject) {
                (value as? JsonPrimitive)?.longOrNull?.takeIf { it > 0 }?.let { saved[id] = it }
            }
        } catch (_: Exception) {
            // Only positions are lost; the next save replaces the file.
            saved.clear()
        }
        return saved
    }

    internal companion object {
        const val LIMIT = 500
        private const val END_MS = 10_000L
        private const val TAG = "AvoskaPlayer"
    }
}
