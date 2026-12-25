package app.avoska.engine

import java.io.File
import java.io.IOException
import java.lang.reflect.Proxy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class MovedFilesTest {
    @get:Rule val tmp = TemporaryFolder()
    private val home get() = File(tmp.root, "syncthing")
    private val dir = folderDirName("movies")
    private var calls = 0

    /** A stopped bridge whose [restoreMoved][SyncthingProcess.restoreMoved] does [restore]. */
    private fun process(restore: () -> Unit) = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(SyncthingProcess::class.java)) { _, method, _ ->
        check(method.name == "restoreMoved") { method.name }
        calls++
        restore()
    } as SyncthingProcess

    private fun catalogue() = Catalogue(File(tmp.root, "catalogue.json"), File(tmp.root, "library"))

    private fun file(root: String, path: String) = File(tmp.root, "$root/$dir/$path").apply { parentFile!!.mkdirs() }

    /** The app was killed while the file of a deletion was in Syncthing's folder. */
    private fun killedInADeletion() {
        file("library", "Films/a.mkv").writeText("film")
        catalogue().run {
            put("movies", FileIdentity("Films/a.mkv", 4, "2026-12-01T00:00:00.123456789Z", "1", "hash"))
            flush()
        }
        assertTrue(file("library", "Films/a.mkv").renameTo(file("folders", "Films/a.mkv")))
        home.mkdirs()
        File(home, "phone-change.json").writeText("{}")
    }

    @Test
    fun theFileOfADeletionCutShortIsListedAgainAfterTheStart() {
        killedInADeletion()
        bringMovedFilesBack(process { file("folders", "Films/a.mkv").renameTo(file("library", "Films/a.mkv")) }, home)
        assertEquals(setOf("Films/a.mkv"), catalogue().entries("movies").keys)
    }

    @Test
    fun aFailureOfTheBridgeDoesNotStopTheApp() {
        killedInADeletion()
        bringMovedFilesBack(process { throw IOException("change journal: unexpected end of JSON input") }, home)
        assertEquals(1, calls)
    }

    @Test
    fun withoutAJournalTheBridgeIsNotAsked() {
        home.mkdirs()
        bringMovedFilesBack(process { error("asked") }, home)
        assertEquals(0, calls)
    }
}
