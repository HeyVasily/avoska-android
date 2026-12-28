package app.avoska.engine

import java.io.IOException

/** The whole list of a folder, without paths of deleted files, at the state of Syncthing's index that [revision] names. */
internal class RemoteIndex(val revision: String, val entries: List<RemoteEntry>) {
    companion object {
        /**
         * Reads the pages of the bridge's IndexList (engine/bridge/list.go) until [nextPage] has none
         * left. Throws unless they hold exactly [count] entries: part of a list is never one.
         */
        fun read(revision: String, count: Long, nextPage: () -> ByteArray?): RemoteIndex {
            if (count !in 0..Int.MAX_VALUE) throw IOException("The file list has an invalid size")
            val entries = ArrayList<RemoteEntry>(count.toInt())
            while (true) {
                val page = nextPage()?.takeIf { it.isNotEmpty() } ?: break
                IndexPage(page).readInto(entries)
                if (entries.size > count) break
            }
            if (entries.size.toLong() != count) throw IOException("The file list is not whole: ${entries.size} of $count")
            return RemoteIndex(revision, entries)
        }
    }
}

private class IndexPage(private val bytes: ByteArray) {
    private var at = 0
    private var path = ByteArray(256)

    fun readInto(entries: MutableList<RemoteEntry>) {
        var length = 0
        while (at < bytes.size) {
            val directory = when (bytes[at++].toInt()) {
                0 -> false
                1 -> true
                else -> cutOff()
            }
            val shared = number()
            val added = number()
            if (shared !in 0..length || added !in 0..bytes.size - at) cutOff()
            length = (shared + added).toInt()
            if (length > path.size) path = path.copyOf(maxOf(length, 2 * path.size))
            bytes.copyInto(path, shared.toInt(), at, at + added.toInt())
            at += added.toInt()
            val name = String(path, 0, length, Charsets.UTF_8)
            val size = number()
            val modified = number().let { (it ushr 1) xor -(it and 1) }
            entries += RemoteEntry(name, directory, if (directory) 0 else size, modified)
        }
    }

    private fun number(): Long {
        var value = 0L
        for (shift in 0..63 step 7) {
            if (at == bytes.size) cutOff()
            val next = bytes[at++].toLong()
            value = value or ((next and 0x7f) shl shift)
            if (next >= 0) return value
        }
        cutOff()
    }

    private fun cutOff(): Nothing = throw IOException("A page of the file list is cut off")
}
