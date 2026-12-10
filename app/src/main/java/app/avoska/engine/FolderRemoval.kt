package app.avoska.engine

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.util.Comparator

/** Deletes the app-owned directory and unlinks any symlinks inside it. */
internal fun deleteFolderDirectory(directory: File) {
    val root = directory.toPath()
    if (Files.notExists(root, NOFOLLOW_LINKS)) return
    Files.walk(root).use { paths ->
        paths.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
    }
}

/** Runs after local deletion and completes only once Syncthing has saved the DELETE. */
internal fun finishFolderRemoval(
    rest: RestApi,
    directory: File,
    selection: SelectionStore,
    id: String,
    save: () -> Boolean,
) {
    rest.delete("rest", "config", "folders", id)
    deleteFolderDirectory(directory)
    check(save()) { "Could not save status after folder removal" }
    selection.endFolderRemoval(id)
}
